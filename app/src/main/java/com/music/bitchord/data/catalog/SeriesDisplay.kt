package com.music.bitchord.data.catalog

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: the title and icon chosen for each series in the Mac's Visual Reviewer —
 * `Biblioteca/.bitchord-library/series-display.json`, apart from the catalog so that writing
 * the catalog again doesn't lose them:
 *
 * `{ "detective-conan": { "title": "Detective Conan", "icon": "series-icons/detective-conan.png", "aliases": ["Case Closed"] } }`
 *
 * The key is the page's id in the catalog; `icon` is relative to `.bitchord-library`. Every
 * field is optional, and so is the file: what is missing is the catalog's. A changed icon
 * comes under another file name, so pictures can be cached by their address.
 */
object SeriesDisplay {

    private const val TAG = "BitChord"
    private const val FILE = "series-display.json"
    private const val FRESH_MS = 2L * 60 * 1000
    private const val MAX_BYTES = 2 * 1024 * 1024

    class Look(val title: String?, val icon: String?, val aliases: List<String>)

    @Volatile private var dir: File? = null
    @Volatile private var looks: Map<String, Look> = emptyMap()
    /** pCloud's "size|date" of the copy kept here; null until it was compared in this run. */
    @Volatile private var stamp: String? = null
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()

    private val _version = MutableStateFlow(0)
    /** Goes up each time the titles or icons change. */
    val version: StateFlow<Int> = _version

    fun init(context: Context) {
        dir = File(context.filesDir, "series_catalog").apply { mkdirs() }
        File(dir, FILE).takeIf { it.isFile }?.let { f ->
            runCatching { parse(f.readText()) }.getOrNull()?.let(::use)
        }
    }

    fun of(id: String): Look? = looks[id]

    fun titleOf(id: String): String? = looks[id]?.title

    /** The series' icon as a full address, when it has one. */
    fun iconUrl(id: String): String? {
        val icon = looks[id]?.icon ?: return null
        if (icon.startsWith("https://") || icon.startsWith("http://")) return icon
        val root = SeriesCatalog.rootUrl()?.removeSuffix("catalog/") ?: return null
        return root + SeriesCatalog.encodePath(icon.trimStart('/'))
    }

    /** The names to find [id] by, besides the catalog's. */
    fun namesOf(id: String): List<String> = looks[id]?.let { listOfNotNull(it.title) + it.aliases }.orEmpty()

    /** Reads the file again when pCloud's changed; asked at most every couple of minutes. */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        if (System.currentTimeMillis() - checkedAt < FRESH_MS) return@withContext
        lock.withLock {
            if (System.currentTimeMillis() - checkedAt < FRESH_MS) return@withLock
            read()
            // One cut short by its caller (a search that timed out) doesn't count as asked.
            currentCoroutineContext().ensureActive()
            checkedAt = System.currentTimeMillis()
        }
    }

    private suspend fun read() {
        val root = SeriesCatalog.rootUrl()?.removeSuffix("catalog/") ?: return
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        // Not there (nothing chosen yet), or pCloud can't be reached: the copy kept here stays.
        val now = WebDavClient.listFiles(root, user, pass).getOrNull()
            ?.firstOrNull { it.displayName == FILE }
            ?.let { "${it.size ?: ""}|${it.modified ?: ""}" } ?: return
        if (now == stamp) return
        val text = WebDavClient.readText(root + FILE, user, pass, MAX_BYTES)
            .onFailure { TrackLog.w(TAG, "series display: reading $FILE failed: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull() ?: return
        val read = runCatching { parse(text) }
            .onFailure { TrackLog.w(TAG, "series display: $FILE isn't readable: ${it.message}") }
            .getOrNull() ?: return
        runCatching {
            val kept = File(dir, FILE)
            val tmp = File(dir, "$FILE.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(kept)) { kept.delete(); tmp.renameTo(kept) }
        }
        stamp = now
        use(read)
        TrackLog.d(TAG, "series display: ${read.count { it.value.title != null }} titles, ${read.count { it.value.icon != null }} icons")
    }

    private fun use(read: Map<String, Look>) {
        looks = read
        _version.value++
    }

    internal fun parse(text: String): Map<String, Look> {
        val o = JSONObject(text)
        val out = HashMap<String, Look>()
        o.keys().forEach { id ->
            val e = o.optJSONObject(id) ?: return@forEach
            fun str(k: String) = if (e.isNull(k)) null else e.optString(k).trim().takeIf { it.isNotEmpty() }
            val aliases = e.optJSONArray("aliases")
                ?.let { a -> (0 until a.length()).mapNotNull { i -> (a.opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() } } }
                .orEmpty()
            out[id] = Look(str("title"), str("icon"), aliases)
        }
        return out
    }
}
