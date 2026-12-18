package com.music.bitchord.data.remote

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.model.Song
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Embedded covers for remote tracks, extracted lazily and cached.
 *
 * Listings never touch audio bytes, so a track whose art lives inside the
 * file arrives with no thumbnail. The first surface that wants to draw it —
 * a row, an album card, the player — asks here instead: memory first, then
 * a disk cache of extracted pictures, and only then the bounded ranged
 * reads that pull the picture out of the file. Concurrent asks for one
 * track share a single extraction.
 *
 * Disk names are content-blind hashes of the track id: ids embed full URLs
 * with slashes and escapes that must never reach the filesystem. A
 * server-side overwrite keeps serving the stale copy — accepted, since
 * revalidating would cost a request per row per list.
 */
object RemoteArtworkStore {

    private const val MAX_DIR_BYTES = 100L * 1024 * 1024
    private const val NONE = ""
    private val EXTENSIONS = arrayOf("jpg", "png", "webp", "gif", "bmp", "bin")

    private val memory = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val claimed = ConcurrentHashMap.newKeySet<String>()
    private val inFlightLock = Mutex()

    /**
     * A drawable art URI for [song]: its own thumbnail when it has one, else
     * the extracted embedded picture, else null. Never throws.
     */
    suspend fun resolveArt(context: Context, song: Song): String? {
        song.thumbnailUrl?.let { return it }
        // BitChord Audio: the album cover the library chose, before the picture inside the file
        // (often the single's or the first album's, not this album's).
        com.music.bitchord.data.library.LibraryCovers.coverFor(song.videoId)?.let { return it }
        val key = song.videoId
        memory[key]?.let { return it.takeIf { uri -> uri !== NONE && uri.isNotEmpty() } }
        val appContext = context.applicationContext
        withContext(Dispatchers.IO) { diskHit(appContext, key) }?.let {
            memory[key] = it
            return it
        }
        val job = inFlightLock.withLock {
            inFlight.getOrPut(key) { CompletableDeferred() }
        }
        if (claimed.add(key)) {
            try {
                job.complete(extractAndStore(appContext, song, key))
            } catch (e: Throwable) {
                job.completeExceptionally(e)
                throw e
            } finally {
                claimed.remove(key)
                inFlightLock.withLock {
                    inFlight.remove(key, job)
                }
            }
        }
        val result = runCatching { job.await() }.getOrNull()
        if (memory.size > 10_000) memory.clear()
        memory[key] = result ?: NONE
        return result
    }

    private suspend fun extractAndStore(context: Context, song: Song, key: String): String? =
        withContext(Dispatchers.IO) {
            // BitChord Audio: a pCloud song built from its id alone (Liked Music's link to the library,
            // a series page, an album of yours) has no localUri: its file is the id's address.
            val url = song.localUri?.takeIf { it.startsWith("http") || it.startsWith("smb://") }
                ?: com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(song.videoId)
                ?: return@withContext null
            val picture = RemoteArtReader.picture(url, url.startsWith("smb://"))
                ?: return@withContext null
            val dir = File(context.cacheDir, "remote_art").apply { mkdirs() }
            val file = File(dir, "${cacheKey(key)}.${extensionFor(picture.mime)}")
            runCatching {
                file.outputStream().use { it.write(picture.bytes) }
                evict(dir)
            }.getOrNull() ?: return@withContext null
            Uri.fromFile(file).toString()
        }

    /** BitChord Audio: [videoId]'s cached picture replaced (a new cover was written into the file). */
    fun replace(context: Context, videoId: String, bytes: ByteArray, mime: String) {
        val dir = File(context.applicationContext.cacheDir, "remote_art").apply { mkdirs() }
        val hash = cacheKey(videoId)
        for (ext in EXTENSIONS) File(dir, "$hash.$ext").takeIf { it.isFile }?.delete()
        val file = File(dir, "$hash.${extensionFor(mime)}")
        runCatching { file.outputStream().use { it.write(bytes) } }
        memory[videoId] = Uri.fromFile(file).toString()
    }

    private fun diskHit(context: Context, key: String): String? {
        val dir = File(context.cacheDir, "remote_art")
        if (!dir.isDirectory) return null
        val hash = cacheKey(key)
        var best: File? = null
        for (ext in EXTENSIONS) {
            val f = File(dir, "$hash.$ext")
            if (f.isFile && f.length() > 0 && (best == null || f.lastModified() > best.lastModified())) {
                best = f
            }
        }
        return best?.let { Uri.fromFile(it).toString() }
    }

    private fun extensionFor(mime: String): String = when (mime.lowercase()) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/bmp" -> "bmp"
        else -> "bin"
    }

    private fun cacheKey(videoId: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        return digest.digest(videoId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun evict(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DIR_BYTES) return
        files.sortedBy { it.lastModified() }.forEach {
            if (total <= MAX_DIR_BYTES) return
            total -= it.length()
            it.delete()
        }
    }

    /**
     * BitChord Audio: an address for the picture inside [videoId]'s file, for a card that
     * only takes a URL (an album of yours with no picture file beside it). Coil turns it into
     * the extracted picture through [CoilInterceptor]; the file is read once, then cached.
     */
    const val EMBEDDED = "bc-embedded:"

    fun embeddedUrlFor(videoId: String): String = EMBEDDED + videoId

    class CoilInterceptor : coil3.intercept.Interceptor {
        override suspend fun intercept(chain: coil3.intercept.Interceptor.Chain): coil3.request.ImageResult {
            val data = chain.request.data.toString()
            if (!data.startsWith(EMBEDDED)) return chain.proceed()
            val id = data.removePrefix(EMBEDDED)
            val song = Song(videoId = id, title = "", artist = "", thumbnailUrl = null)
            val art = runCatching { resolveArt(chain.request.context, song) }.getOrNull()
                ?: return coil3.request.ErrorResult(null, chain.request, IllegalStateException("No embedded picture in $id"))
            return chain.withRequest(chain.request.newBuilder().data(art).build()).proceed()
        }
    }
}
