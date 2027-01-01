package com.music.bitchord.data.catalog

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.canvas.AppleArtistArt
import com.music.bitchord.data.library.Gatherings
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteTagStore
import com.music.bitchord.data.video.PcloudVideos
import com.music.bitchord.data.video.VideoRef
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: a series or game page of the catalog v3 (SERIES_PAGES_SPEC.md): `page.json`
 * (names, hero, shows, sections) and each section's files, read as the page needs them.
 *
 * Every `song` becomes a [Song] that plays as the page says ([§4.2]): `play: "library"` from
 * your file in pCloud — the same row the library already has (joined by its BITCHORD_ID tag,
 * else by its path), so likes, plays and playlists stay on it — and `play: "ytm"` only for a
 * song that isn't in the library. One with neither is listed dimmed. YouTube Music's ids of a
 * song you have are a reference and are never played.
 */
object SeriesV3 {

    private const val TAG = "BitChord"
    private const val ALBUMS_AT_ONCE = 6
    private const val PAGES_KEPT = 4
    private const val SONGS_KEPT_MS = 10 * 60_000L

    /** Whether the section [id] is dubbed songs: "dubs", or one language's own tab ("dubs-es-ES"). */
    fun isDubs(id: String): Boolean = id == "dubs" || isDubLanguage(id)

    /** Whether the section [id] is the tab of one dub language, whichever it is ("dubs-es-ES"). */
    fun isDubLanguage(id: String): Boolean = id.startsWith("dubs-")

    class Show(
        val id: String,
        val title: String,
        val detail: String,
        val poster: String?,
        /** The [Saga] it belongs to, on a page that has them. */
        val saga: String? = null,
        /** The series it is a season of, named between the saga and it. */
        val group: String? = null,
        /** Its name under those two ("Sylvarant-hen (2007)"). */
        val heading: String = title,
    )

    /** A game with its sequels, remakes and series, gathered on a page of many ([Sagas]). */
    class Saga(val id: String, val title: String)

    class Section(
        val id: String,
        val title: String,
        val count: Int,
        val files: List<String>,
        /** The seasons' names go between its songs; without them, each song says its season (openings and endings). */
        val separated: Boolean = false,
        /** Set on the tab of the openings that lists the endings too ([ThemeOrder]). */
        val endings: Section? = null,
        /** What its openings alone are called, when [endings] is set. */
        val openingsName: String = title,
        /** Only its songs, one under the other: no albums, no headings, no chips (a tab per game: "plain" in page.json). */
        val plain: Boolean = false,
    )

    class Page(
        val kind: String,
        val id: String,
        val title: String,
        /** Japanese, romaji and English names, those that differ from [title]. */
        val otherNames: List<String>,
        val years: String?,
        val art: AppleArtistArt?,
        /** The header's videos (yours in pCloud), as full addresses. */
        val heroVideos: List<String>,
        val shows: List<Show>,
        val sections: List<Section>,
        /** Pages this one links to: ("games", "pokemon-games"). */
        val related: List<Pair<String, String>>,
        /** What its [shows] are gathered in, in order; empty on most pages. */
        val sagas: List<Saga> = emptyList(),
        /** Its name as the catalog has it, native one included. */
        val canonical: String = title,
    ) {
        val browseId: String get() = "${SeriesCatalog.PREFIX}$kind/$id"
        /**
         * The season of its songs that say none, on a page that had no seasons until a new one came:
         * the first, which has the page's own id. Null on any other page.
         */
        val firstShow: String? get() = shows.firstOrNull()?.id?.takeIf { it == id && shows.size > 1 }
        fun showTitle(id: String?): String? = shows.firstOrNull { it.id == id }?.title
    }

    /** The release a song is on: its id ("rel:…"), names, cover, date and kind. */
    data class Release(
        val id: String,
        val title: String,
        /** Its name in Japanese script, when it has one. */
        val titleJp: String?,
        val cover: String?,
        val date: String?,
        val type: String?,
    )

    /** What a section lists, in order. */
    sealed class Item {
        abstract val show: String?
        /** A dub's language ("es-ES"); null for everything else. */
        abstract val lang: String?

        data class Heading(val text: String, override val show: String?, override val lang: String? = null, val level: Int = 1) : Item()

        data class Track(
            val key: String,
            val slot: String?,
            override val show: String?,
            /** Null when it is neither in the library nor in YouTube Music: shown dimmed. */
            val song: Song?,
            val title: String,
            val subtitle: String,
            val cover: String?,
            val versions: Int,
            /** Its name in Japanese script, when it has one; [title] is then the Latin one. */
            val titleJp: String? = null,
            /** "original", "instrumental", "karaoke" (off vocal), "tv_size", "remix", "live", "localized"… */
            val version: String? = null,
            override val lang: String? = null,
            val year: Int? = null,
            val release: Release? = null,
            /** Listed under its album ([release]) in the section's file: that album's cover and name head it, even on its own. */
            val grouped: Boolean = false,
            /** The first episode it was the opening or ending of. */
            val episode: Int? = null,
            /** Where an opening or ending is in the catalog, to change it ([SeriesEdits]). */
            val place: SeriesEdits.Place? = null,
        ) : Item()

        data class Album(
            val id: String,
            val title: String,
            val subtitle: String,
            val cover: String?,
            override val show: String?,
            /** Only in YouTube Music: its album page there opens instead. */
            val ytmBrowseId: String? = null,
            val titleJp: String? = null,
            /** "single", "album", "compilation", "soundtrack"… */
            val type: String? = null,
            val date: String? = null,
            /** The discography group it is listed under ("singles", "soundtracks"…). */
            val group: String? = null,
            override val lang: String? = null,
            /** Its songs, once read ([withSongs]): listed under its cover and name. */
            val songs: List<Track>? = null,
        ) : Item()

        data class Video(
            val ref: String,
            val title: String,
            val subtitle: String,
            val rec: String?,
            override val show: String?,
            val thumb: String?,
            override val lang: String? = null,
        ) : Item()
    }

    // ── The page ───────────────────────────────────────────────────────────

