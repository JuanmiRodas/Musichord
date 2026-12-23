package com.music.bitchord.data.catalog

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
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
 *
 * And the wallpaper and logo of each one, for its card: `catalog-hero.json`, beside it, by
 * kind and id, with the paths the page's own `hero` has ("assets/…"):
 *
 * `{ "anime/pokemon": { "background": "assets/anime/pokemon/background.jpg", "logo": "assets/anime/pokemon/logo.png" } }`
 */
object SeriesDisplay {

    private const val TAG = "BitChord"
    private const val FILE = "series-display.json"
    private const val HERO_FILE = "catalog-hero.json"
    private const val FRESH_MS = 2L * 60 * 1000
    private const val MAX_BYTES = 2 * 1024 * 1024

    class Look(val title: String?, val icon: String?, val aliases: List<String>)

    /** The pictures of a series' card: its wallpaper and its logo, as the catalog names them. */
    class Hero(val background: String?, val logo: String?)

    @Volatile private var dir: File? = null
    @Volatile private var looks: Map<String, Look> = emptyMap()
    /** "anime/pokemon" → its pictures. */
    @Volatile private var heroes: Map<String, Hero> = emptyMap()
    /** File → pCloud's "size|date" of the copy kept here; none until it was compared in this run. */
    private val stamps = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()

    private val _version = MutableStateFlow(0)
    /** Goes up each time the titles, icons or card pictures change. */
    val version: StateFlow<Int> = _version

    fun init(context: Context) {
        dir = File(context.filesDir, "series_catalog").apply { mkdirs() }
        File(dir, FILE).takeIf { it.isFile }?.let { f ->
            runCatching { parse(f.readText()) }.getOrNull()?.let(::use)
        }
        File(dir, HERO_FILE).takeIf { it.isFile }?.let { f ->
            runCatching { parseHeroes(f.readText()) }.getOrNull()?.let(::useHeroes)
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

    /** The round picture of the series whose page is [page] ("series:anime/pokemon"), as it changes; null when it has none. */
    fun photoOf(page: String): Flow<String?> {
        val id = idOf(page) ?: return flowOf(null)
        return version.map { iconUrl(id) }.distinctUntilChanged()
    }

    /** "series:anime/pokemon" (or one of its albums, "…#album/x") → "pokemon"; null when it isn't a series page. */
    internal fun idOf(page: String): String? =
        page.takeIf { it.startsWith(SeriesCatalog.PREFIX) }
            ?.removePrefix(SeriesCatalog.PREFIX)?.substringBefore('#')
            ?.substringAfter('/', "")?.takeIf { it.isNotEmpty() }

    /** The wallpaper of [key] ("anime/pokemon") as a full address; where the Mac files it when the list lacks it. */
    fun backgroundUrl(key: String): String? =
        SeriesCatalog.anyUrl(heroes[key]?.background ?: "assets/$key/background.jpg".takeIf { heroes.isNotEmpty() && key !in heroes })

    /** The logo of [key] ("anime/pokemon") as a full address; null when it has none. */
    fun logoUrl(key: String): String? = SeriesCatalog.anyUrl(heroes[key]?.logo)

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
        // Not there (nothing chosen yet), or pCloud can't be reached: the copies kept here stay.
        val listed = WebDavClient.listFiles(root, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value).getOrNull() ?: return
        val now = listed.associate { it.displayName to "${it.size ?: ""}|${it.modified ?: ""}" }
        readChanged(root, FILE, now[FILE], ::parse)?.let { read ->
            use(read)
            TrackLog.d(TAG, "series display: ${read.count { it.value.title != null }} titles, ${read.count { it.value.icon != null }} icons")
        }
        readChanged(root, HERO_FILE, now[HERO_FILE], ::parseHeroes)?.let { read ->
            useHeroes(read)
            TrackLog.d(TAG, "series display: ${read.count { it.value.background != null }} wallpapers, ${read.count { it.value.logo != null }} logos")
        }
    }

    /** The file [name] of [root] read with [parse] and kept, when pCloud's ([now]) isn't the copy kept here; else null. */
    private suspend fun <T> readChanged(root: String, name: String, now: String?, parse: (String) -> T): T? {
        if (now == null || now == stamps[name]) return null
        val text = WebDavClient.readText(root + name, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, MAX_BYTES)
            .onFailure { TrackLog.w(TAG, "series display: reading $name failed: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull() ?: return null
        val read = runCatching { parse(text) }
            .onFailure { TrackLog.w(TAG, "series display: $name isn't readable: ${it.message}") }
            .getOrNull() ?: return null
        runCatching {
            val kept = File(dir, name)
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(kept)) { kept.delete(); tmp.renameTo(kept) }
        }
        stamps[name] = now
        return read
    }

    private fun use(read: Map<String, Look>) {
        looks = read
        _version.value++
    }

    private fun useHeroes(read: Map<String, Hero>) {
        heroes = read
        _version.value++
    }

    internal fun parseHeroes(text: String): Map<String, Hero> {
        val o = JSONObject(text)
        val out = HashMap<String, Hero>()
        o.keys().forEach { key ->
            val e = o.optJSONObject(key) ?: return@forEach
            fun str(k: String) = if (e.isNull(k)) null else e.optString(k).trim().takeIf { it.isNotEmpty() }
            out[key] = Hero(str("background"), str("logo"))
        }
        return out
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
