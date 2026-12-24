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
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: AnimeThemes' videos, each fetched whole, once, and played from the phone.
 *
 * Its server answers "400 InvalidArgument" (or 503) to most requests for a piece of a file,
 * and a piece is what every jump asks for: starting where the song is, going back to the
 * start when the opening is shorter than the song, reading its sound to sync it. The whole
 * file it does give. From the phone, all of those are free, and the next time needs no
 * network. An opening is 20–60 MB; the ones not seen for longest go past [KEEP_BYTES].
 */
object ThemeFiles {
    private const val TAG = "VideoMode"
    private const val KEEP_BYTES = 600L * 1024 * 1024
    private const val MAX_BYTES = 250L * 1024 * 1024

    /** [file] when it is here; else the server's [status] (null: the connection failed). */
    class Got(val file: File?, val status: Int? = null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("ThemeFiles"))
    private val going = ConcurrentHashMap<String, Deferred<Got>>()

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
        val started = System.currentTimeMillis()
        return try {
            // No Range header: that is what it turns away.
            val request = Request.Builder().url(url).header("User-Agent", "BitChordAudio/1.0 (Android music player)").build()
            Http.client.newCall(request).execute().use { r ->
                val body = r.body
                if (!r.isSuccessful || body == null) return Got(null, r.code)
                val length = body.contentLength()
                if (length > MAX_BYTES) return Got(null, 413)
                part.outputStream().use { out -> body.byteStream().copyTo(out, 1 shl 16) }
                // Cut short: not a video to keep.
                if (length > 0 && part.length() != length) return Got(null)
            }
            if (!part.renameTo(file)) return Got(null)
            TrackLog.d(TAG, "AnimeThemes: ${file.name} kept, ${file.length() shr 20} MB in ${System.currentTimeMillis() - started}ms")
            trim(folder, file)
            Got(file)
        } catch (e: java.io.IOException) {
            TrackLog.w(TAG, "AnimeThemes: ${file.name}: ${e.message}")
            Got(null)
        } finally {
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