    /** `page.json` of [kind]/[id] ("anime"/"pokemon"), or null when the series has no v3 page yet. */
    suspend fun page(kind: String, id: String): Page? {
        val path = "$kind/$id/page.json"
        // Made in the app: what is known of it here, until the Mac publishes it.
        SeriesEdits.createdPage("$kind/$id")?.takeIf { !CatalogStore.knows(path) }?.let { return parsePage(kind, id, it) }
        // A page the Mac has just added isn't in the manifest kept here yet: it is read again first.
        if (CatalogStore.isV3 && CatalogStore.paths("$kind/$id/").isEmpty() && !CatalogStore.knows(path)) return null
        val o = CatalogStore.json(path) ?: return null
        return runCatching { parsePage(kind, id, o) }.onFailure {
            TrackLog.w(TAG, "series page $kind/$id: page.json unreadable (${it.message})")
        }.getOrNull()
    }

    private suspend fun parsePage(kind: String, id: String, o: JSONObject): Page {
        val names = o.optJSONObject("names")
        val title = SeriesDisplay.titleOf(id) ?: names?.optString("canonical")?.takeIf { it.isNotBlank() }?.let(::shortTitle)
            ?: names?.optString("en")?.takeIf { it.isNotBlank() } ?: id
        val other = listOfNotNull(
            names?.optString("jp"),
            names?.optJSONArray("romaji")?.optString(0) ?: names?.optString("romaji"),
            names?.optString("en"),
        ).filter { it.isNotBlank() && it != title }.distinct()
        val years = o.optJSONArray("years")?.let { a ->
            val from = a.optInt(0, 0)
            val to = a.optInt(1, 0)
            when {
                from <= 0 -> null
                to <= 0 || to == from -> "$from"
                else -> "$from–$to"
            }
        }
        val hero = o.optJSONObject("hero")
        val poster = hero?.optString("poster")?.takeIf { it.isNotBlank() }
        val background = hero?.optString("background")?.takeIf { it.isNotBlank() } ?: hero?.optString("backgroundFile")?.takeIf { it.isNotBlank() }
        val logo = hero?.optString("logo")?.takeIf { it.isNotBlank() } ?: hero?.optString("logoFile")?.takeIf { it.isNotBlank() }
        val heroUrl = SeriesCatalog.anyUrl(background ?: poster)
        val art = heroUrl?.let { url ->
            AppleArtistArt(
                heroUrl = url,
                logoUrl = SeriesCatalog.anyUrl(logo),
                logoAspect = hero?.optDouble("logoAspect", 2.5)?.toFloat()?.takeIf { it > 0f } ?: 2.5f,
                videoUrl = null,
                background = 0xFF000000.toInt(),
                accent = 0,
                keyColor = null,
                keyed = false,
            )
        }
        val heroVideos = hero?.optJSONArray("localVideos").strings().mapNotNull { r ->
            VideoRef.decode(r)?.let(::playable)?.takeIf { it.site == VideoRef.Site.PCLOUD }?.id
        }
        // A game page lists its games ("entries") where a series lists its seasons.
        val listed = (o.optJSONArray("shows") ?: o.optJSONArray("entries")).objects()
        // A new season the app found, until the Mac lists it.
        val more = SeriesEdits.seasons("$kind/$id").filter { s -> listed.none { it.optString("id") == s.optString("id") } }
        // A page with no seasons gets its own as the first one with it, as the Mac does: its id is the page's.
        val own = if (listed.isEmpty() && more.isNotEmpty()) listOf(JSONObject().put("id", id).put("names", names ?: JSONObject())) else emptyList()
        val shows = (own + listed + more).map { s ->
            val sn = s.optJSONObject("names")
            val showYears = s.optJSONArray("years")?.let { a -> listOf(a.optInt(0, 0), a.optInt(1, 0)).filter { it > 0 }.distinct().joinToString("–") }
            Show(
                id = s.optString("id"),
                title = sn?.optString("en")?.takeIf { it.isNotBlank() } ?: sn?.optString("canonical")?.takeIf { it.isNotBlank() } ?: s.optString("id"),
                detail = listOfNotNull(showYears?.takeIf { it.isNotBlank() }, s.optString("episodes").takeIf { it.isNotBlank() }?.let { "ep. $it" }).joinToString(" · "),
                poster = SeriesCatalog.anyUrl(s.optString("poster").takeIf { it.isNotBlank() }),
                saga = s.optString("saga").takeIf { it.isNotBlank() },
                group = s.optString("group").takeIf { it.isNotBlank() },
                heading = s.optString("heading").takeIf { it.isNotBlank() } ?: sn?.optString("en")?.takeIf { it.isNotBlank() }
                    ?: sn?.optString("canonical")?.takeIf { it.isNotBlank() } ?: s.optString("id"),
            )
        }.filter { it.id.isNotBlank() }
        val sagas = o.optJSONArray("sagas").objects().mapNotNull { g ->
            val gid = g.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Saga(gid, g.optJSONObject("names")?.optString("canonical")?.takeIf { it.isNotBlank() } ?: gid)
        }
        val lang = Locale.getDefault().language
        val sections = o.optJSONArray("sections").objects().mapNotNull { s ->
            val sid = s.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val files = s.optJSONArray("parts").strings().ifEmpty { listOfNotNull(s.optString("file").takeIf { it.isNotBlank() }) }
            if (files.isEmpty()) return@mapNotNull null
            val t = s.optJSONObject("title")
            val name = t?.optString(lang)?.takeIf { it.isNotBlank() } ?: t?.optString("en")?.takeIf { it.isNotBlank() }
                ?: sid.replaceFirstChar { it.uppercase() }
            Section(sid, name, (s.optInt("count", 0) + if (sid in EDITED) SeriesEdits.delta("$kind/$id", sid) else 0).coerceAtLeast(0), files.map { "$kind/$id/$it" }, plain = s.optBoolean("plain"))
        }.toMutableList()
        // The first opening or ending of the page (or its first of any other), put in the app: its tab, with no file yet.
        for ((i, sid) in EDITED.withIndex()) {
            if (sections.any { it.id == sid } || !SeriesEdits.touches("$kind/$id", sid)) continue
            val name = when (lang) {
                "ja" -> listOf("オープニング", "エンディング", "映画", "挿入歌", "主題歌")
                "es" -> listOf("Openings", "Endings", "Películas", "Insert songs", "Temas principales")
                else -> listOf("Openings", "Endings", "Movies", "Insert songs", "Main themes")
            }[i]
            // After those that go before it.
            val at = sections.indexOfLast { s -> EDITED.indexOf(s.id) in 0 until i } + 1
            sections.add(at, Section(sid, name, SeriesEdits.delta("$kind/$id", sid).coerceAtLeast(0), emptyList()))
        }
        val related = ArrayList<Pair<String, String>>()
        o.optJSONObject("related")?.let { r ->
            r.optJSONArray("games").strings().forEach { related += "games" to it }
            r.optJSONArray("anime").strings().forEach { related += "anime" to it }
        }
        return Page(kind, id, title, other, years, art, heroVideos, shows, withThemes(ThemeOrder.Layout.of(o.optString("themes")), shows.size, sections, sagas.isNotEmpty()), related, sagas, names?.optString("canonical")?.takeIf { it.isNotBlank() } ?: title)
    }

