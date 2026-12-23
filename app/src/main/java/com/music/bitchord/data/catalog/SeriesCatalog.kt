package com.music.bitchord.data.catalog

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.remote.FileName
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/**
 * BitChord Audio: the catalog of series, games and artists the Mac's mapping writes into
 * the library — `Biblioteca/.bitchord-library/catalog/` in pCloud (see CATALOG_SPEC.md):
 * `anime-index.json`, `games-index.json`, `artists-index.json` and a JSON per page
 * (`anime/<slug>.json`, `games/<slug>.json`, `artists/<slug>.json`), with their pictures
 * under `assets/`.
 *
 * Read tolerantly: the format is still settling, so an index may be a list, a map by slug
 * or an object holding either, and any field naming the page ("title", "names", "aliases",
 * "romaji"…) is searched. Copies are kept on the phone so pages open offline, and asked
 * for again from pCloud every few hours.
 */
object SeriesCatalog {

    private const val TAG = "BitChord"
    const val PREFIX = "series:"
    private const val REFRESH_MS = 6L * 60 * 60 * 1000
    private val KINDS = listOf("anime", "games", "artists")

    data class Entry(
        /** "anime", "games" or "artists". */
        val kind: String,
        val slug: String,
        val title: String,
        /** Every name the page goes by (romaji, Japanese, English, aliases). */
        val names: List<String>,
        /** A picture for the search row: poster or logo, as a full URL. */
        val image: String?,
        /** BitChord Audio: years and seasons, for the search row (catalog v3). */
        val detail: String? = null,
        /** BitChord Audio: the series' round icon ([SeriesDisplay]); null: [image] is shown. */
        val icon: String? = null,
    ) {
        val browseId: String get() = "$PREFIX$kind/$slug"
    }

    @Volatile private var dir: File? = null
    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()

    fun init(context: Context) {
        dir = File(context.filesDir, "series_catalog").apply { mkdirs() }
        // First: the pages are listed with the titles it gives.
        SeriesDisplay.init(context)
        runCatching { entries = readLocalIndexes() }
        CatalogStore.init(context)
        SeriesEdits.init(context)
    }

    fun isPage(browseId: String): Boolean = browseId.startsWith(PREFIX)

    fun entryOf(browseId: String): Entry? = entries.firstOrNull { it.browseId == browseId }
        ?: browseId.removePrefix(PREFIX).split('/', limit = 2).takeIf { it.size == 2 }?.let { (k, id) -> v3Entry(k, id) }

    /** The catalog's folder in pCloud: `<library>/.bitchord-library/catalog/` at the top of the drive ([LibraryRoot]). */
    fun rootUrl(): String? {
        val base = AppSettings.webdavUrl.value
        if (!WebDavConfig.isConfigured(base)) return null
        val top = runCatching {
            java.net.URI(WebDavConfig.normalizeUrl(base)).let { "${it.scheme}://${it.host}" }
        }.getOrNull() ?: return null
        return "$top/${android.net.Uri.encode(com.music.bitchord.data.library.LibraryRoot.name)}/.bitchord-library/catalog/"
    }

    /** The library's top in pCloud (where the pages' song paths start). */
    fun libraryUrl(): String? = rootUrl()?.removeSuffix(".bitchord-library/catalog/")

    /** [path] of the catalog (an asset, "assets/anime/pokemon/logo.svg") as a full URL. */
    fun assetUrl(path: String?): String? {
        val p = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (p.startsWith("http://") || p.startsWith("https://")) return p
        val root = rootUrl() ?: return null
        return root + encodePath(p.trimStart('/'))
    }

    /** A path of the library ("Pokémon/Openings/01 - …m4a") as a full URL. */
    fun libraryFileUrl(path: String): String? {
        val root = libraryUrl() ?: return null
        return root + encodePath(path.trimStart('/'))
    }

