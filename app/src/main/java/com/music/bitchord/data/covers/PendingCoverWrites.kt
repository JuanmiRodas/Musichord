package com.music.bitchord.data.covers

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavRepository

/**
 * BitChord Audio: covers waiting to be written into your pCloud files. Saving a
 * cover into a file means downloading and uploading the whole file, so on
 * mobile data it waits here (kept across restarts) and is done on Wi-Fi, in the
 * background ([com.music.bitchord.data.BackgroundWork]).
 *
 * One that can't be written is tried [TRIES] times, on different days, and then left alone with the
 * reason noted: a file was downloaded whole every half hour, night after night, to fail the same way.
 */
object PendingCoverWrites {

    private const val TAG = "BitChord"
    private const val PREFS = "bitchord_pending_covers"

    private const val TRIES = 3
    private const val AGAIN_AFTER_MS = 20 * 60 * 60_000L

    private var prefs: SharedPreferences? = null

    /** File → "tries|when|why" of the ones that failed. */
    private var failures: SharedPreferences? = null
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        failures = context.getSharedPreferences(PREFS + "_failed", Context.MODE_PRIVATE)
    }

    /** [url] to be written into each of [files] (pCloud file ids). */
    fun add(files: List<String>, url: String) {
        val edit = prefs?.edit() ?: return
        files.forEach { edit.putString(it, url) }
        edit.apply()
        // Asked for again: counted from the start.
        failures?.edit()?.apply { files.forEach { remove(it) } }?.apply()
    }

    /** What is known of a file's failed tries. */
    internal data class Failure(val tries: Int, val at: Long, val why: String) {
        fun givenUp() = tries >= TRIES
        fun waits(now: Long) = now - at in 0 until AGAIN_AFTER_MS
        fun again(now: Long, why: String) = Failure(tries + 1, now, why)
        override fun toString() = "$tries|$at|$why"

        companion object {
            val NONE = Failure(0, 0L, "")
            fun of(text: String?): Failure {
                val part = text?.split('|', limit = 3)?.takeIf { it.size == 3 } ?: return NONE
                return Failure(part[0].toIntOrNull() ?: return NONE, part[1].toLongOrNull() ?: return NONE, part[2])
            }
        }
    }

    private fun failed(fileId: String, why: String) {
        val f = Failure.of(failures?.getString(fileId, null)).again(System.currentTimeMillis(), why)
        failures?.edit()?.putString(fileId, f.toString())?.apply()
        val name = fileId.substringAfterLast('/')
        if (f.givenUp()) {
            prefs?.edit()?.remove(fileId)?.apply()
            TrackLog.w(TAG, "covers: '$name' couldn't be written in ${f.tries} tries, left as it is: $why")
        } else TrackLog.w(TAG, "covers: '$name' couldn't be written (try ${f.tries} of $TRIES): $why")
    }

    private fun done(fileId: String) {
        prefs?.edit()?.remove(fileId)?.apply()
        failures?.edit()?.remove(fileId)?.apply()
    }

    val count: Int get() = prefs?.all?.size ?: 0

    /** Writes the covers waiting, while on Wi-Fi. Returns how many were written. */
    suspend fun flush(): Int {
        val context = appContext ?: return 0
        val waiting = prefs?.all?.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.orEmpty()
        if (waiting.isEmpty()) return 0
        var written = 0
        val images = HashMap<String, CoverWriter.Image?>()
        for ((fileId, url) in waiting) {
            if (AppSettings.meteredConnection.value != false) break
            if (Failure.of(failures?.getString(fileId, null)).waits(System.currentTimeMillis())) continue
            val file: Song = WebDavRepository.song(fileId) ?: run { done(fileId); null } ?: continue
            val image = images.getOrPut(url) { CoverWriter.fetch(url) }
            if (image == null) { failed(fileId, "the picture couldn't be downloaded"); continue }
            val outcome = try {
                CoverWriter.saveInto(context, file, image)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                CoverWriter.Outcome.Failed(e.message ?: e.javaClass.simpleName)
            }
            when (outcome) {
                CoverWriter.Outcome.Saved -> { written++; done(fileId) }
                is CoverWriter.Outcome.Skipped -> done(fileId)
                is CoverWriter.Outcome.Failed -> failed(fileId, outcome.why)
            }
        }
        if (written > 0) TrackLog.d(TAG, "covers: $written waiting covers written into your files")
        return written
    }
}