    /** "Pokémon (ポケットモンスター)" → "Pokémon": the Latin name, the native one goes under it. */
    private fun shortTitle(canonical: String): String {
        val m = Regex("^(.*\\S)\\s*\\(([^()]*)\\)$").find(canonical) ?: return canonical
        val inner = m.groupValues[2]
        return if (inner.any { Character.UnicodeScript.of(it.code) in NATIVE }) m.groupValues[1] else canonical
    }

    private val NATIVE = setOf(Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HAN, Character.UnicodeScript.HANGUL)

    // ── Sections ───────────────────────────────────────────────────────────

    /**
     * The items of [section], its parts read in order and put together. Null when none of its
     * files could be read (the tab is then hidden); a part that can't be read is left out.
     */
    /** [sections] with the openings and endings as this series lists them: in one tab, or one each. */
    private suspend fun withThemes(asked: ThemeOrder.Layout?, seasons: Int, sections: List<Section>, sagas: Boolean): List<Section> {
        // In sagas, the page's own order: its openings and endings come in one tab already.
        if (sagas) return sections.map { if (it.id == "openings" || it.id == "endings") Section(it.id, it.title, it.count, it.files, separated = true) else it }
        val ops = sections.firstOrNull { it.id == "openings" }
        val eds = sections.firstOrNull { it.id == "endings" }
        val layout = ThemeOrder.layout(asked, ops?.count ?: 0, seasons) { ops?.let { perSeason(it) }.orEmpty() }
        if (layout.together && ops != null && eds != null) {
            val name = when (Locale.getDefault().language) {
                "es" -> "${ops.title} y ${eds.title.lowercase()}"
                "ja" -> "${ops.title}・${eds.title}"
                else -> "${ops.title} & ${eds.title.lowercase()}"
            }
            val both = Section(ops.id, name, ops.count + eds.count, ops.files, layout.separated, eds, ops.title)
            return sections.mapNotNull { if (it === ops) both else it.takeIf { s -> s !== eds } }
        }
        return sections.map { if (it === ops || it === eds) Section(it.id, it.title, it.count, it.files, layout.separated) else it }
    }

    /** How many openings each season has, from the section's files. */
    private suspend fun perSeason(section: Section): Collection<Int> = coroutineScope {
        section.files.chunked(ALBUMS_AT_ONCE).flatMap { few ->
            few.map { file -> async { CatalogStore.json(file) } }.awaitAll()
        }.filterNotNull().flatMap { o ->
            o.optJSONArray("entries").objects().map { e -> e.optString("show").ifBlank { o.optString("show") } }
        }.groupingBy { it }.eachCount().values
    }

    /** BitChord Audio: what the page [series] ("anime/pokemon") is made from, as last checked: its files, your changes and your library. */
    fun markOf(series: String): String =
        "${CatalogStore.markOf(series)}/${SeriesEdits.countOf(series)}/${WebDavRepository.version()}"

    /** What [section] lists: its files, in order; null when none can be read. */
    suspend fun section(page: Page, section: Section): List<Item>? = section(page, section, LibraryJoin(page.kind, page.id))

    private suspend fun section(page: Page, section: Section, library: LibraryJoin): List<Item>? =
        listed(page, section, library)?.let { Sagas.arrange(it, page.sagas, page.shows) }

    private suspend fun listed(page: Page, section: Section, library: LibraryJoin): List<Item>? {
        val listed = read(page, section, library)
        val eds = section.endings ?: return listed
        val more = read(page, eds, library)
        if (listed == null && more == null) return null
        return ThemeOrder.together(
            listed.orEmpty().filterIsInstance<Item.Track>(), more.orEmpty().filterIsInstance<Item.Track>(),
            page.shows.map { it.id }, section.separated, { page.showTitle(it) ?: it }, section.openingsName, eds.title,
        )
    }

    /** The sections whose songs can be changed in the app. */
    private val THEMES = listOf(SeriesEdits.OPENINGS, SeriesEdits.ENDINGS)
    private val EDITED = THEMES + listOf(SeriesEdits.MOVIES, SeriesEdits.INSERTS, SeriesEdits.MAIN)

    /** The page's openings and endings, each section's in its own order, to be changed: its section id and its songs. */
    suspend fun themes(page: Page): List<Pair<String, List<Item.Track>>> = songsOf(page, THEMES)

    /** As [themes], with the songs of its films, its insert songs and its main themes. */
    suspend fun placed(page: Page): List<Pair<String, List<Item.Track>>> = songsOf(page, EDITED)

    private suspend fun songsOf(page: Page, sections: List<String>): List<Pair<String, List<Item.Track>>> {
        val library = LibraryJoin(page.kind, page.id)
        val ids = if (page.sagas.isEmpty()) sections else sections - SeriesEdits.ENDINGS
        val known = page.sections.flatMap { listOfNotNull(it, it.endings) }
        return ids.map { id ->
            id to known.firstOrNull { it.id == id }?.let { read(page, it, library) }.orEmpty().filterIsInstance<Item.Track>()
        }
    }

    private suspend fun read(page: Page, section: Section, library: LibraryJoin): List<Item>? {
        if (section.id in EDITED) return readThemes(page, section, library)
        val out = ArrayList<Item>()
        var read = 0
        var lastShow: String? = null
        for (file in section.files) {
            val o = CatalogStore.json(file)
            if (o == null) {
                TrackLog.w(TAG, "series page ${page.id}: $file couldn't be read, so it isn't in ${section.id}")
                continue
            }
            read++
            runCatching {
                // A dub's parts: each item carries its language, chosen with the chips above the list.
                val lang = o.optString("lang").takeIf { it.isNotBlank() }
                val from = out.size
                parse(page, o, out, library, lastShow).also { lastShow = it }
                if (lang != null) for (i in from until out.size) out[i] = out[i].withLang(lang)
            }.onFailure { TrackLog.w(TAG, "series page ${page.id}: $file unreadable (${it.message})") }
        }
        if (read == 0) return null
        val tracks = out.count { it is Item.Track }
        val playable = out.count { it is Item.Track && it.song != null }
        TrackLog.d(TAG, "series page ${page.id}: ${section.id} — $read of ${section.files.size} files, $tracks songs ($playable to play, ${library.byTag} joined by BITCHORD_ID, ${library.byPath} by path, ${library.byAddress} by address)")
        return out
    }