    /**
     * BitChord Audio: a path of the catalog v3 as a full URL, whatever it is relative to:
     * `assets/…` the catalog, `covers/…` the library's `.bitchord-library`, `OnlineOnly/…` (or a
     * `PCLOUD:` video) the top of pCloud, anything else the library ("Pokémon/Covers/…").
     */
    fun anyUrl(path: String?): String? {
        val p = path?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
        if (p.startsWith("http://") || p.startsWith("https://")) return p
        val root = rootUrl() ?: return null
        val clean = p.removePrefix("PCLOUD:").trimStart('/')
        return when {
            clean.startsWith("assets/") -> root + encodePath(clean)
            clean.startsWith("covers/") || clean.startsWith("catalog/") -> root.removeSuffix("catalog/") + encodePath(clean)
            p.startsWith("PCLOUD:") || clean.startsWith("OnlineOnly/") -> root.substringBeforeLast(".bitchord-library/catalog/").trimEnd('/').substringBeforeLast('/') + "/" + encodePath(clean)
            else -> libraryFileUrl(clean)
        }
    }

    /** BitChord Audio: the address of a song's file, [path] being as the catalog has it, or "PCLOUD:…" out of the library. */
    fun songUrl(path: String): String? = if (path.startsWith("PCLOUD:")) anyUrl(path) else libraryFileUrl(path)

    /**
     * BitChord Audio: [url] (a file or a picture of pCloud) as the catalog names it, the way back of
     * [anyUrl]: "Pokémon/…m4a" in the library, "covers/…" in its `.bitchord-library`, "PCLOUD:…" anywhere
     * else on the drive. Null when it isn't pCloud's.
     */
    fun pathOfUrl(url: String): String? {
        fun decoded(u: String) = runCatching { android.net.Uri.decode(java.net.URI(u.replace(" ", "%20")).rawPath) }.getOrNull()
            ?.let { Normalizer.normalize(it, Normalizer.Form.NFC).trimStart('/') }
        val library = libraryUrl() ?: return null
        val host = WebDavConfig.hostOf(url) ?: return null
        if (host != WebDavConfig.hostOf(library) && host !in com.music.bitchord.data.webdav.PcloudPreset.hosts) return null
        val path = decoded(url) ?: return null
        val root = decoded(library) ?: return null
        val inLibrary = if (path.startsWith(root, ignoreCase = true)) path.substring(root.length) else return "PCLOUD:$path"
        return inLibrary.removePrefix(".bitchord-library/catalog/").removePrefix(".bitchord-library/")
    }

    fun encodePath(p: String): String = p.split('/').joinToString("/") { seg ->
        android.net.Uri.encode(Normalizer.normalize(seg, Normalizer.Form.NFC))
    }

    // ── Search ─────────────────────────────────────────────────────────────

    /** Pages whose names match [query], best first: the whole name, its start, then anywhere. */
    suspend fun search(query: String, limit: Int = 6): List<Entry> {
        // BitChord Audio: the catalog v3's names and indexes (SERIES_PAGES_SPEC §7), when there is one.
        if (CatalogStore.isV3) {
            val hits = runCatching { CatalogSearch.search(query) }.getOrDefault(emptyList())
            return hits.mapNotNull { v3Entry(it.kind, it.id) }.distinctBy { it.browseId }.take(limit)
        }
        val q = key(query)
        if (q.length < 2) return emptyList()
        return entries.mapNotNull { e ->
            val keys = e.names.map(::key).filter { it.isNotEmpty() }
            val score = when {
                keys.any { it == q } -> 0
                keys.any { it.startsWith(q) } -> 1
                keys.any { q in it } -> 2
                q.length >= 4 && keys.any { it.length >= 4 && it in q } -> 3
                else -> return@mapNotNull null
            }
            score to e
        }.sortedWith(compareBy<Pair<Int, Entry>> { it.first }.thenBy { it.second.title.length })
            .map { it.second }.take(limit)
    }

    /**
     * BitChord Audio: [search] while the query is being typed: only what is kept on the phone,
     * so it answers at once. [warmUp] brings what it reads up to date.
     */
    suspend fun searchTyped(query: String, limit: Int = 4): List<Entry> = withContext(Dispatchers.IO) {
        if (!CatalogStore.isV3) return@withContext search(query, limit)
        val short = CatalogSearch.key(query).length < 3
        runCatching { CatalogSearch.search(query, local = true) }.getOrDefault(emptyList())
            // Two letters are in the middle of too many names: only the start of one counts.
            .filter { !short || it.rank < CatalogSearch.ANYWHERE }
            .mapNotNull { v3Entry(it.kind, it.id) }.distinctBy { it.browseId }.take(limit)
    }

