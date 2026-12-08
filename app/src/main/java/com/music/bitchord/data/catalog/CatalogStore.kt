package com.music.bitchord.data.catalog

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * BitChord Audio: the files of the catalog v3 (SERIES_PAGES_SPEC.md §2), kept on the phone.
 *
 * `manifest.json` lists every file with its sha1. It is asked for when the app opens and
 * every 30 minutes on Wi-Fi; a copy kept here whose sha1 no longer matches is asked for
 * again, and nothing else is downloaded by itself: a page, a section or a name shard is
 * fetched the first time it is needed ([text]). Without a connection the last copy is used,
 * whatever its sha1.
 */
object CatalogStore {

    private const val TAG = "BitChord"
    private const val WIFI_EVERY_MS = 30L * 60 * 1000
    private const val METERED_EVERY_MS = 6L * 60 * 60 * 1000
    private const val MAX_BYTES = 2 * 1024 * 1024

    @Volatile private var dir: File? = null
    /** Path → sha1 of the last manifest read (pCloud's, or the copy kept here). */
    @Volatile private var files: Map<String, String> = emptyMap()
    @Volatile private var schema = 0
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()
    /** Parsed files kept for a while: name shards, indexes and the page being looked at. */
    private val parsed = object : LinkedHashMap<String, JSONObject>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?) = size > 12
    }

    fun init(context: Context) {
        dir = File(context.filesDir, "series_catalog/v3").apply { mkdirs() }
        runCatching { File(dir, "manifest.json").takeIf { it.isFile }?.readText()?.let(::readManifest) }
    }

    /** Whether the catalog in pCloud (or the copy kept here) is v3. */
    val isV3: Boolean get() = schema >= 3

    /** Whether [path] is one of the catalog's files, as the manifest lists them. */
    fun has(path: String): Boolean = path in files

    /** The paths the manifest lists that start with [prefix]. */
    fun paths(prefix: String): List<String> = files.keys.filter { it.startsWith(prefix) }

    /**
     * Asks pCloud for the manifest again (at once when [force], or the first time; then every
     * 30 minutes on Wi-Fi, every few hours otherwise) and refreshes the copies kept here that
     * changed, plus the two indexes.
     */
    suspend fun sync(force: Boolean = false) = withContext(Dispatchers.IO) {
        val every = if (AppSettings.meteredConnection.value == false) WIFI_EVERY_MS else METERED_EVERY_MS
        if (!force && checkedAt != 0L && System.currentTimeMillis() - checkedAt < every) return@withContext
        lock.withLock {
            if (!force && checkedAt != 0L && System.currentTimeMillis() - checkedAt < every) return@withLock
            val root = SeriesCatalog.rootUrl() ?: return@withLock
            checkedAt = System.currentTimeMillis()
            val text = read(root + "manifest.json") ?: run { diagnose(root); return@withLock }
            val before = files
            if (!readManifest(text)) {
                TrackLog.w(TAG, "series catalog v3: manifest.json isn't readable (${text.length} chars, starts '${text.take(40).replace('\n', ' ')}')")
                return@withLock
            }
            runCatching { write("manifest.json", text) }
            if (!isV3) {
                TrackLog.d(TAG, "series catalog v3: manifest.json says schema $schema")
                return@withLock
            }
            val d = dir ?: return@withLock
            val stale = files.filter { (path, sha) ->
                val local = File(d, path)
                local.isFile && (before[path] != sha || sha1(local) != sha)
            }.keys + listOf("anime-index.json", "games-index.json").filter { it in files && !File(d, it).isFile }
            var got = 0
            for (path in stale) if (fetch(path) != null) got++
            synchronized(parsed) { stale.forEach { parsed.remove(it) } }
            TrackLog.d(TAG, "series catalog v3: ${files.size} files in pCloud, $got of ${stale.size} changed here brought up to date")
        }
    }

    /**
     * The text of the catalog file [path] ("anime/pokemon/page.json"): the copy kept here
     * when its sha1 is the manifest's, else from pCloud (and kept); the old copy when pCloud
     * can't be reached. Null when there is neither.
     */
    suspend fun text(path: String): String? = withContext(Dispatchers.IO) {
        val local = dir?.let { File(it, path) }
        val want = files[path]
        if (local != null && local.isFile && (want == null || sha1(local) == want)) {
            return@withContext runCatching { local.readText() }.getOrNull()
        }
        fetch(path) ?: runCatching { local?.takeIf { it.isFile }?.readText() }.getOrNull()
    }

    /** [path] parsed, from a short-lived cache of the last files read. */
    suspend fun json(path: String): JSONObject? {
        synchronized(parsed) { parsed[path] }?.let { return it }
        val o = text(path)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        synchronized(parsed) { parsed[path] = o }
        return o
    }

    /** Only the copy kept here, without asking pCloud (for the search, which mustn't wait). */
    fun localJson(path: String): JSONObject? {
        synchronized(parsed) { parsed[path] }?.let { return it }
        val f = dir?.let { File(it, path) }?.takeIf { it.isFile } ?: return null
        val o = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return null
        synchronized(parsed) { parsed[path] = o }
        return o
    }

    private suspend fun fetch(path: String): String? {
        val root = SeriesCatalog.rootUrl() ?: return null
        val text = read(root + SeriesCatalog.encodePath(path)) ?: return null
        val want = files[path]
        if (want != null && sha1(text.toByteArray()) != want) {
            TrackLog.d(TAG, "series catalog v3: $path doesn't match its sha1 in the manifest (being rewritten?) — kept anyway")
        }
        runCatching { write(path, text) }
        synchronized(parsed) { parsed.remove(path) }
        return text
    }

    private suspend fun read(url: String): String? =
        WebDavClient.readText(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, MAX_BYTES)
            .onFailure { TrackLog.w(TAG, "series catalog v3: reading $url failed: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull()?.takeIf { it.isNotBlank() }

    @Volatile private var diagnosed = false

    /**
     * BitChord Audio: the manifest couldn't be read — what WebDAV shows on the way to it (the
     * drive's top, Biblioteca, .bitchord-library), once per run, so the log says where the
     * path stops matching what pCloud has.
     */
    private suspend fun diagnose(root: String) {
        if (diagnosed) return
        diagnosed = true
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val top = root.substringBefore("/Biblioteca/") + "/"
        for (dir in listOf(top, "${top}Biblioteca/", "${top}Biblioteca/.bitchord-library/", root)) {
            val folders = WebDavClient.listFolders(dir, user, pass)
            val files = WebDavClient.listFiles(dir, user, pass)
            val f = folders.getOrNull()
            val shown = f?.map { it.displayName }?.let { names ->
                val dots = names.filter { it.startsWith(".") }
                val wanted = names.filter { it.equals("Biblioteca", true) || it.equals(".bitchord-library", true) || it.equals("catalog", true) }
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
        val f = File(d, path)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun sha1(f: File): String? = runCatching { sha1(f.readBytes()) }.getOrNull()

    private fun sha1(b: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(b).joinToString("") { "%02x".format(it) }
}