    /** The openings or endings of [page], with what was changed in the app ([SeriesEdits]). */
    private suspend fun readThemes(page: Page, section: Section, library: LibraryJoin): List<Item>? {
        val files = section.files.mapNotNull { file ->
            CatalogStore.json(file).also { if (it == null) TrackLog.w(TAG, "series page ${page.id}: $file couldn't be read, so it isn't in ${section.id}") }
        }
        if (files.isEmpty() && section.files.isNotEmpty()) return null
        val base = files.flatMap { o ->
            val show = o.optString("show").takeIf { it.isNotBlank() }
            o.optJSONArray("entries").objects().map { SeriesEdits.placed(it, show) }
        }
        val entries = SeriesEdits.entries("${page.kind}/${page.id}", section.id, base, page.shows.map { it.id })
        val out = ArrayList<Item>()
        runCatching {
            var lastShow = parse(page, JSONObject().put("entries", JSONArray(entries)), out, library, null, section.id)
            // Songs listed any other way than by their place: as they are.
            for (o in files) {
                val rest = listOf("groups", "items", "tracks").filter { o.has(it) }
                if (rest.isNotEmpty()) lastShow = parse(page, JSONObject(o, rest.toTypedArray()), out, library, lastShow)
            }
        }.onFailure { TrackLog.w(TAG, "series page ${page.id}: ${section.id} unreadable (${it.message})") }
        val playable = out.count { it is Item.Track && it.song != null }
        TrackLog.d(TAG, "series page ${page.id}: ${section.id} — ${files.size} of ${section.files.size} files, ${entries.size} songs ($playable to play, ${library.byTag} joined by BITCHORD_ID, ${library.byPath} by path, ${library.byAddress} by address)")
        return out
    }

    private fun Item.withLang(l: String): Item = when (this) {
        is Item.Heading -> copy(lang = l)
        is Item.Track -> copy(lang = l)
        is Item.Album -> copy(lang = l)
        is Item.Video -> copy(lang = l)
    }

    /** Returns the last show it listed, so the next part doesn't repeat its heading. */
    private fun parse(page: Page, o: JSONObject, out: MutableList<Item>, library: LibraryJoin, lastShow: String?, section: String? = null): String? {
        var shown = lastShow
        noteGatherings(o, library)
        o.optJSONArray("entries").objects().forEach { e ->
            val show = e.optString("show").takeIf { it.isNotBlank() } ?: o.optString("show").takeIf { it.isNotBlank() } ?: page.firstShow
            if (show != null && show != shown) {
                shown = show
                out += Item.Heading(page.showTitle(show) ?: show, show)
            }
            val songJson = e.optJSONObject("song") ?: return@forEach
            val main = build(songJson, library)
            val versions = e.optJSONArray("versions").objects().mapNotNull { build(it, library)?.second }
            main?.second?.let { s -> CatalogSongs.versions(listOf(s) + versions) }
            val slot = e.optString("slot").takeIf { it.isNotBlank() }
            val movie = e.optJSONObject("movie")?.optJSONObject("names")?.let { n ->
                n.optString("en").takeIf { it.isNotBlank() } ?: n.optString("canonical")
            }
            out += track(songJson, main?.second, slot, show, listOfNotNull(movie, e.optString("theme").takeIf { it.isNotBlank() }), versions.size)
                .copy(episode = ThemeOrder.firstEpisode(e.optString("episodes")), place = section?.let { SeriesEdits.Place(it, e) })
        }
        o.optJSONArray("groups").objects().forEach { g ->
            val heading = g.optJSONObject("release")?.optString("title")?.takeIf { it.isNotBlank() }
                ?: g.optString("title").takeIf { it.isNotBlank() }
                ?: g.optString("id").takeIf { it.isNotBlank() }?.let(::groupName)
            val show = g.optString("show").takeIf { it.isNotBlank() }
                ?: g.optString("id").removePrefix("animethemes-").takeIf { g.optString("id").startsWith("animethemes-") }
            // BitChord Audio: an album's songs come under its cover and name (its own release, whatever
            // single each song also came out on), so the album's name isn't a heading as well.
            val album = releaseOf(g.optJSONObject("release"))?.takeIf { g.optJSONArray("songs").objects().isNotEmpty() }
            if (album == null) heading?.let { out += Item.Heading(if (g.optString("id").startsWith("animethemes-")) "AnimeThemes · " + (page.showTitle(show) ?: show) else it, show) }
            // Songs gathered from several releases (a dub's movie songs) in the order they came out;
            // an album's own tracks keep the album's order.
            val songs = g.optJSONArray("songs").objects()
            val oneRelease = g.optJSONObject("release")?.optString("id")?.isNotBlank() == true ||
                songs.mapNotNull { it.optJSONObject("release")?.optString("id")?.takeIf { id -> id.isNotBlank() } }.distinct().size == 1
            (if (oneRelease) songs else songs.sortedBy { yearOf(it) ?: Int.MAX_VALUE }).forEach { s ->
                val built = build(s, library)
                val t = track(s, built?.second, null, show, emptyList(), 0)
                out += if (album != null) t.copy(release = album, grouped = true) else t
            }
            g.optJSONArray("items").objects().forEach { item -> out += itemOf(page, item, show, g.optString("id").takeIf { it.isNotBlank() }) }
        }
        o.optJSONArray("items").objects().forEach { item -> out += itemOf(page, item, null) }
        o.optJSONArray("tracks").objects().forEach { s ->
            val built = build(s, library)
            out += track(s, built?.second, null, null, emptyList(), 0)
        }
        return shown
    }

    /** Whether a song's release [r] is only a folder of loose songs: by its id, or its cover where the page gives no id. */
    private fun isGathering(r: JSONObject, path: String? = null): Boolean =
        if (r.isNull("cover")) Gatherings.isRelease(r.optString("id")) else Gatherings.isCover(r.optString("cover"), path)

    private fun pathOf(song: JSONObject): String? = song.optJSONObject("library")?.optString("path")?.takeIf { it.isNotBlank() }

