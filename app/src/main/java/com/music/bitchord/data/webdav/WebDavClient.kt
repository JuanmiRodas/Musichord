package com.music.bitchord.data.webdav

import com.music.bitchord.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.buffer
import okio.source
import org.w3c.dom.Element
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Minimal WebDAV client: PROPFIND directory listings over the shared
 * [Http.client], with HTTP Basic auth.
 *
 * Depth 1 is used per directory with manual recursion rather than
 * `Depth: infinity`, which many servers (notably Nextcloud) reject. XML is
 * parsed with the platform DOM parser so unit tests run on the JVM without
 * Android.
 */
object WebDavClient {

    data class Entry(
        val url: String,
        val displayName: String,
        val isCollection: Boolean,
        val contentType: String? = null,
        /** BitChord Audio: size and last change, so a file's saved tags can be checked against it. */
        val size: Long? = null,
        val modified: String? = null,
        /** BitChord Audio: when it was put there (the file's own date can be years older), in ms. */
        val created: Long? = null,
    )

    private val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:">
  <d:prop>
    <d:displayname/>
    <d:resourcetype/>
    <d:getcontenttype/>
    <d:getcontentlength/>
    <d:getlastmodified/>
    <d:creationdate/>
  </d:prop>
</d:propfind>
""".trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())

    /**
     * BitChord Audio: why pCloud's API couldn't answer in WebDAV's place (a refused sign-in,
     * a code pCloud emailed, a stale session), added to a failed pCloud request's error —
     * else every failure read as a bare 404, as if the file weren't there.
     */
    private fun bridgeNote(response: okhttp3.Response): String {
        val bridge = com.music.bitchord.data.webdav.PcloudApiBridge
        if (!bridge.isPcloudHost(response.request.url.host)) return ""
        return bridge.lastError?.let { " · pCloud API: $it" } ?: ""
    }

    suspend fun testConnection(url: String, username: String, password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val target = WebDavConfig.normalizeUrl(url)
                require(WebDavConfig.isConfigured(target)) { "Enter a http(s) server URL" }
                val request = propfindRequest(target, depth = "0", username, password)
                Http.client.newCall(request).execute().use { response ->
                    if (response.code !in 200..299 && response.code != 207) {
                        // BitChord Audio: what pCloud's API said too, when it was asked in WebDAV's place.
                        val api = com.music.bitchord.data.webdav.PcloudApiBridge.lastError
                            ?.takeIf { com.music.bitchord.data.webdav.PcloudApiBridge.isPcloudHost(response.request.url.host) }
                        throw WebDavException("Server answered ${response.code}" + (api?.let { " · $it" } ?: ""))
                    }
                }
            }
        }

    /**
     * Everything a library view needs: the audio plus the pictures filed
     * beside it. Covers travel as `cover.jpg`/`folder.jpg` next to the music
     * on every conventional server layout, and the listing that finds the
     * tracks already walks past them — a second pass would pay the whole
     * traversal again for files already in hand.
     */
    data class Listing(
        val audio: List<Entry>,
        val images: List<Entry>,
        /** BitChord Audio: lyrics files (`.lrc`, `.lrcx`, `.txt`). */
        val lyrics: List<Entry> = emptyList(),
        /** BitChord Audio: `.csv` files — a romaji list among them is read for title aliases. */
        val tables: List<Entry> = emptyList(),
    )

    suspend fun listLibrary(
        baseUrl: String,
        username: String,
        password: String,
        maxFiles: Int = 10_000,
        /** BitChord Audio: folders not gone into. */
        skip: (String) -> Boolean = { false },
    ): Result<Listing> = withContext(Dispatchers.IO) {
        runCatching {
            val root = WebDavConfig.normalizeUrl(baseUrl)
            require(WebDavConfig.isConfigured(root)) { "WebDAV is not configured" }
            val foundAudio = LinkedHashMap<String, Entry>()
            val foundImages = LinkedHashMap<String, Entry>()
            val foundLyrics = LinkedHashMap<String, Entry>()
            val foundTables = LinkedHashMap<String, Entry>()
            val dirs = ArrayDeque<String>()
            dirs.add(root)
            val visited = HashSet<String>()
            while (dirs.isNotEmpty() && foundAudio.size < maxFiles) {
                val dir = dirs.removeFirst()
                if (!visited.add(dir.lowercase())) continue
                val entries = try {
                    propfindPatiently(dir, username, password)
                } catch (e: WebDavException) {
                    throw if (e.code == 404 && dir == root) FolderGone(e.message.orEmpty()) else e
                }
                for (entry in entries) {
                    // BitChord Audio: hidden folders and files (".bitchord-library" — the
                    // catalog and its backups, thousands of folders —, ".DS_Store", "._x.m4a")
                    // aren't music: walked, they were most of a night's listing requests.
                    if (entry.displayName.startsWith(".")) continue
                    if (entry.isCollection) {
                        if (!visited.contains(entry.url.lowercase()) && !skip(entry.url)) dirs.add(entry.url)
                    } else {
                        val name = entry.displayName.ifBlank { entry.url }
                        when {
                            WebDavConfig.isAudioFile(name) -> foundAudio.putIfAbsent(entry.url, entry)
                            isImageFile(name) -> foundImages.putIfAbsent(entry.url, entry)
                            name.substringAfterLast('.', "").lowercase(Locale.ROOT) in
                                com.music.bitchord.data.lyrics.SidecarLyrics.EXTENSIONS ->
                                foundLyrics.putIfAbsent(entry.url, entry)
                            name.endsWith(".csv", ignoreCase = true) -> foundTables.putIfAbsent(entry.url, entry)
                        }
                    }
                }
            }
            Listing(
                foundAudio.values.toList(),
                foundImages.values.toList(),
                foundLyrics.values.toList(),
                foundTables.values.toList(),
            )
        }
    }

    suspend fun listAudioFiles(
        baseUrl: String,
        username: String,
        password: String,
        maxFiles: Int = 10_000,
    ): Result<List<Entry>> = listLibrary(baseUrl, username, password, maxFiles).map { it.audio }

    fun isImageFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext == "jpg" || ext == "jpeg" || ext == "png" || ext == "webp"
    }

    /**
     * BitChord Audio: the first [bytes] of [fileUrl], for reading its tags.
     * A server that ignores the range sends the whole file, so the body is
     * cut off at [bytes] rather than read to the end.
     */
    suspend fun readHead(fileUrl: String, username: String, password: String, bytes: Int): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(fileUrl).header("Range", "bytes=0-${bytes - 1}")
                WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
                Http.client.newCall(builder.build()).execute().use { response ->
                    if (response.code !in 200..299) throw WebDavException("Read failed with ${response.code}" + bridgeNote(response))
                    val body = response.body ?: throw WebDavException("Empty response")
                    val out = java.io.ByteArrayOutputStream(bytes)
                    val source = body.byteStream()
                    val buf = ByteArray(16 * 1024)
                    while (out.size() < bytes) {
                        val n = source.read(buf, 0, minOf(buf.size, bytes - out.size()))
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }
        }

    /** BitChord Audio: [bytes] bytes of [fileUrl] from [offset]. */
    suspend fun readRange(fileUrl: String, username: String, password: String, offset: Long, bytes: Int): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(fileUrl).header("Range", "bytes=$offset-${offset + bytes - 1}")
                WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
                Http.client.newCall(builder.build()).execute().use { response ->
                    // 206 only: a server ignoring Range would send the whole file from byte 0.
                    if (response.code != 206) throw WebDavException("Range read failed with ${response.code}" + bridgeNote(response))
                    val body = response.body ?: throw WebDavException("Empty response")
                    val out = java.io.ByteArrayOutputStream(bytes)
                    val source = body.byteStream()
                    val buf = ByteArray(16 * 1024)
                    while (out.size() < bytes) {
                        val n = source.read(buf, 0, minOf(buf.size, bytes - out.size()))
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }
        }

    /** BitChord Audio: the folders directly inside [dirUrl], [dirUrl] itself left out. */
    suspend fun listFolders(dirUrl: String, username: String, password: String): Result<List<Entry>> =
        withContext(Dispatchers.IO) {
            fun norm(u: String) = runCatching { java.net.URLDecoder.decode(u.trimEnd('/'), "UTF-8") }
                .getOrDefault(u.trimEnd('/')).lowercase(Locale.ROOT)
            val self = norm(dirUrl)
            propfind(dirUrl, username, password).map { list ->
                list.filter { e ->
                    val n = norm(e.url)
                    e.isCollection && n != self && !self.endsWith(n)
                }
            }
        }

    /** BitChord Audio: the files (not folders) directly inside [dirUrl]. */
    suspend fun listFiles(dirUrl: String, username: String, password: String): Result<List<Entry>> =
        withContext(Dispatchers.IO) { propfind(dirUrl, username, password).map { list -> list.filterNot { it.isCollection } } }

    /** BitChord Audio: a small text file — a `.lrc` — read whole. */
    suspend fun readText(fileUrl: String, username: String, password: String, maxBytes: Int = 1024 * 1024): Result<String> =
        readHead(fileUrl, username, password, maxBytes).map { bytes ->
            // UTF-8 with or without a BOM; that is what every lyric tool writes.
            val text = String(bytes, Charsets.UTF_8)
            text.removePrefix("\uFEFF")
        }

    private fun propfindRequest(
        url: String,
        depth: String,
        username: String,
        password: String,
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Depth", depth)
            .method("PROPFIND", PROPFIND_BODY)
        WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
        return builder.build()
    }

    /**
     * Whether [fileUrl] already exists. Any answer other than 200/404 is a
     * failure rather than a guess — treating a 500 as "absent" is how an
     * upload silently eats a file it was told not to touch.
     */
    suspend fun exists(fileUrl: String, username: String, password: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(fileUrl).head()
                WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
                Http.client.newCall(builder.build()).execute().use { response ->
                    when (response.code) {
                        200 -> true
                        404 -> false
                        else -> throw WebDavException("Exists check failed with ${response.code}")
                    }
                }
            }
        }

    sealed interface PutResult {
        data object Uploaded : PutResult
        /** The server refused a non-overwriting PUT because the file is there. */
        data object AlreadyExists : PutResult
    }

    /**
     * Streams [stream] to [fileUrl] without buffering it in memory — a FLAC
     * can be a hundred megabytes, and holding two copies (ours plus OkHttp's)
     * is what gets a background upload killed.
     *
     * [contentLength] may be -1 when the size isn't knowable up front (a
     * `content://` row that won't say); OkHttp then sends chunked, which
     * Nextcloud and every RFC-compliant server accepts for PUT.
     *
     * Without [overwrite], `If-None-Match: *` makes the absence check atomic:
     * a 412 comes back instead of a clobbered file when something else won
     * the race between [exists] and this call.
     */
    suspend fun putFile(
        fileUrl: String,
        stream: InputStream,
        contentLength: Long,
        mimeType: String,
        username: String,
        password: String,
        overwrite: Boolean,
        onProgress: ((bytesWritten: Long) -> Unit)? = null,
    ): Result<PutResult> = withContext(Dispatchers.IO) {
        val again = rewinder(stream)
        val sent = runCatching {
            val body = StreamBody(stream, contentLength, mimeType.toMediaType(), onProgress)
            val builder = Request.Builder().url(fileUrl).put(body)
            if (!overwrite) builder.header("If-None-Match", "*")
            WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
            Http.client.newCall(builder.build()).execute().use { response ->
                when (response.code) {
                    in 200..299 -> PutResult.Uploaded
                    412 -> PutResult.AlreadyExists
                    409 -> throw Conflict("Upload failed with 409")
                    else -> throw WebDavException("Upload failed with ${response.code}")
                }
            }
        }
        // BitChord Audio: pCloud's WebDAV answers 409 in a folder it hasn't noticed yet (one its API
        // has just made) and for some files with nothing wrong: its API takes them.
        val conflict = sent.exceptionOrNull() is Conflict
        if (conflict && overwrite && contentLength >= 0 && again != null && again()) {
            val body = StreamBody(stream, contentLength, mimeType.toMediaType(), onProgress)
            if (PcloudApiBridge.upload(Http.client, fileUrl, body)) {
                runCatching { stream.close() }
                return@withContext Result.success(PutResult.Uploaded)
            }
        }
        runCatching { stream.close() }
        sent
    }

    /**
     * BitChord Audio: whether pCloud holds at [fileUrl] exactly what [file] is, by the SHA-1 it works
     * out from what it has; null when it can't be told (another server, or no session with its API).
     */
    suspend fun arrived(fileUrl: String, file: java.io.File): Boolean? = withContext(Dispatchers.IO) {
        val there = PcloudApiBridge.sha1(Http.client, fileUrl) ?: return@withContext null
        val digest = java.security.MessageDigest.getInstance("SHA-1")
        file.inputStream().use { s -> val b = ByteArray(64 * 1024); while (true) { val n = s.read(b); if (n < 0) break; digest.update(b, 0, n) } }
        digest.digest().joinToString("") { "%02x".format(it) } == there
    }

    private class Conflict(message: String) : WebDavException(message)

    /** What takes [stream] back to where it is now, for sending it again; null when it can't go back. */
    private fun rewinder(stream: InputStream): (() -> Boolean)? = when (stream) {
        is java.io.ByteArrayInputStream -> { stream.mark(0); { stream.reset(); true } }
        is java.io.FileInputStream -> runCatching { stream.channel.position() }.getOrNull()
            ?.let { at -> { runCatching { stream.channel.position(at) }.isSuccess } }
        else -> null
    }

    /** BitChord Audio: the whole of [fileUrl], streamed into [into]. Returns the byte count. */
    suspend fun download(fileUrl: String, username: String, password: String, into: java.io.File): Result<Long> =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(fileUrl)
                WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
                Http.client.newCall(builder.build()).execute().use { response ->
                    if (response.code !in 200..299) throw WebDavException("Download failed with ${response.code}" + bridgeNote(response))
                    val body = response.body ?: throw WebDavException("Empty response")
                    val said = body.contentLength()
                    into.outputStream().use { out -> body.byteStream().copyTo(out, 64 * 1024) }
                    if (said >= 0 && into.length() != said) throw WebDavException("Download cut short: ${into.length()} of $said bytes")
                }
                into.length()
            }
        }

    /** BitChord Audio: WebDAV MOVE of [fromUrl] onto [toUrl], replacing what is there. */
    suspend fun move(fromUrl: String, toUrl: String, username: String, password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(fromUrl).method("MOVE", null)
                    .header("Destination", toUrl)
                    .header("Overwrite", "T")
                WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
                Http.client.newCall(builder.build()).execute().use { response ->
                    if (response.code !in 200..299) throw WebDavException("Move failed with ${response.code}")
                }
            }
        }

    /** BitChord Audio: deletes [fileUrl] (a leftover temporary file). */
    suspend fun delete(fileUrl: String, username: String, password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(fileUrl).delete()
                WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
                Http.client.newCall(builder.build()).execute().use { response ->
                    if (response.code !in 200..299 && response.code != 404) throw WebDavException("Delete failed with ${response.code}")
                }
            }
        }

    /**
     * Creates the collection at [dirUrl], if it isn't one already. 405 means
     * something is already there, which is the happy path wearing an error
     * code; anything else out of 2xx is a real failure.
     */
    suspend fun ensureCollection(dirUrl: String, username: String, password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val builder = Request.Builder().url(dirUrl).method("MKCOL", null)
                WebDavConfig.basicAuthHeader(username, password)?.let { builder.header("Authorization", it) }
                Http.client.newCall(builder.build()).execute().use { response ->
                    if (response.code !in 200..299 && response.code != 405) {
                        throw WebDavException("Could not create folder (${response.code})")
                    }
                }
            }
        }

    /**
     * BitChord Audio: everything under [dirUrl], folders and files, in one request (pCloud lists a
     * folder whole). A failure when the server only gave its first level.
     */
    suspend fun tree(dirUrl: String, username: String, password: String): Result<List<Entry>> = withContext(Dispatchers.IO) {
        propfind(dirUrl, username, password, depth = "infinity").mapCatching { all ->
            val base = dirUrl.trimEnd('/').count { it == '/' } + 1
            fun level(e: Entry) = e.url.trimEnd('/').count { it == '/' }
            if (all.any { it.isCollection } && all.none { level(it) > base }) throw WebDavException(FIRST_LEVEL_ONLY)
            all
        }
    }

    /**
     * BitChord Audio: [tree], also of a folder whose folders are all empty, as one made seconds ago is
     * in pCloud's answer: when only the first level came, each folder in it is asked for by itself.
     */
    suspend fun wholeTree(dirUrl: String, username: String, password: String): Result<List<Entry>> = withContext(Dispatchers.IO) {
        runCatching {
            tree(dirUrl, username, password).getOrElse { error ->
                if (error !is WebDavException || error.message != FIRST_LEVEL_ONLY) throw error
                propfind(dirUrl, username, password).getOrThrow().flatMap { e ->
                    if (e.isCollection) listOf(e) + wholeTree(e.url.trimEnd('/') + "/", username, password).getOrThrow() else listOf(e)
                }
            }
        }
    }

    private const val FIRST_LEVEL_ONLY = "Only the first level was listed"

    /** "Wed, 25 Nov 2026 13:58:16 +0000" (pCloud) or "2026-11-25T13:58:16Z" (WebDAV). */
    internal fun dateOf(text: String?): Long? {
        val t = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { java.time.OffsetDateTime.parse(t, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
            .recoverCatching { java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli() }.getOrNull()
    }

    private fun propfind(dirUrl: String, username: String, password: String, depth: String = "1"): Result<List<Entry>> {
        return runCatching {
            val request = propfindRequest(dirUrl, depth, username, password)
            Http.client.newCall(request).execute().use { response ->
                if (response.code != 207 && response.code !in 200..299) {
                    throw WebDavException("Listing failed with ${response.code}" + bridgeNote(response), response.code)
                }
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return@runCatching emptyList()
                parseMultistatus(body, dirUrl)
            }
        }
    }

    /**
     * Parses a PROPFIND multistatus response. Pure function of the XML and the
     * directory it was asked of — the entry the server echoes back for the
     * directory itself is dropped.
     */
    fun parseMultistatus(xml: String, dirUrl: String): List<Entry> {
        if (xml.isBlank()) return emptyList()
        val doc = runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            factory.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8))
        }.getOrNull() ?: return emptyList()
        val responses = doc.getElementsByTagNameNS("*", "response")
        val out = ArrayList<Entry>(responses.length)
        for (i in 0 until responses.length) {
            val node = responses.item(i) as? Element ?: continue
            val href = node.getElementsByTagNameNS("*", "href").item(0)?.textContent?.trim().orEmpty()
            if (href.isEmpty()) continue
            val url = resolveHref(dirUrl, href)
            if (isSameUrl(url, dirUrl)) continue
            val displayName = node.getElementsByTagNameNS("*", "displayname")
                .item(0)?.textContent?.trim().orEmpty()
                .ifBlank { decodedName(url) }
            val resourceType = node.getElementsByTagNameNS("*", "resourcetype").item(0) as? Element
            val isCollection = resourceType
                ?.getElementsByTagNameNS("*", "collection")?.length?.let { it > 0 } == true
            val contentType = node.getElementsByTagNameNS("*", "getcontenttype")
                .item(0)?.textContent?.trim()?.takeIf { it.isNotBlank() }
            val size = node.getElementsByTagNameNS("*", "getcontentlength")
                .item(0)?.textContent?.trim()?.toLongOrNull()
            val modified = node.getElementsByTagNameNS("*", "getlastmodified")
                .item(0)?.textContent?.trim()?.takeIf { it.isNotBlank() }
            out.add(
                Entry(
                    url = url,
                    displayName = displayName,
                    isCollection = isCollection,
                    contentType = contentType,
                    size = size,
                    modified = modified,
                    created = dateOf(node.getElementsByTagNameNS("*", "creationdate").item(0)?.textContent),
                ),
            )
        }
        return out
    }

    fun resolveHref(baseUrl: String, href: String): String {
        val trimmed = href.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        val base = WebDavConfig.normalizeUrl(baseUrl)
        val schemeHost = base.substringBefore('/', "").let {
            // Keep "https://host" (and port) only.
            val schemeEnd = base.indexOf("://")
            if (schemeEnd < 0) return trimmed
            val pathStart = base.indexOf('/', schemeEnd + 3)
            if (pathStart < 0) base else base.substring(0, pathStart)
        }
        return if (trimmed.startsWith("/")) "$schemeHost$trimmed" else "$base/$trimmed"
    }

    private fun isSameUrl(a: String, b: String): Boolean {
        fun norm(u: String) = u.trim().trimEnd('/').lowercase()
        return norm(a) == norm(b)
    }

    private fun decodedName(url: String): String = runCatching {
        URLDecoder.decode(url.trimEnd('/').substringAfterLast('/'), "UTF-8")
    }.getOrDefault(url.trimEnd('/').substringAfterLast('/'))

    /**
     * `root/<segment>`, with the segment percent-encoded. `URLEncoder` is a
     * form encoder, so `+` (space) is rewritten to `%20` — a path is not a
     * query string.
     */
    fun joinUrl(root: String, segment: String): String {
        val encoded = URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        return "${root.trimEnd('/')}/$encoded"
    }

    /**
     * The name a track is stored under: `Artist - Title.ext`, or just the
     * title when there is no artist worth naming. Filesystem-hostile
     * characters never reach the server — a `/` in a title would otherwise
     * file it into a folder nobody asked for.
     */
    fun uploadFileName(title: String, artist: String, extension: String): String {
        val rawBase = if (!com.music.bitchord.data.model.UploadCredits.isNobody(artist)) "$artist - $title" else title
        val clean = rawBase
            .map { c -> if (c == '/' || c == '\\' || c.isISOControl()) '_' else c }
            .joinToString("")
            .trim().trim('.')
            .take(120)
            .ifBlank { "track" }
        val ext = extension.lowercase(Locale.ROOT).trimStart('.').takeIf { it.isNotBlank() } ?: "mp3"
        return "$clean.$ext"
    }

    /**
     * First name in `base`, `base (1)`, `base (2)`, … that isn't in [taken].
     * Compared case-insensitively: servers that ignore case would otherwise
     * hand back a "new" name that collides on disk.
     */
    fun resolveNumberedName(base: String, extension: String, taken: Set<String>): String {
        val lowered = taken.map { it.lowercase(Locale.ROOT) }.toSet()
        var candidate = "$base.$extension"
        var n = 1
        while (candidate.lowercase(Locale.ROOT) in lowered && n < 1000) {
            candidate = "$base ($n).$extension"
            n++
        }
        return candidate
    }

    open class WebDavException(message: String, val code: Int = 0) : Exception(message)

    /** BitChord Audio: the folder asked for isn't there (moved, renamed), as against not answered. */
    class FolderGone(message: String) : WebDavException(message, 404)

    private val RETRY_AFTER_MS = longArrayOf(3_000, 15_000, 60_000)

    /**
     * BitChord Audio: one folder of a long walk, asked for again when it fails: a walk of
     * thousands of folders was thrown away whole for one of them not answering.
     */
    private suspend fun propfindPatiently(dir: String, username: String, password: String): List<Entry> {
        for (wait in RETRY_AFTER_MS) {
            val error = propfind(dir, username, password).fold({ return it }, { it })
            if (error !is java.io.IOException && (error as? WebDavException)?.code !in setOf(429, 500, 502, 503, 504)) throw error
            kotlinx.coroutines.delay(maxOf(wait, (error as? PcloudHealth.Paused)?.waitMs ?: 0L))
        }
        return propfind(dir, username, password).getOrThrow()
    }

    private class StreamBody(
        private val stream: InputStream,
        private val length: Long,
        private val mime: MediaType?,
        private val onProgress: ((Long) -> Unit)?,
    ) : RequestBody() {
        override fun contentType(): MediaType? = mime
        override fun contentLength(): Long = length

        override fun writeTo(sink: BufferedSink) {
            var written = 0L
            // Left open: [putFile] closes it, after sending it again if it has to.
            val buffered = stream.source().buffer()
            var read: Long
            while (buffered.read(sink.buffer, 8192).also { read = it } != -1L) {
                written += read
                sink.flush()
                onProgress?.invoke(written)
            }
            if (length >= 0 && written != length) {
                throw IOException("Short upload: wrote $written of $length bytes")
            }
        }
    }
}
