package com.music.bitchord.data.catalog

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * BitChord Audio: the files of the catalog v3 (SERIES_PAGES_SPEC.md §2), kept on the phone.
 *
 * Each file is checked with pCloud when it is used — a page opened, a song played — not all
 * of them when the app opens: the folder holding it is listed (one request, at most every
 * couple of minutes per folder; a page's whole folder, with those in it, in one) and the copy kept here is brought again only when pCloud's
 * size or date for it changed. So what the Mac rewrites shows the next time it is opened.
 * `manifest.json` (every file's path) is read once a day, or sooner when a page it doesn't
 * list is asked for. Without a connection the last copy is used.
 */
object CatalogStore {

    private const val TAG = "BitChord"
    private const val MANIFEST_EVERY_MS = 24L * 60 * 60 * 1000
    private const val MANIFEST_RETRY_MS = 10L * 60 * 1000
    /** How long a folder's listing is trusted before the next use asks pCloud again. */
    private const val FOLDER_FRESH_MS = 2L * 60 * 1000
    private const val MAX_BYTES = 2 * 1024 * 1024
    /** Text of the files kept parsed; a parsed one takes several times this. */
    // BitChord Audio: 1 MB of raw JSON is ~4 MB parsed (3 MB held ~12.3 MB in HeapCount).
    private const val MAX_PARSED_CHARS = 1024 * 1024

    @Volatile private var dir: File? = null
    /** Path → sha1 of the last manifest read (pCloud's, or the copy kept here). */
    @Volatile private var files: Map<String, String> = emptyMap()
    @Volatile private var schema = 0
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()
    /** Parsed files kept for a while: name shards, indexes and the page being looked at. */
    // BitChord Audio: by their size, not by how many: twelve of the big ones (2 MB of text, some
    // 15 MB once parsed) were most of the memory the app held.
    private val parsed = object : android.util.LruCache<String, Parsed>(MAX_PARSED_CHARS) {
        override fun sizeOf(key: String, value: Parsed) = value.chars.coerceAtLeast(1)
    }

    private class Parsed(val json: JSONObject, val chars: Int)

    private fun parse(path: String, text: String): JSONObject? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        parsed.put(path, Parsed(o, text.length))
        return o
    }

    /** What the parsed files take, as text, in KB (for the memory census). */
    fun parsedKb(): Int = parsed.size() / 1024

    /** The parsed pages let go of when memory is short; read again from the phone when asked for. */
    fun releaseParsed() = parsed.evictAll()

    /** Path → pCloud's "size|date" of the copy kept here (stamps.json). */
    private val localStamps = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Path → pCloud's "size|date" as last listed. */
    private val remoteStamps = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Catalog folder → when it was last listed. */
    private val folderListedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        dir = File(context.filesDir, "series_catalog/v3").apply { mkdirs() }
        // BitChord Audio: the kept manifest counts as read when it was written — a new start of
        // the app doesn't read the whole list again; that's once a day (or for a page it lacks).
        runCatching {
            File(dir, "manifest.json").takeIf { it.isFile }?.let { f ->
                if (readManifest(f.readText())) checkedAt = f.lastModified()
            }
        }
        runCatching {
            File(dir, "stamps.json").takeIf { it.isFile }?.readText()?.let { t ->
                val o = JSONObject(t)
                o.keys().forEach { k -> localStamps[k] = o.getString(k) }
            }
        }
    }

    /** Whether the catalog in pCloud (or the copy kept here) is v3. */
    val isV3: Boolean get() = schema >= 3

    /** Whether [path] is one of the catalog's files, as the manifest lists them. */
    fun has(path: String): Boolean = path in files

    /** The paths the manifest lists that start with [prefix]. */
    fun paths(prefix: String): List<String> = files.keys.filter { it.startsWith(prefix) }

    /**
     * Reads the manifest again (the list of the catalog's files) — once a day, or at once when
     * [force]. Nothing else is downloaded here: each file is checked when it is used.
     */
    suspend fun sync(force: Boolean = false) = withContext(Dispatchers.IO) {
        val every = if (force) MANIFEST_RETRY_MS else MANIFEST_EVERY_MS
        if (checkedAt != 0L && System.currentTimeMillis() - checkedAt < every && files.isNotEmpty()) return@withContext
        lock.withLock {
            if (checkedAt != 0L && System.currentTimeMillis() - checkedAt < every && files.isNotEmpty()) return@withLock
            // BitChord Audio: which folder is the library (weekly; one request when it hasn't moved).
            runCatching { com.music.bitchord.data.library.LibraryRoot.refresh() }
            val root = SeriesCatalog.rootUrl() ?: return@withLock
            checkedAt = System.currentTimeMillis()
            val text = read(root + "manifest.json") ?: run { diagnose(root); return@withLock }
            if (!readManifest(text)) {
                TrackLog.w(TAG, "series catalog v3: manifest.json isn't readable (${text.length} chars, starts '${text.take(40).replace('\n', ' ')}')")
                return@withLock
            }
            runCatching { write("manifest.json", text) }
            TrackLog.d(TAG, "series catalog v3: ${files.size} files listed (each is checked with pCloud when used)")
        }
    }

    /** BitChord Audio: the Mac has published something new: whatever is used next is checked with pCloud again. */
    fun expect() {
        folderListedAt.clear()
        checkedAt = 0L
    }

    /**
     * Whether the catalog has [path]: the manifest says so, or — when it doesn't — after
     * reading the manifest again (a page the Mac has just added).
     */
    suspend fun knows(path: String): Boolean {
        if (has(path)) return true
        sync(force = true)
        return has(path)
    }

    /**
     * The text of the catalog file [path] ("anime/pokemon/page.json"), brought up to date
     * with pCloud first ([ensureFresh]); the copy kept here when pCloud can't be reached.
     */
    suspend fun text(path: String): String? = withContext(Dispatchers.IO) {
        ensureFresh(path)
        runCatching { dir?.let { File(it, path) }?.takeIf { it.isFile }?.readText() }.getOrNull()
    }

    /**
     * Makes the copy of [path] kept here pCloud's current one: its folder is listed (at most
     * every couple of minutes) and the file brought again when its size or date changed.
     */
    private suspend fun ensureFresh(path: String) {
        val d = dir ?: return
        val local = File(d, path)
        val page = pageFolderOf(path)
        if (page != null) lockOf("$page/").withLock { listPage(page) }
        val folder = path.substringBeforeLast('/', "")
        if (page == null || folderListedAt[page] !in fresh()) lockOf("$folder/").withLock { listFolder(folder) }
        // BitChord Audio: one at a time per file. A page asked for twice at once brought each of
        // its files twice, and the two writes of a new file could leave it with none.
        lockOf(path).withLock { bring(path, local) }
    }

    private suspend fun bring(path: String, local: File) {
        val remote = remoteStamps[path]
        val mine = localStamps[path]
        if (local.isFile && (remote == null || remote == mine)) return
        if (fetch(path) != null && remote != null) {
            localStamps[path] = remote
            saveStamps()
        }
    }

    private val locks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private fun lockOf(key: String): Mutex = locks.getOrPut(key) { Mutex() }

    /** The folder of the page [path] is part of ("anime/pokemon" for "anime/pokemon/openings/x.json"); null for the catalog's other files. */
    internal fun pageFolderOf(path: String): String? =
        path.split('/').takeIf { it.size >= 3 && (it[0] == "anime" || it[0] == "games") }?.let { "${it[0]}/${it[1]}" }

    private fun fresh(): LongRange = System.currentTimeMillis().let { it - FOLDER_FRESH_MS + 1..it }

    /** Pages whose folder pCloud didn't list whole: folder by folder, for the rest of this run. */
    private val notWhole = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * BitChord Audio: the page's folder and those in it (openings, endings, albums…), in one
     * request: opening a page listed each one on its own, seven for a series.
     */
    private suspend fun listPage(page: String) {
        if (page in notWhole || folderListedAt[page] in fresh()) return
        val root = SeriesCatalog.rootUrl() ?: return
        val all = WebDavClient.tree(root + SeriesCatalog.encodePath(page) + "/", AppSettings.webdavUsername.value, AppSettings.webdavPassword.value)
        val listing = all.getOrNull() ?: run {
            // Not answered: the copies here serve until the next time. Answered otherwise: folder by folder.
            if (all.exceptionOrNull() is java.io.IOException) folderListedAt[page] = System.currentTimeMillis() else notWhole += page
            return
        }
        val now = HashMap<String, String>()
        for (e in listing) {
            if (e.isCollection) continue
            val path = SeriesCatalog.pathOfUrl(e.url)?.takeIf { it.startsWith("$page/") } ?: continue
            now[path] = "${e.size ?: ""}|${e.modified ?: ""}"
        }
        if (now.isEmpty()) { notWhole += page; return }
        remoteStamps.keys.removeAll { it.startsWith("$page/") && it !in now }
        remoteStamps += now
        folderListedAt[page] = System.currentTimeMillis()
    }

    /** What pCloud's files of the page [page] are now, as last listed: the same mark, the same page. */
    fun markOf(page: String): Int = remoteStamps.entries.filter { it.key.startsWith("$page/") }.sumOf { it.key.hashCode() * 31 + it.value.hashCode() }

    private suspend fun listFolder(folder: String) {
        val now = System.currentTimeMillis()
        if (now - (folderListedAt[folder] ?: 0L) < FOLDER_FRESH_MS) return
        val root = SeriesCatalog.rootUrl() ?: return
        val url = root + (if (folder.isEmpty()) "" else SeriesCatalog.encodePath(folder) + "/")
        val listing = WebDavClient.listFiles(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value).getOrNull()
        // BitChord Audio: not answered either: the copies here serve until the next time.
        folderListedAt[folder] = now
        if (listing == null) return
        for (e in listing) {
            if (e.isCollection) continue
            val name = java.text.Normalizer.normalize(e.displayName, java.text.Normalizer.Form.NFC)
            remoteStamps[if (folder.isEmpty()) name else "$folder/$name"] = "${e.size ?: ""}|${e.modified ?: ""}"
        }
    }

    @Volatile private var stampsSave: kotlinx.coroutines.Job? = null

    private fun saveStamps() {
        if (stampsSave?.isActive == true) return
        stampsSave = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + com.music.bitchord.data.JobCost("CatalogStore")).launch {
            kotlinx.coroutines.delay(5_000)
            val d = dir ?: return@launch
            runCatching {
                val o = JSONObject()
                localStamps.forEach { (k, v) -> o.put(k, v) }
                val tmp = File(d, "stamps.json.tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(File(d, "stamps.json"))) { File(d, "stamps.json").delete(); tmp.renameTo(File(d, "stamps.json")) }
            }
        }
    }

    /** [path] parsed, from a short-lived cache of the last files read. */
    suspend fun json(path: String): JSONObject? {
        // Checked with pCloud first: a copy brought again drops its parsed one.
        withContext(Dispatchers.IO) { ensureFresh(path) }
        parsed.get(path)?.let { return it.json }
        return runCatching { dir?.let { File(it, path) }?.takeIf { it.isFile }?.readText() }.getOrNull()?.let { parse(path, it) }
    }

    /** Only the copy kept here, without asking pCloud (for the search, which mustn't wait). */
    fun localJson(path: String): JSONObject? {
        parsed.get(path)?.let { return it.json }
        val f = dir?.let { File(it, path) }?.takeIf { it.isFile } ?: return null
        return runCatching { f.readText() }.getOrNull()?.let { parse(path, it) }
    }

    private suspend fun fetch(path: String): String? {
        val root = SeriesCatalog.rootUrl() ?: return null
        val text = read(root + SeriesCatalog.encodePath(path)) ?: return null
        val want = files[path]
        if (want != null && sha1(text.toByteArray()) != want) {
            TrackLog.d(TAG, "series catalog v3: $path doesn't match its sha1 in the manifest (being rewritten?) — kept anyway")
        }
        parsed.remove(path)
        // BitChord Audio: one cut short in pCloud never takes the place of a copy that can be read.
        if (parse(path, text) == null && localJson(path) != null) {
            TrackLog.w(TAG, "series catalog v3: $path can't be read as pCloud has it (${text.length} chars) — the copy kept here stays")
            return text
        }
        runCatching { write(path, text) }
        return text
    }

    private suspend fun read(url: String): String? =
        WebDavClient.readText(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, MAX_BYTES)
            .onFailure { TrackLog.w(TAG, "series catalog v3: reading $url failed: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull()?.takeIf { it.isNotBlank() }

    @Volatile private var diagnosed = false

    /**
     * BitChord Audio: the manifest couldn't be read — what WebDAV shows on the way to it (the
     * drive's top, the library, .bitchord-library), once per run, so the log says where the
     * path stops matching what pCloud has.
     */
    private suspend fun diagnose(root: String) {
        if (diagnosed) return
        diagnosed = true
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val lib = root.substringBeforeLast(".bitchord-library/")
        val top = lib.trimEnd('/').substringBeforeLast('/') + "/"
        for (dir in listOf(top, lib, "$lib.bitchord-library/", root)) {
            val folders = WebDavClient.listFolders(dir, user, pass)
            val files = WebDavClient.listFiles(dir, user, pass)
            val f = folders.getOrNull()
            val shown = f?.map { it.displayName }?.let { names ->
                val dots = names.filter { it.startsWith(".") }
                val wanted = names.filter { com.music.bitchord.data.library.LibraryRoot.isRoot(it) || it.equals(".bitchord-library", true) || it.equals("catalog", true) }
                "${names.size} folders (dot ones: ${dots.joinToString().ifEmpty { "none" }}; looked for: ${wanted.joinToString().ifEmpty { "none" }})"
            } ?: "folders: ${folders.exceptionOrNull()?.message}"
            val fileNote = files.getOrNull()?.let { list -> "${list.size} files${list.take(4).joinToString(prefix = " (", postfix = ")") { it.displayName }.takeIf { list.isNotEmpty() }.orEmpty()}" }
                ?: "files: ${files.exceptionOrNull()?.message}"
            TrackLog.w(TAG, "series catalog v3: WebDAV at $dir → $shown · $fileNote")
        }
    }

    private fun readManifest(text: String): Boolean {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return false
        val f = o.optJSONObject("files") ?: return false
        val map = HashMap<String, String>(f.length() * 2)
        f.keys().forEach { k -> f.optJSONObject(k)?.optString("sha1")?.takeIf { it.isNotBlank() }?.let { map[k] = it } }
        schema = o.optInt("schemaVersion", 0)
        files = map
        return true
    }

    private fun write(path: String, text: String) {
        val d = dir ?: return
        replace(File(d, path), text)
    }

    /**
     * Writes [text] as [f], whole: written beside it under a name of its own, then put in its
     * place, so nobody finds it missing or half written, not even with two writing it at once.
     */
    internal fun replace(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File.createTempFile("${f.name}.", ".tmp", f.parentFile)
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(f)) tmp.copyTo(f, overwrite = true)
        } finally {
            tmp.delete()
        }
    }

    private fun sha1(f: File): String? = runCatching { sha1(f.readBytes()) }.getOrNull()

    private fun sha1(b: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(b).joinToString("") { "%02x".format(it) }
}