    /**
     * The releases of [o] that are only a folder of loose songs ([Gatherings]), told by the albums
     * the songs' own files say: their name and cover are one song's, not the others'. An album the
     * page lists as one (a group with its release) is taken at its word.
     */
    private fun noteGatherings(o: JSONObject, library: LibraryJoin) {
        val songs = o.optJSONArray("entries").objects().mapNotNull { it.optJSONObject("song") } + o.optJSONArray("tracks").objects() +
            o.optJSONArray("groups").objects().filter { it.optJSONObject("release") == null }.flatMap { it.optJSONArray("songs").objects() }
        songs.groupBy { s -> s.optJSONObject("release")?.let { r -> r.optString("id").ifEmpty { if (r.isNull("cover")) "" else r.optString("cover") } }.orEmpty() }.forEach { (id, of) ->
            if (id.isEmpty() || of.size < 3 || Gatherings.isRelease(id)) return@forEach
            val tracks = of.map { s -> Gatherings.Track(s.optJSONObject("library")?.let(library::peek)?.albumName, artistOf(s)) }
            if (Gatherings.gathers(tracks)) Gatherings.note(id, of.first().optJSONObject("release")?.optString("cover"))
        }
    }

    private fun itemOf(page: Page, item: JSONObject, groupShow: String?, group: String? = null): Item {
        val show = item.optString("show").takeIf { it.isNotBlank() } ?: groupShow
        val ref = item.optString("ref")
        if (ref.isNotBlank()) {
            val title = item.optString("title").ifBlank { item.optString("slot") }
            val detail = listOfNotNull(
                item.optString("slot").takeIf { it.isNotBlank() && it !in title },
                page.showTitle(show),
                item.optString("kind").takeIf { it == "creditless" }?.let { "creditless" },
                item.optInt("res", 0).takeIf { it > 0 }?.let { "${it}p" },
                item.optString("episodes").takeIf { it.isNotBlank() }?.let { "ep. $it" },
            ).joinToString(" · ")
            val thumb = VideoRef.decode(ref)?.let(::playable)?.takeIf { it.site == VideoRef.Site.PCLOUD }?.let { PcloudVideos.thumbUrl(it.id) }
                ?: page.shows.firstOrNull { it.id == show }?.poster
            return Item.Video(ref, title, detail, item.optString("rec").takeIf { it.isNotBlank() }, show, thumb)
        }
        val id = item.optString("id")
        val year = item.optString("date").take(4).takeIf { it.isNotBlank() }
        val subtitle = listOfNotNull(
            year,
            item.optString("type").takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() },
            item.optInt("tracks", 0).takeIf { it > 0 }?.let { "$it ♪" },
            if (item.optString("availability") == "ytm_only") "YouTube Music" else null,
        ).joinToString(" · ")
        val ytmOnly = item.optString("availability") == "ytm_only"
        val (latin, native) = names(item.optJSONObject("names"), item.optString("title").ifBlank { id })
        return Item.Album(
            id, latin, subtitle, SeriesCatalog.anyUrl(item.optString("cover").takeIf { it.isNotBlank() }), show,
            ytmBrowseId = item.optString("ytmBrowseId").takeIf { ytmOnly && it.startsWith("MPRE") },
            titleJp = native,
            type = item.optString("type").takeIf { it.isNotBlank() },
            date = item.optString("date").takeIf { it.isNotBlank() },
            group = group,
        )
    }

    private fun track(o: JSONObject, song: Song?, slot: String?, show: String?, extra: List<String>, versions: Int): Item.Track {
        val (title, titleJp) = names(o.optJSONObject("names"), titleOf(o))
        val artist = o.optJSONArray("artists").objects().mapNotNull { a ->
            val name = a.optString("name").takeIf { it.isNotBlank() }?.let { latinOf(it) } ?: return@mapNotNull null
            a.optString("character").takeIf { it.isNotBlank() && it != "null" }?.let { "$name (${latinOf(it)})" } ?: name
        }.joinToString(", ")
        val version = o.optString("version").takeIf { it.isNotBlank() && it != "null" }
        val subtitle = (listOf(artist) + extra.map(::latinOf) + listOfNotNull(version?.takeIf { it != "original" && it != "localized" }?.replace('_', ' ')))
            .filter { it.isNotBlank() }.joinToString(" · ")
        val rel = releaseOf(o.optJSONObject("release"))
        return Item.Track(
            key = o.optString("rec").ifBlank { title + artist },
            slot = slot,
            show = show,
            song = song,
            title = title,
            subtitle = subtitle,
            cover = song?.thumbnailUrl ?: coverOf(o),
            versions = versions,
            titleJp = titleJp,
            version = version,
            year = yearOf(o),
            release = rel,
        )
    }

    private fun releaseOf(r: JSONObject?): Release? {
        if (r == null) return null
        val id = r.optString("id").takeIf { it.isNotBlank() && !isGathering(r) } ?: return null
        val (rt, rj) = names(null, r.optString("title").ifBlank { id })
        return Release(id, rt, rj, SeriesCatalog.anyUrl(r.optString("cover").takeIf { it.isNotBlank() }), r.optString("date").takeIf { it.isNotBlank() }, r.optString("type").takeIf { it.isNotBlank() })
    }

    private fun yearOf(o: JSONObject): Int? =
        o.optInt("year", 0).takeIf { it > 0 } ?: o.optJSONObject("release")?.optString("date")?.take(4)?.toIntOrNull()

    /**
     * A name as shown and its Japanese one: "Mezase Pokémon Master (めざせポケモンマスター)" →
     * ("Mezase Pokémon Master", "めざせポケモンマスター"). The native name in brackets is left out
     * of what is shown; tapping an album's name shows it instead.
     */
    fun names(n: JSONObject?, fallback: String): Pair<String, String?> {
        val canonical = n?.optString("canonical")?.takeIf { it.isNotBlank() } ?: fallback
        val jp = n?.optString("jp")?.takeIf { it.isNotBlank() && it != "null" }
        val latin = latinOf(canonical)
        val native = jp ?: nativeOf(canonical)
        return latin to native?.takeIf { it != latin }
    }

    /** [s] without a bracketed name in Japanese (or Chinese, Korean) script. */
    fun latinOf(s: String): String {
        val out = s.replace(SPACED_BRACKETS) { m ->
            if (m.groupValues[1].any { Character.UnicodeScript.of(it.code) in NATIVE }) "" else m.value
        }.trim()
        return out.ifBlank { s }
    }

    private val SPACED_BRACKETS = Regex("\\s*[(（]([^()（）]*)[)）]")
    private val BRACKETED = Regex("[(（]([^()（）]*)[)）]")

    private fun nativeOf(s: String): String? = BRACKETED.findAll(s).map { it.groupValues[1] }
        .lastOrNull { inner -> inner.any { Character.UnicodeScript.of(it.code) in NATIVE } }
        ?: s.takeIf { t -> t.any { Character.UnicodeScript.of(it.code) in NATIVE } && t.none { it in 'A'..'z' } }

    /**
     * [items] for the seasons chosen ([shows]; null: all of them). A section whose items have no season
     * (dubs, character songs) is shown whole whatever is chosen.
     */
    fun filtered(items: List<Item>, shows: Set<String>?, lang: String? = null): List<Item> {
        val byLang = if (items.any { it.lang != null }) {
            val l = lang?.takeIf { w -> items.any { it.lang == w } } ?: defaultLang(items)
            items.filter { it.lang == null || it.lang == l }
        } else items
        if (shows == null || byLang.none { it.show != null }) return byLang
        return byLang.filter { it.show in shows }
    }

    /** The languages a section's items come in, in order. */
    fun languages(items: List<Item>): List<String> = items.mapNotNull { it.lang }.distinct()

    /** The language a dub section opens on: the phone's, else the first. */
    fun defaultLang(items: List<Item>): String? {
        val langs = languages(items)
        val mine = Locale.getDefault().language
        return langs.firstOrNull { it.substringBefore('-') == mine } ?: langs.firstOrNull()
    }

    fun languageLabel(code: String): String = languageName(code)

    // ── Albums ─────────────────────────────────────────────────────────────

    /** An album of the page ([releaseId] "rel:…"): its tracks, from `albums/<id>.json` and its parts. */
    suspend fun album(kind: String, pageId: String, releaseId: String): Pair<JSONObject, List<Song>>? {
        val base = "$kind/$pageId/albums/${releaseId.removePrefix("rel:")}"
        val o = CatalogStore.json("$base.json") ?: return null
        val library = LibraryJoin(kind, pageId)
        val songs = ArrayList<Song>()
        // Each song carries this album: played from here, the player's album button comes back to it.
        val albumPage = "${SeriesCatalog.PREFIX}$kind/$pageId#album/$releaseId"
        // BitChord Audio: numbered as this release lists them (its own track number, else its place
        // in the list) — never the number in the file, which may be another release's: one file
        // is reused by several albums, each in its own order. The file's tag is left as it is.
        var position = 0
        fun add(tracks: JSONArray?) = tracks.objects().forEach { t ->
            position++
            val built = build(t, library) ?: return@forEach
            val number = t.optJSONObject("release")?.optInt("track", 0)?.takeIf { it > 0 } ?: position
            val song = built.second.copy(albumId = albumPage, trackNumber = number)
            CatalogSongs.keep(built.first, song)
            songs += song
        }
        add(o.optJSONArray("tracks"))
        for (part in o.optJSONArray("parts").strings()) add(CatalogStore.json("$kind/$pageId/$part")?.optJSONArray("tracks"))
        return o to songs
    }

    /**
     * [album] of the page [kind]/[pageId] with its songs, from its own files; null when they can't
     * be read. Each song carries the album, as when it is played from the album's page ([album]).
     */
    private suspend fun withSongs(kind: String, pageId: String, album: Item.Album, library: LibraryJoin): Item.Album? {
        val o = CatalogStore.json("$kind/$pageId/albums/${album.id.removePrefix("rel:")}.json") ?: return null
        val lists = listOf(o.optJSONArray("tracks")) +
            o.optJSONArray("parts").strings().map { CatalogStore.json("$kind/$pageId/$it")?.optJSONArray("tracks") }
        val release = Release(album.id, album.title, album.titleJp, album.cover, album.date, album.type)
        val albumPage = "${SeriesCatalog.PREFIX}$kind/$pageId#album/${album.id}"
        var position = 0
        val songs = lists.flatMap { it.objects() }.map { t ->
            position++
            val number = t.optJSONObject("release")?.optInt("track", 0)?.takeIf { it > 0 } ?: position
            val song = build(t, library)?.second?.copy(albumId = albumPage, trackNumber = number)
            track(t, song, null, album.show, emptyList(), 0).copy(release = release, grouped = true)
        }
        return if (songs.isEmpty()) null else album.copy(songs = songs)
    }

    /**
     * [items] with the songs of its albums, read a few at a time from the top; [onRead] is given
     * the list after each few (false: no longer wanted). An album that can't be read stays a card.
     */
    suspend fun readAlbums(page: Page, items: List<Item>, onRead: suspend (List<Item>) -> Boolean) =
        readAlbums(page, items, LibraryJoin(page.kind, page.id), onRead)

    private suspend fun readAlbums(page: Page, items: List<Item>, library: LibraryJoin, onRead: suspend (List<Item>) -> Boolean) {
        val out = items.toMutableList()
        val wanted = items.indices.filter { (items[it] as? Item.Album)?.let { a -> a.songs == null } == true }
        // The first one alone: it lists the albums' folder, which the others then find listed.
        for (few in wanted.take(1).chunked(1) + wanted.drop(1).chunked(ALBUMS_AT_ONCE)) {
            val read = coroutineScope {
                few.map { i ->
                    async { i to runCatching { withSongs(page.kind, page.id, items[i] as Item.Album, library) }.getOrNull() }
                }.awaitAll()
            }
            read.forEach { (i, album) -> if (album != null) out[i] = album }
            if (!onRead(out.toList())) return
        }
        val got = out.count { it is Item.Album && it.songs != null }
        TrackLog.d(TAG, "series page ${page.id}: songs of $got of ${wanted.size} albums read")
    }

    /** The songs of the pages asked for last, and when they were read ([songsOf]). */
    private val songsRead = ConcurrentHashMap<String, Pair<Long, List<Song>>>()

    /** The songs of the page [browseId] are read again the next time: its lists have changed. */
    fun forget(browseId: String) { songsRead.remove(browseId) }

    /**
     * BitChord Audio: every song the page [browseId] lists that can play, once each: those of its
     * tabs first, then with those of its albums too, which are files of their own.
     */
    fun songsOf(browseId: String): Flow<List<Song>> = flow {
        songsRead[browseId]?.takeIf { System.currentTimeMillis() - it.first < SONGS_KEPT_MS }?.let { emit(it.second); return@flow }
        val (kind, id) = browseId.removePrefix(SeriesCatalog.PREFIX).split('/', limit = 2).takeIf { it.size == 2 } ?: return@flow
        val page = page(kind, id) ?: return@flow
        val library = LibraryJoin(kind, id)
        val items = page.sections.flatMap { section(page, it, library).orEmpty() }
        val listed = items.mapNotNull { (it as? Item.Track)?.song }.distinctBy { it.videoId }
        emit(listed)
        val albums = items.filterIsInstance<Item.Album>().filter { it.ytmBrowseId == null }.distinctBy { it.id }
        if (albums.isEmpty()) return@flow
        var read: List<Item> = albums
        readAlbums(page, albums, library) { read = it; true }
        val all = (listed + read.flatMap { a -> (a as Item.Album).songs.orEmpty().mapNotNull { it.song } }).distinctBy { it.videoId }
        if (songsRead.size >= PAGES_KEPT) songsRead.clear()
        songsRead[browseId] = System.currentTimeMillis() to all
        emit(all)
    }.catch { TrackLog.w(TAG, "series page $browseId: its songs could not be read (${it.message})") }.flowOn(Dispatchers.IO)

    // ── Songs ──────────────────────────────────────────────────────────────

    /** The page's song as one to play, with its rec; null when it can't play (neither file nor YouTube Music). */
    private fun build(o: JSONObject, library: LibraryJoin): Pair<String, Song>? {
        val rec = o.optString("rec").takeIf { it.isNotBlank() } ?: return null
        val title = titleOf(o)
        val artist = artistOf(o)
        val album = o.optJSONObject("release")?.takeUnless { isGathering(it, pathOf(o)) }?.optString("title")?.takeIf { it.isNotBlank() }
        val cover = coverOf(o)
        val seconds = o.optDouble("seconds", 0.0).takeIf { it > 0 }
        val duration = seconds?.let { val s = it.toInt(); "${s / 60}:${"%02d".format(s % 60)}" }
        val lib = o.optJSONObject("library")
        val ytm = o.optJSONObject("ytm")
        val play = o.optString("play").takeIf { it.isNotBlank() && it != "null" } ?: if (lib != null) "library" else null
        val song = when {
            play == "library" && lib != null -> library.songFor(lib)?.let { s ->
                s.copy(
                    title = title,
                    artist = artist.ifBlank { s.artist },
                    albumName = album ?: s.albumName,
                    thumbnailUrl = cover ?: s.thumbnailUrl,
                    durationText = s.durationText ?: duration,
                )
            }
            play == "ytm" -> ytm?.optString("videoId")?.takeIf { it.length == 11 }?.let { id ->
                Song(videoId = id, title = title, artist = artist, thumbnailUrl = cover ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg", durationText = duration, albumName = album)
            }
            else -> null
        } ?: return null
        CatalogSongs.put(rec, song, o.optString("work").takeIf { it.isNotBlank() }, o.optJSONArray("videos").objects().mapNotNull { v ->
            VideoRef.decode(v.optString("ref"))?.let(::playable)
        }, o.optString("version").takeIf { it.isNotBlank() && it != "null" }, ytm?.optString("videoId")?.takeIf { it.length == 11 }, library.page)
        CatalogSongs.also(rec, song, SeriesLinks.otherIds(o))
        return rec to song
    }

    /**
     * What the page [browseId] calls the song [rec], or the one YouTube Music has as [videoId]: its
     * title, artist and cover. Read from the page's files alone, those of [section] first: your
     * library isn't needed (nor loaded) for a name.
     */
    suspend fun namesOf(browseId: String, rec: String?, videoId: String, section: String?): Triple<String, String, String?>? {
        val base = browseId.removePrefix(SeriesCatalog.PREFIX) + "/"
        val files = CatalogStore.paths(base).map { it.removePrefix(base) }.filterNot { it == "page.json" || it.startsWith("videos") || it.startsWith("discography") }
            // The section's own, the other tabs, and last the albums, a file each.
            .sortedWith(compareBy({ section == null || !it.startsWith(section) }, { it.startsWith("albums/") }, { it }))
        for (path in files.take(NAME_FILES)) {
            val o = CatalogStore.json(base + path) ?: continue
            songIn(o, rec, videoId)?.let { return Triple(titleOf(it), artistOf(it), coverOf(it)) }
        }
        return null
    }

    private const val NAME_FILES = 60

    /** The song [rec] or [videoId] wherever it is in [node]. */
    private fun songIn(node: Any?, rec: String?, videoId: String): JSONObject? = when (node) {
        is JSONObject ->
            if (node.has("artists") && ((rec != null && node.optString("rec") == rec) || node.optJSONObject("ytm")?.optString("videoId") == videoId)) node
            else node.keys().asSequence().firstNotNullOfOrNull { songIn(node.opt(it), rec, videoId) }
        is JSONArray -> (0 until node.length()).firstNotNullOfOrNull { songIn(node.opt(it), rec, videoId) }
        else -> null
    }

    private fun titleOf(o: JSONObject): String {
        val n = o.optJSONObject("names")
        return n?.optString("canonical")?.takeIf { it.isNotBlank() } ?: n?.optString("en")?.takeIf { it.isNotBlank() }
            ?: o.optString("title").ifBlank { "?" }
    }

    internal fun artistOf(o: JSONObject): String = o.optJSONArray("artists").objects().mapNotNull { a ->
        val name = a.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        a.optString("character").takeIf { it.isNotBlank() && it != "null" }?.let { "$name ($it)" } ?: name
    }.joinToString(", ")

    private fun coverOf(o: JSONObject): String? =
        SeriesCatalog.anyUrl(o.optJSONObject("release")?.takeUnless { isGathering(it, pathOf(o)) }?.optString("cover")?.takeIf { it.isNotBlank() })

    /** A catalog video as the player takes it: a pCloud path made a full address. */
    fun playable(ref: VideoRef): VideoRef? = when (ref.site) {
        VideoRef.Site.PCLOUD -> if (ref.id.startsWith("http")) ref else {
            PcloudVideos.serverRoot()?.let { root -> VideoRef(VideoRef.Site.PCLOUD, root + SeriesCatalog.encodePath(ref.id.trimStart('/'))) }
        }
        VideoRef.Site.VK -> null
        else -> ref
    }

    private fun languageName(code: String): String =
        runCatching { Locale.forLanguageTag(code).getDisplayName(Locale.getDefault()).replaceFirstChar { it.uppercase() } }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: code

    private fun groupName(id: String): String = id.replace('_', ' ').replace('-', ' ').replaceFirstChar { it.uppercase() }

    /**
     * Joins a catalog song to your library: by its BITCHORD_ID tag (as read from the file),
     * else by its path, else the file's address — so a song keeps its likes and plays.
     * One for each reading of the page [kind]/[id].
     */
    private class LibraryJoin(kind: String, id: String) {
        val page = "$kind/$id"
        var byTag = 0
        var byPath = 0
        var byAddress = 0
        private val rootPath: String? by lazy {
            SeriesCatalog.libraryUrl()?.let { root -> runCatching { decode(java.net.URI(root.replace(" ", "%20")).rawPath) }.getOrNull() }
        }
        private fun keyed(songs: Collection<Song>): Map<String, Song> {
            val rp = rootPath ?: return emptyMap()
            val nfcRoot = Normalizer.normalize(rp, Normalizer.Form.NFC)
            val out = HashMap<String, Song>()
            for (s in songs) {
                val url = WebDavConfig.fileUrlOf(s.videoId) ?: continue
                val path = runCatching { decode(java.net.URI(url.replace(" ", "%20")).rawPath) }.getOrNull()
                    ?.let { Normalizer.normalize(it, Normalizer.Form.NFC) } ?: continue
                if (path.startsWith(nfcRoot)) out[pathKey(path.removePrefix(nfcRoot))] = s
            }
            return out
        }
        // BitChord Audio: each song looked for on its own: a page read the whole library for its few songs.
        private val inLibrary = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<Song>>()
        private fun atPath(path: String): Song? = inLibrary.getOrPut(pathKey(path)) {
            java.util.Optional.ofNullable(rootPath?.let { WebDavRepository.atPath(it.trim('/') + "/" + path.trim().trimStart('/')) })
        }.orElse(null)
        private fun byId(id: String): Song? = WebDavRepository.exact(id)
        /** Liked files by their path: a file the library list hasn't got keeps the id it was liked under. */
        private val likedByKey: Map<String, Song> by lazy { keyed(com.music.bitchord.data.LocalLikes.liked.value.values) }

        /** [songFor] without counting it as joined. */
        fun peek(lib: JSONObject): Song? {
            val (tag, path, address) = Triple(byTag, byPath, byAddress)
            return songFor(lib).also { byTag = tag; byPath = path; byAddress = address }
        }

        fun songFor(lib: JSONObject): Song? {
            val path = lib.optString("path").takeIf { it.isNotBlank() } ?: return null
            lib.optString("bitchordId").takeIf { it.isNotBlank() }?.let { id ->
                RemoteTagStore.urlOfBitchordId(id)?.let { url ->
                    val s = byId(WebDavConfig.idFor(url))
                    if (s != null) { byTag++; return s }
                }
            }
            atPath(path)?.let { byPath++; return it }
            likedByKey[pathKey(path)]?.let { byPath++; return it }
            val url = SeriesCatalog.songUrl(path) ?: return null
            byAddress++
            return byId(WebDavConfig.idFor(url)) ?: WebDavConfig.songFor(url, null)
        }

        private fun decode(s: String) = android.net.Uri.decode(s)
        private fun pathKey(p: String) = Normalizer.normalize(p.trim().trimStart('/'), Normalizer.Form.NFC).lowercase(Locale.ROOT)
    }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotBlank() } }
}