    /** BitChord Audio: the indexes and the chosen titles and icons, made pCloud's current ones. */
    suspend fun warmUp() {
        runCatching { SeriesDisplay.refresh() }
        if (!CatalogStore.isV3) return
        for (kind in listOf("anime", "games")) runCatching { CatalogStore.json("$kind-index.json") }
    }

    private fun key(s: String) = FileName.key(Normalizer.normalize(s, Normalizer.Form.NFKC))

    // ── Loading ────────────────────────────────────────────────────────────

    /** Asks pCloud for the indexes again, unless that was done in the last few hours ([force]: now). */
    suspend fun refresh(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!force && System.currentTimeMillis() - checkedAt < REFRESH_MS && entries.isNotEmpty()) return@withContext
        lock.withLock {
            if (!force && System.currentTimeMillis() - checkedAt < REFRESH_MS && entries.isNotEmpty()) return@withLock
            val root = rootUrl() ?: return@withLock
            checkedAt = System.currentTimeMillis()
            // BitChord Audio: the catalog v3 — its manifest, and the copies here that changed.
            runCatching { CatalogStore.sync() }.onFailure { TrackLog.w(TAG, "series catalog v3: sync failed: ${it.javaClass.simpleName} ${it.message}") }
            warmUp()
            if (CatalogStore.isV3) {
                SeriesEdits.refresh()
                return@withLock
            }
            var got = 0
            for (name in KINDS.map { "$it-index.json" } + "manifest.json") {
                val text = read(root + name) ?: continue
                runCatching { File(dir, name).writeText(text) }
                got++
            }
            if (got > 0) {
                entries = readLocalIndexes()
                TrackLog.d(TAG, "series catalog: ${entries.size} pages (${entries.groupBy { it.kind }.map { "${it.key} ${it.value.size}" }.joinToString()})")
            } else {
                TrackLog.d(TAG, "series catalog: none in pCloud yet ($root)")
            }
        }
    }

    /** A page's JSON: from pCloud when it can be reached, else the copy kept on the phone. */
    suspend fun page(kind: String, slug: String): JSONObject? = withContext(Dispatchers.IO) {
        val name = "$kind/$slug.json"
        val local = File(dir, name)
        val text = rootUrl()?.let { read(it + encodePath(name)) }?.also {
            runCatching { local.parentFile?.mkdirs(); local.writeText(it) }
        } ?: runCatching { local.takeIf { it.isFile }?.readText() }.getOrNull()
        text?.let { runCatching { JSONObject(it) }.getOrNull() }
    }

    private suspend fun read(url: String): String? =
        WebDavClient.readText(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, 24 * 1024 * 1024)
            .onFailure { TrackLog.w(TAG, "series catalog: reading $url failed: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull()?.takeIf { it.isNotBlank() }

    /** BitChord Audio: a series or game of the catalog v3, as its index lists it (with the page's seasons, when kept here). */
    private fun v3Entry(kind: String, id: String): Entry? {
        val items = CatalogStore.localJson("$kind-index.json")?.optJSONArray("items")
        val item = (0 until (items?.length() ?: 0)).mapNotNull { items?.optJSONObject(it) }.firstOrNull { it.optString("id") == id }
            // Made in the app, and not in the catalog yet.
            ?: SeriesEdits.created(kind).firstOrNull { it.optString("id") == id } ?: return null
        val n = item.optJSONObject("names")
        val title = SeriesDisplay.titleOf(id) ?: n?.optString("en")?.takeIf { it.isNotBlank() } ?: n?.optString("canonical")?.takeIf { it.isNotBlank() } ?: id
        val years = item.optJSONArray("years")?.let { a -> listOf(a.optInt(0, 0), a.optInt(1, 0)).filter { it > 0 }.distinct().joinToString("–") }
        val page = CatalogStore.localJson("$kind/$id/page.json")
        val seasons = (page?.optJSONArray("shows") ?: page?.optJSONArray("entries"))?.length()?.takeIf { it > 0 }
        val native = n?.optString("jp")?.takeIf { it.isNotBlank() && it != title }
        val detail = listOfNotNull(native, years?.takeIf { it.isNotBlank() }, seasons?.let { "$it ▤" }).joinToString(" · ").takeIf { it.isNotBlank() }
        return Entry(kind, id, title, (CatalogSearch.namesOf(n) + SeriesDisplay.namesOf(id)).distinct(), anyUrl(item.optString("cover").takeIf { it.isNotBlank() } ?: item.optString("logo").takeIf { it.isNotBlank() }), detail, SeriesDisplay.iconUrl(id))
    }

    private fun readLocalIndexes(): List<Entry> {
        val d = dir ?: return emptyList()
        val out = ArrayList<Entry>()
        for (kind in KINDS) {
            val f = File(d, "$kind-index.json").takeIf { it.isFile } ?: continue
            val root: Any = runCatching { org.json.JSONTokener(f.readText()).nextValue() }.getOrNull() ?: continue
            itemsOf(root).forEach { (slugHint, o) -> entryOf(kind, slugHint, o)?.let(out::add) }
        }
        return out.distinctBy { it.browseId }
    }

    /** The page objects of an index, each with the key it was filed under (its slug, in a map). */
    private fun itemsOf(root: Any): List<Pair<String?, JSONObject>> = when (root) {
        is JSONArray -> (0 until root.length()).mapNotNull { root.optJSONObject(it)?.let { o -> null to o } }
        is JSONObject -> {
            val list = listOf("items", "entries", "pages", "series", "anime", "games", "artists", "index")
                .firstNotNullOfOrNull { k -> root.opt(k)?.takeIf { it is JSONArray || it is JSONObject } }
            if (list != null) itemsOf(list)
            else root.keys().asSequence().mapNotNull { k -> root.optJSONObject(k)?.let { k to it } }.toList()
        }
        else -> emptyList()
    }

    private fun entryOf(kind: String, slugHint: String?, o: JSONObject): Entry? {
        val slug = listOf("slug", "id", "key").firstNotNullOfOrNull { o.optString(it).takeIf(String::isNotBlank) }
            ?: slugHint ?: return null
        val names = LinkedHashSet<String>()
        collectNames(o, names, 0)
        val title = SeriesDisplay.titleOf(slug) ?: listOf("title", "name", "displayName", "romaji", "titleRomaji").firstNotNullOfOrNull {
            o.optString(it).takeIf(String::isNotBlank)
        } ?: (o.optJSONObject("names")?.let { n -> listOf("romaji", "en", "english", "ja", "japanese").firstNotNullOfOrNull { n.optString(it).takeIf(String::isNotBlank) } })
            ?: names.firstOrNull() ?: slug
        names += title
        names += slug.replace('-', ' ')
        names += SeriesDisplay.namesOf(slug)
        val hero = o.optJSONObject("hero")
        val image = listOf("poster", "posterFile", "logo", "logoFile", "image", "thumbnail").firstNotNullOfOrNull { k ->
            (o.optString(k).takeIf(String::isNotBlank) ?: hero?.optString(k)?.takeIf(String::isNotBlank))
        }?.let(::assetUrl)
        return Entry(kind, slug, title, names.filter { it.isNotBlank() }, image, icon = SeriesDisplay.iconUrl(slug))
    }

    private val NAME_KEY = Regex("(?i)name|title|alias|romaji|japanese|english|^ja$|^en$|^es$|kana|native")

    private fun collectNames(node: Any?, into: MutableSet<String>, depth: Int, named: Boolean = false) {
        if (depth > 3) return
        when (node) {
            is String -> if (named && node.length in 2..120) into += node.trim()
            is JSONArray -> for (i in 0 until node.length()) collectNames(node.opt(i), into, depth + 1, named)
            is JSONObject -> node.keys().forEach { k ->
                if (k == "hero" || k == "shelves" || k == "videos") return@forEach
                collectNames(node.opt(k), into, depth + 1, named || NAME_KEY.containsMatchIn(k))
            }
        }
    }
}
