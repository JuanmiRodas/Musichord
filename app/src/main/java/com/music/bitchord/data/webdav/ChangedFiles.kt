package com.music.bitchord.data.webdav

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.remote.RemoteTags
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.Downloads
import com.music.bitchord.playback.AudioCache
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * BitChord Audio: files of yours that were replaced in pCloud: a preview by the whole song, an MP3
 * by its FLAC. What the phone kept of the old one goes: the cached audio at once, and a download
 * is made again from the new file (the old copy stays, for offline, until the new one is in).
 */
object ChangedFiles {
    private const val TAG = "BitChord"
    private const val PREFS = "bitchord_changed_files"
    private const val SAME_LENGTH_MS = 2_000L

    @Volatile private var app: Context? = null
    /** A downloaded file's id → the id of the file to download in its place (the same, or its new name's). */
    private val waiting = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lock = Mutex()

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.forEach { (k, v) -> (v as? String)?.let { waiting[k] = it } }
    }

    /** Whether the download of [id] is of a file that isn't there any more. */
    fun outdated(id: String): Boolean = waiting.containsKey(id)

    /** Whether [new] is other audio than [old], not the same with its tags or cover edited. */
    internal fun otherAudio(old: RemoteTags.Tags?, new: RemoteTags.Tags): Boolean {
        if (old == null) return false
        val a = old.durationMs; val b = new.durationMs
        if (a != null && b != null && kotlin.math.abs(a - b) > SAME_LENGTH_MS) return true
        return old.codec != null && new.codec != null && (old.codec != new.codec || old.lossless != new.lossless)
    }

    /** The file at [url] changed: its tags were [old] and are [new]. */
    fun changed(url: String, old: RemoteTags.Tags?, new: RemoteTags.Tags) {
        val id = WebDavConfig.idFor(url)
        AudioCache.forgetFile(id)
        if (otherAudio(old, new)) replaced(id, id)
    }

    /** The file [old] is now [new] (the same id when only what is in it changed). */
    fun replaced(old: String, new: String) {
        val file = WebDavConfig.pathKey(old)
        val same = WebDavConfig.pathKey(new) == file
        if (!same) AudioCache.forgetFile(old)
        // Saved under the same address, however it was written then.
        for (id in Downloads.saved.value.keys.filter { WebDavConfig.isWebDavId(it) && WebDavConfig.pathKey(it) == file }) {
            val now = if (same) id else new
            if (waiting.put(id, now) == now) continue
            save()
            TrackLog.d(TAG, "changed files: $file was replaced in pCloud; its download will be made again")
        }
    }

    private fun save() {
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.clear()?.apply { waiting.forEach { (k, v) -> putString(k, v) } }?.apply()
    }

    /** Downloads again what changed, when downloads are allowed on this connection. */
    suspend fun sync() = lock.withLock {
        val context = app ?: return@withLock
        for ((old, new) in waiting.toMap()) {
            if (AppSettings.meteredConnection.value == null || !AppSettings.downloadsAllowedNow) return@withLock
            if (old !in Downloads.saved.value) { waiting.remove(old); save(); continue }
            val url = WebDavConfig.fileUrlOf(new) ?: continue
            if (old != new && new in Downloads.saved.value) Downloads.delete(context, old)
            else {
                val name = java.net.URLDecoder.decode(url.substringAfterLast('/').replace("+", "%2B"), "UTF-8").replace('/', '_')
                val dir = File(context.cacheDir, "changed_files").apply { mkdirs() }
                val file = File(dir, name)
                val got = WebDavClient.download(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, file).getOrNull() ?: 0L
                // Cut short, or no answer: next time.
                val size = com.music.bitchord.data.remote.RemoteTagStore.sizeOf(url)
                if (got <= 0 || size != null && got != size) { file.delete(); continue }
                val song = WebDavRepository.fileSong(url)
                if (!Downloads.replaceWith(context, old, file, song.sourceQuality ?: name.substringAfterLast('.').uppercase())) { file.delete(); continue }
                Downloads.became(old, song)
                TrackLog.d(TAG, "changed files: '${song.title}' downloaded again (${song.durationText}, ${song.sourceQuality})")
            }
            waiting.remove(old)
            save()
        }
    }
}