/**
 * BitChord Audio: what the catalog says about the songs of the series pages opened: each
 * one's videos (used by video mode as they are, in order — nothing searched), its other
 * versions ("Cambiar versión") and which song a `rec` is.
 */
object CatalogSongs {
    private const val MAX = 5000

    private class Info(val rec: String, val work: String?, val videos: List<VideoRef>, val version: String?, val page: String?)

    private val byId = ConcurrentHashMap<String, Info>()
    private val byRec = ConcurrentHashMap<String, Song>()
    private val versionsById = ConcurrentHashMap<String, List<Song>>()
    /** YouTube Music's id of a catalog song → its rec, for a copy of it liked or played from there. */
    private val recByYtm = ConcurrentHashMap<String, String>()

    fun put(rec: String, song: Song, work: String?, videos: List<VideoRef>, version: String? = null, ytmId: String? = null, page: String? = null) {
        if (byId.size > MAX) { byId.clear(); byRec.clear(); versionsById.clear(); recByYtm.clear() }
        val info = Info(rec, work, videos, version, page)
        byId[song.videoId] = info
        byRec[rec] = song
        if (ytmId != null) { recByYtm[ytmId] = rec; byId.putIfAbsent(ytmId, info) }
    }

    /** [ids]: other copies of [rec] on YouTube Music, tied to it in the app. */
    fun also(rec: String, song: Song, ids: List<String>) {
        val info = byId[song.videoId] ?: return
        ids.forEach { recByYtm[it] = rec; byId.putIfAbsent(it, info) }
    }

