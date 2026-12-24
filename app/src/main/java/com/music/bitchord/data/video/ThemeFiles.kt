package com.music.bitchord.data.video

import android.content.Context
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: AnimeThemes' videos, each fetched whole, once, and played from the phone.
 *
 * Its server answers "400 InvalidArgument" (or 503) to most requests for a piece of a file,
 * and a piece is what every jump asks for: starting where the song is, going back to the
 * start when the opening is shorter than the song, reading its sound to sync it. The whole
 * file it does give. From the phone, all of those are free, and the next time needs no
 * network. An opening is 20–60 MB; the ones not seen for longest go past [KEEP_BYTES].
 *
 * On a bad day it comes at 0.1–0.3 MB/s, five minutes for one opening, so nobody waits for the
 * end of it: what has arrived is played as it grows ([Growing]), or, when it comes slower than
 * it plays ([pace]), the song shows another video meanwhile.
 */
object ThemeFiles {
    private const val TAG = "VideoMode"
    private const val KEEP_BYTES = 600L * 1024 * 1024
    private const val MAX_BYTES = 250L * 1024 * 1024
    private const val TRICKLE_MS = 1_000L

    /** [file] when it is here; else the server's [status] (null: the connection failed). */
    class Got(val file: File?, val status: Int? = null)

    /** A file on its way: what has arrived of it, readable from its first byte. */
    class Growing internal constructor(internal val part: File, private val whole: File) {
        internal val startedAt = System.currentTimeMillis()
        /** Its whole length; -1 until the server says (or when it doesn't). */
        @Volatile var total = -1L
            internal set
        @Volatile var got = 0L
            internal set
        @Volatile internal var ended = false
        @Volatile internal var failed = false

        /** What there is to read from: the finished file once it has taken the part's place. */
        internal fun open(): RandomAccessFile =
            runCatching { RandomAccessFile(part, "r") }.getOrElse { RandomAccessFile(whole, "r") }

        /** Since when, and from how much, its speed is measured: while it trickled says nothing of it. */
        @Volatile private var from = startedAt to 0L

        internal fun measureAgain() { from = System.currentTimeMillis() to got }

        fun pace(): Pace {
            val (at, before) = from
            return pace(System.currentTimeMillis() - at, got, total, before)
        }
    }

    enum class Pace { UNKNOWN, KEEPS_UP, TOO_SLOW }

    /**
     * Whether a file with [got] bytes of [total] here, all but [before] of them in the last [ms], can be watched as it
     * comes: the rest arrives in less time than an opening lasts, with room to spare. "No" is
     * said only after a few seconds, as a connection starts slowly.
     */
    internal fun pace(ms: Long, got: Long, total: Long, before: Long = 0L): Pace {
        if (total in 1..got) return Pace.KEEPS_UP
        if (ms < FIRST_LOOK_MS) return Pace.UNKNOWN
        val rate = (got - before) / ms.toDouble()
        val fast = if (total > 0) rate > 0 && (total - got) / rate <= THEME_MS else rate >= UNSIZED_RATE
        return when {
            fast && got >= START_BYTES -> Pace.KEEPS_UP
            ms < LAST_LOOK_MS -> Pace.UNKNOWN
            else -> Pace.TOO_SLOW
        }
    }

    /** The rest within a minute: an opening is a minute and a half. */
    private const val THEME_MS = 60_000L
    private const val FIRST_LOOK_MS = 700L
    private const val LAST_LOOK_MS = 5_000L
    private const val START_BYTES = 512L * 1024
    /** Bytes a millisecond (~1 MB/s), when the length isn't told. */
    private const val UNSIZED_RATE = 1_000.0

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("ThemeFiles"))
    private val going = ConcurrentHashMap<String, Deferred<Got>>()

    private val growing = ConcurrentHashMap<String, Growing>()

    /** The video asked for now: the others on their way (songs gone by, the next one) give it the line. */
    @Volatile private var first: String? = null

    /** [url] is the one being watched; [get] it. */
    fun hurry(url: String) {
        if (first == url) return
        first = url
        growing[url]?.measureAgain()
    }

    /** [url]'s download, while it is on its way. */
    fun progress(url: String): Growing? = growing[url]

    fun has(context: Context, url: String): Boolean = fileOf(context.applicationContext, url).isFile

    private fun dir(context: Context) = File(context.cacheDir, "animethemes")
    private fun fileOf(context: Context, url: String) =
        File(dir(context), url.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_"))

    /** The file of [url], fetched when it isn't here; asked twice at once, it is fetched once. */
    suspend fun get(context: Context, url: String): Got {
        val app = context.applicationContext
        val file = fileOf(app, url)
        if (file.isFile) {
            file.setLastModified(System.currentTimeMillis())
            return Got(file)
        }
        return going.computeIfAbsent(url) {
            scope.async {
                try {
                    fetch(app, url, file)
                } finally {
                    going.remove(url)
                }
            }
        }.await()
    }

    /** [url]'s copy wouldn't play: fetched again next time. */
    fun drop(context: Context, url: String) {
        fileOf(context.applicationContext, url).delete()
    }

    private fun fetch(context: Context, url: String, file: File): Got {
        val folder = dir(context).apply { mkdirs() }
        val part = File(folder, file.name + ".part")
        val state = Growing(part, file)
        val started = state.startedAt
        return try {
            // No Range header: that is what it turns away.
            val request = Request.Builder().url(url).header("User-Agent", "BitChordAudio/1.0 (Android music player)").build()
            Http.client.newCall(request).execute().use { r ->
                val body = r.body
                if (!r.isSuccessful || body == null) return Got(null, r.code)
                val length = body.contentLength()
                if (length > MAX_BYTES) return Got(null, 413)
                state.total = length
                part.outputStream().use { out ->
                    growing[url] = state
                    val input = body.byteStream()
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        state.got += n
                        // Its server gives so much in all: one not being watched only trickles
                        // (not stopped: a connection left idle is closed, and it can't be resumed).
                        val watched = first
                        if (watched != null && watched != url && growing.containsKey(watched)) Thread.sleep(TRICKLE_MS)
                    }
                }
                // Cut short: not a video to keep.
                if (length > 0 && part.length() != length) return Got(null)
            }
            if (!part.renameTo(file)) return Got(null)
            state.ended = true
            TrackLog.d(TAG, "AnimeThemes: ${file.name} kept, ${file.length() shr 20} MB in ${System.currentTimeMillis() - started}ms")
            trim(folder, file)
            Got(file)
        } catch (e: java.io.IOException) {
            TrackLog.w(TAG, "AnimeThemes: ${file.name}: ${e.message}")
            Got(null)
        } finally {
            // Whoever is reading it is told there is no more to wait for.
            if (!state.ended) state.failed = true
            growing.remove(url, state)
            part.delete()
        }
    }

    private fun trim(folder: File, keep: File) {
        val files = folder.listFiles().orEmpty().filter { !it.name.endsWith(".part") }.sortedByDescending { it.lastModified() }
        var total = 0L
        for (f in files) {
            total += f.length()
            if (total > KEEP_BYTES && f != keep) f.delete()
        }
    }
}
