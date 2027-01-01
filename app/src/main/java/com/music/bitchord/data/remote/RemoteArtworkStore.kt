package com.music.bitchord.data.remote

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.model.Song
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
 * server-side overwrite is noticed at the next listing of the library: the
 * file's size and date are part of the name (see [keyOf]).
 */
object RemoteArtworkStore {

    private const val MAX_DIR_BYTES = 250L * 1024 * 1024
    private const val NONE = ""
    private val EXTENSIONS = arrayOf("jpg", "png", "webp", "gif", "bmp", "bin")

    private val memory = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val claimed = ConcurrentHashMap.newKeySet<String>()
    private val inFlightLock = Mutex()

    @Volatile private var app: Context? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    /**
     * A drawable art URI for [song]: its own thumbnail when it has one, else
     * the extracted embedded picture, else null. Never throws.
     *
     * BitChord Audio: the song's cover in the library's covers comes first (the one you pick by
     * hand is looked at before asking here), with the picture inside its file for when that one
     * can't be had; without a connection, the file's first. Its folder's cover only stands in
     * for a song with neither: a folder can be a compilation, or hold several releases, and its
     * cover is then not the song's.
     */
    suspend fun resolveArt(context: Context, song: Song): String? {
        val given = song.thumbnailUrl
        if (given != null && !given.startsWith(EMBEDDED)) return given
        val id = given?.let(::embeddedId) ?: song.videoId
        val cover = com.music.bitchord.data.library.LibraryCovers.ofSong(id)
            ?.let { com.music.bitchord.data.covers.LibraryCoverLoad.join(it, embeddedUrlFor(id)) }
        if (cover != null && com.music.bitchord.data.settings.AppSettings.meteredConnection.value != null) return cover
        return ownPicture(context, if (id == song.videoId) song else song.copy(videoId = id, localUri = null))
            ?: cover
            ?: com.music.bitchord.data.library.LibraryCovers.coverFor(id)
            // What it falls back on can be the picture inside another file (its release's cover).
            ?: given?.let(::embeddedFallback)?.let { resolveArt(context, Song(videoId = id, title = "", artist = "", thumbnailUrl = it)) }
            ?: runCatching { com.music.bitchord.data.library.LibraryCovers.ofReleases(id) }.getOrNull()
    }

    /** BitChord Audio: the picture inside [song]'s own file, extracted and kept; null when it has none. */
    suspend fun ownPicture(context: Context, song: Song): String? {
        val key = keyOf(song.videoId)
        val appContext = context.applicationContext
        // Asked again when the row that was reading it went away before it finished.
        repeat(3) {
            memory[key]?.let { return it.takeIf { uri -> uri.isNotEmpty() } }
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
                    if (e is CancellationException) throw e
                } finally {
                    claimed.remove(key)
                    inFlightLock.withLock {
                        inFlight.remove(key, job)
                    }
                }
            }
            val outcome = runCatching { job.await() }
            currentCoroutineContext().ensureActive()
            // A file that couldn't be read isn't a file without a picture: not remembered.
            if (outcome.exceptionOrNull() is CancellationException) return@repeat
            if (outcome.isFailure) return null
            val result = outcome.getOrNull()
            if (memory.size > 10_000) memory.clear()
            memory[key] = result ?: NONE
            return result
        }
        return null
    }

    /**
     * BitChord Audio: what [videoId]'s picture is kept under: the id and the version of the file
     * last listed, so a cover the Mac writes into it is read again instead of the old copy.
     */
    private fun keyOf(videoId: String): String {
        val version = com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(videoId)?.let(RemoteTagStore::stampOf) ?: return videoId
        return "$videoId|${version.size}|${version.modified}"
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
        val key = keyOf(videoId)
        val hash = cacheKey(key)
        for (ext in EXTENSIONS) File(dir, "$hash.$ext").takeIf { it.isFile }?.delete()
        val file = File(dir, "$hash.${extensionFor(mime)}")
        runCatching { file.outputStream().use { it.write(bytes) } }
        memory[key] = Uri.fromFile(file).toString()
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

    private fun cacheKey(key: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        return digest.digest(key.toByteArray(Charsets.UTF_8))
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

    /** [fallback]: the picture shown when the file has none inside (its folder's cover). */
    fun embeddedUrlFor(videoId: String, fallback: String? = null): String =
        EMBEDDED + videoId + if (fallback.isNullOrBlank()) "" else FALLBACK + fallback

    /** Between the file and its fallback: a '#' in either address is always escaped. */
    private const val FALLBACK = '#'

    internal fun embeddedId(url: String): String = url.removePrefix(EMBEDDED).substringBefore(FALLBACK)

    internal fun embeddedFallback(url: String): String? =
        url.substringAfter(FALLBACK, "").takeIf { url.startsWith(EMBEDDED) && it.isNotEmpty() }

    /**
     * BitChord Audio: [url] for code that reads a picture's bytes itself, not through Coil: an
     * address of [embeddedUrlFor] becomes the extracted file's (or its fallback's); any other
     * stays as it is.
     */
    suspend fun readable(url: String): String? {
        if (!url.startsWith(EMBEDDED)) return url
        return resolveArt(app ?: return embeddedFallback(url), Song(videoId = embeddedId(url), title = "", artist = "", thumbnailUrl = url))
    }

    class CoilInterceptor : coil3.intercept.Interceptor {
        override suspend fun intercept(chain: coil3.intercept.Interceptor.Chain): coil3.request.ImageResult {
            val data = chain.request.data.toString()
            if (!data.startsWith(EMBEDDED)) return chain.proceed()
            val id = embeddedId(data)
            val song = Song(videoId = id, title = "", artist = "", thumbnailUrl = data)
            val art = runCatching { resolveArt(chain.request.context, song) }.getOrNull()
                ?: return coil3.request.ErrorResult(null, chain.request, IllegalStateException("No embedded picture in $id"))
            return chain.withRequest(chain.request.newBuilder().data(art).build()).proceed()
        }
    }
}