    /** [song] as the page lists it (an album's copy, carrying the album). */
    fun keep(rec: String, song: Song) { byRec[rec] = song }

    /** The catalog's version of [mediaId] ("instrumental", "karaoke"…), when it is a catalog song. */
    fun versionOf(mediaId: String): String? = byId[mediaId]?.version

    /** The rec of the catalog song YouTube Music lists as [videoId]. */
    fun recOfYtm(videoId: String): String? = recByYtm[videoId]

    /** The versions of one opening or ending (the original, TV size, karaoke…), for each of them. */
    fun versions(list: List<Song>) {
        val distinct = list.distinctBy { it.videoId }
        if (distinct.size < 2) return
        distinct.forEach { versionsById[it.videoId] = distinct }
    }

    /** The catalog's videos for [mediaId], best first; empty when it isn't a catalog song. */
    fun videosFor(mediaId: String): List<VideoRef> = byId[mediaId]?.videos.orEmpty()

    /** [song]'s other versions, itself included; empty when there are none. */
    fun versionsOf(song: Song): List<Song> = versionsById[song.videoId].orEmpty()

    fun songOfRec(rec: String): Song? = byRec[rec]

    /** The series page that listed [mediaId] ("anime/digimon"), the last one read. */
    fun pageOf(mediaId: String): String? = byId[mediaId]?.page

    /** The catalog song [mediaId] is (its rec), when a page listed it. */
    fun recOf(mediaId: String): String? = byId[mediaId]?.rec
}
