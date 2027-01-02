package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.StreamJson
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.video.VideoMode
import com.music.bitchord.data.video.VideoRef
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: artist pages laid out by hand, as the Mac leaves them in
 * `Biblioteca/.bitchord-library/releases/artist-pages/`:
 *
 *     pages.json     { version, date, known: [YouTube Music album ids the page accounts for],
 *                      youtube: [videoIds to play from YouTube Music, not from a lossless file],
 *                      artists: { "<key>": { name, channel?, sections: [
 *                        { kind: albums|singles|lives|events|compilations, title?, items: [card] },
 *                        { kind: soundtracks, groups: [ { id, t, d, first, n, c?, albums: [card], singles: [card] } ] },
 *                        { kind: projects, artists: ["<key>"] } ] } } }
 *                    card = { id, t title, d date, n tracks, s yt|own|both, a? singer, c? cover }
 *     releases.json  { "<card id>": { t, d, a, c?, tr: [ {d? disc, n? number, t, s? seconds,
 *                      p? file, v? videoId, x? 1 = lossless} ], vid?: [ {t, p} ] } }
 *
 * A release may say its folder in Biblioteca (`dir`: the album "dir:<folder>" of the release mapping
 * is this one), and a track the other copies of it there (`same: [files]`) and the file of OnlineOnly
 * it played from before (`po`): a like of any of them is the track's.
 *
 * A card and its release may carry `was: [ids they had before]`: a cover picked for the old id
 * stays theirs, and what the phone kept under it (a queue, a playlist, the statistics) opens them.
 *
 * Files and covers are paths [SeriesCatalog.anyUrl] reads: `OnlineOnly/…` from the top of
 * pCloud, `covers/…`, or relative to Biblioteca. Cards come newest first, and each release
 * once whatever it is played from. An artist who isn't in pages.json keeps the page built from
 * YouTube Music and the library ([OwnLibrary.mergeArtist]).
 *
 * Only pages.json is held in memory; releases.json is read entry by entry when one is opened.
 */
object ArtistPages {

    private const val TAG = "BitChord"
    private const val ROOT = ".bitchord-library/releases/artist-pages/"
    private const val PAGES = "pages.json"
    private const val RELEASES = "releases.json"
    private const val PREFS = "bitchord_artist_pages"
    private const val LIST_EVERY_MS = 2L * 60 * 1000

    const val PREFIX = "artistpage:"
    private const val GROUP = PREFIX + "group/"
    private const val ARTIST = PREFIX + "artist/"
    private const val RELEASE = PREFIX + "release/"

    class Card(
        val id: String,
        val title: String,
        /** "YYYY", "YYYY-MM" or "YYYY-MM-DD"; "" when unknown. */
        val date: String,
        val source: String,
        /** Who sings it, when it isn't the page's artist. */
        val singer: String? = null,
        val cover: String? = null,
        /** The ids it had before (one of the Mac's own, until its album at YouTube Music was found). */
        val was: List<String> = emptyList(),
    ) {
        val year: String get() = date.take(4)
    }

    class Group(
        val id: String,
        val title: String,
        val date: String,
        val first: String,
        val cover: String?,
        val albums: List<Card>,
        val singles: List<Card>,
    )

    class Section(
        val kind: String,
        val title: String? = null,
        val items: List<Card> = emptyList(),
        val groups: List<Group> = emptyList(),
        val artists: List<String> = emptyList(),
    )

    class Artist(val key: String, val name: String, val channel: String?, val sections: List<Section>)

    class Pages(val known: Set<String>, val youtube: Set<String>, val artists: Map<String, Artist>, /** When it was laid out, "YYYY-MM-DD". */ val date: String = "")

    /** A release of yours the layout doesn't have yet: its card, on shelf [kind]. */
    class New(val kind: String, val year: String, val item: ShelfItem)

    /** The names of the shelves, in the app's language. */
    class Labels(
        val albums: String,
        val singles: String,
        val soundtracks: String,
        val projects: String,
        val lives: String,
        val events: String,
        val compilations: String,
        val videos: String,
        /** "18 releases". */
        val releases: (Int) -> String,
    )

    /** One page to show: its songs and its shelves. */
    class View(val title: String, val subtitle: String, val cover: String?, val songs: List<Song>, val sections: List<HomeShelf>)

    @Volatile private var dir: File? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var held: Pair<String, Pages>? = null
    @Volatile private var listedAt = 0L
    private val lock = Mutex()

    fun init(context: Context) {
        if (dir != null) return
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        dir = File(context.filesDir, "artist-pages").also { it.mkdirs() }
        kotlin.concurrent.thread(name = "artist-pages", isDaemon = true) { Thread.sleep(3_000); warm() }
    }

    fun isPage(browseId: String) = browseId.startsWith(PREFIX)
    fun isGroup(browseId: String) = browseId.startsWith(GROUP)
    fun isRelease(browseId: String) = browseId.startsWith(RELEASE)
    /** The key of the artist whose page [browseId] is, for one with no YouTube Music page of its own. */
    fun artistKeyOf(browseId: String): String? = browseId.takeIf { it.startsWith(ARTIST) }?.removePrefix(ARTIST)

    // ── The two files ──────────────────────────────────────────────────────

    /** pCloud's current files, fetched when their size or date changed. Never throws; what is here stays otherwise. */
    suspend fun refresh() {
        withTimeoutOrNull(20_000) { runCatching { withContext(Dispatchers.IO) { fetch() } } }
    }

    private suspend fun fetch() = lock.withLock {
        val dir = dir ?: return@withLock
        val now = System.currentTimeMillis()
        if (now - listedAt < LIST_EVERY_MS) return@withLock
        val base = SeriesCatalog.libraryUrl()?.let { it + SeriesCatalog.encodePath(ROOT.trimEnd('/')) + "/" } ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val listing = WebDavClient.listFiles(base, user, pass).getOrNull()?.associate { it.displayName to "${it.size}|${it.modified}" } ?: return@withLock
        // The releases first: a card is never shown before what it opens.
        for (name in listOf(RELEASES, PAGES)) {
            val stamp = listing[name] ?: continue
            val file = File(dir, name)
            if (file.exists() && prefs?.getString(name, null) == stamp) continue
            val tmp = File(dir, "$name.part")
            try {
                val size = WebDavClient.download(base + name, user, pass, tmp).getOrNull() ?: return@withLock
                // Cut short, or being written on the Mac at this moment: the copy here stays.
                if (size <= 0 || (name == PAGES && runCatching { parse(JSONObject(tmp.readText())) }.getOrNull()?.artists.isNullOrEmpty()) ||
                    (name == RELEASES && !StreamJson.readRootEntries(tmp) { _, _ -> })
                ) return@withLock
                if (!tmp.renameTo(file)) return@withLock
                prefs?.edit()?.putString(name, stamp)?.apply()
                TrackLog.d(TAG, "artist pages: $name updated ($size bytes)")
                if (name == PAGES) LibraryCovers.mappingChanged()
            } finally {
                tmp.delete()
            }
        }
        listedAt = now
        warm()
    }

    /** pages.json as this phone has it. Off the main thread. */
    fun pages(): Pages? {
        val file = File(dir ?: return null, PAGES).takeIf { it.exists() } ?: return null
        val stamp = "${file.length()}|${file.lastModified()}"
        held?.takeIf { it.first == stamp }?.let { return it.second }
        // Small (about 100 KB): read whole, unlike the releases.
        return runCatching { parse(JSONObject(file.readText())) }
            .onFailure { TrackLog.w(TAG, "artist pages: pages.json unreadable (${it.message})") }
            .getOrNull()?.also { held = stamp to it }
    }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }
    private fun JSONObject.text(name: String): String? = optString(name).takeIf { it.isNotBlank() && it != "null" }

    private fun card(o: JSONObject): Card? {
        return Card(o.text("id") ?: return null, o.text("t") ?: return null, o.text("d").orEmpty(), o.text("s") ?: "own", o.text("a"), o.text("c"), o.optJSONArray("was").strings())
    }

    private fun parse(o: JSONObject): Pages {
        val artists = LinkedHashMap<String, Artist>()
        val all = o.optJSONObject("artists")
        if (all != null) for (key in all.keys()) {
            val a = all.optJSONObject(key) ?: continue
            val name = a.text("name") ?: continue
            artists[key] = Artist(
                key, name, a.text("channel"),
                a.optJSONArray("sections").objects().map { s ->
                    Section(
                        kind = s.optString("kind"),
                        title = s.text("title"),
                        items = s.optJSONArray("items").objects().mapNotNull(::card),
                        groups = s.optJSONArray("groups").objects().mapNotNull { g ->
                            Group(
                                g.text("id") ?: return@mapNotNull null, g.text("t") ?: return@mapNotNull null,
                                g.text("d").orEmpty(), g.text("first").orEmpty(), g.text("c"),
                                g.optJSONArray("albums").objects().mapNotNull(::card),
                                g.optJSONArray("singles").objects().mapNotNull(::card),
                            )
                        },
                        artists = s.optJSONArray("artists").strings(),
                    )
                },
            )
        }
        return Pages(o.optJSONArray("known").strings().toSet(), o.optJSONArray("youtube").strings().toSet(), artists, o.optString("date"))
    }

    /** Whether [videoId] is played from YouTube Music though a lossless file of it exists: the page chose so. */
    fun prefersYouTube(videoId: String): Boolean = pages()?.youtube?.contains(videoId) == true

    /** The laid-out artist whose YouTube Music page is [browseId], called [name]. */
    fun artistOf(browseId: String, name: String): Artist? {
        val artists = pages()?.artists?.values ?: return null
        artists.firstOrNull { it.channel == browseId }?.let { return it }
        // By name only when the page's channel isn't another artist's.
        val key = OwnFileMatcher.key(name)
        return if (key.isEmpty()) null else artists.firstOrNull { it.channel == null && OwnFileMatcher.key(it.name) == key }
    }

    private val TRAILING_PARENS = Regex("""\s*\([^)]*\)\s*$""")

    internal fun artistByNameIn(artists: Collection<Artist>, name: String): Artist? {
        val keys = setOf(
            OwnFileMatcher.key(name),
            OwnFileMatcher.key(name.replace(TRAILING_PARENS, "").trim()),
        ).filter { it.isNotEmpty() }.toSet()
        if (keys.isEmpty()) return null
        return artists.firstOrNull { OwnFileMatcher.key(it.name) in keys }
            ?: artists.firstOrNull { OwnFileMatcher.key(it.name.replace(TRAILING_PARENS, "").trim()) in keys }
    }

    /** BitChord Audio: find a laid-out artist by name (including bilingual "Name (日本語)"), regardless of channel. */
    fun artistByName(name: String): Artist? =
        pages()?.artists?.values?.let { artistByNameIn(it, name) }

    fun artist(key: String): Artist? = pages()?.artists?.get(key)

    // ── The shelves ────────────────────────────────────────────────────────

    /**
     * Where the release is, not what it plays from: "own" says every song of it is a file of yours,
     * and one YouTube Music has too ([Card.id] is its album there) is in both.
     */
    private fun mark(c: Card) = when {
        c.source == "own" && !c.id.startsWith("MPREb") -> OwnLibrary.CLOUD + " "
        c.source == "own" || c.source == "both" -> OwnLibrary.BOTH + " "
        else -> ""
    }

    internal fun shelfItem(c: Card, cover: (String?) -> String?, fallback: String? = null) = ShelfItem(
        title = c.title,
        subtitle = (mark(c) + listOfNotNull(c.singer, c.year.takeIf { it.isNotEmpty() }).joinToString(" · ")).trim(),
        thumbnailUrl = com.music.bitchord.data.covers.ReleaseCovers.urlOf((listOf(c.id) + c.was).flatMap { listOf(it, RELEASE + it) }) ?: cover(c.cover ?: fallback),
        videoId = null,
        // Only on YouTube Music: its own page there. Else the release with each song's best copy.
        browseId = if (c.source == "yt" && c.id.startsWith("MPREb")) c.id else RELEASE + c.id,
    )

    private val RELEASE_SHELF = Regex("(?i)album|álbum|アルバム|single|sencillo|シングル|\\beps?\\b")
    private val SINGLES = Regex("(?i)single|sencillo|シングル|\\beps?\\b")
    private val YEAR = Regex("""(?<!\d)(19[5-9]\d|20[0-4]\d)(?!\d)""")

    /**
     * [artist]'s shelves in the page's order, then YouTube Music's own that aren't releases
     * (videos, related artists…). A release YouTube Music has that the layout doesn't know yet —
     * a new one — takes its place by year among the albums, singles or lives.
     */
    internal fun shelves(
        artist: Artist,
        pages: Pages,
        youtube: List<HomeShelf>,
        labels: Labels,
        cover: (String?) -> String?,
        key: (String) -> String,
        isLive: (String) -> Boolean,
        yours: List<New> = emptyList(),
        portrait: (String) -> String? = { null },
    ): List<HomeShelf> {
        val releaseShelves = youtube.filter { it.layout == ShelfLayout.CARDS && RELEASE_SHELF.containsMatchIn(it.title) }
        val have = artist.sections.flatMap { s -> s.items + s.groups.flatMap { it.albums + it.singles } }
            .mapTo(HashSet()) { key(it.title) + "|" + it.year }
        val fresh = HashMap<String, MutableList<Pair<String, ShelfItem>>>() // section kind → (year, card)
        val seen = HashSet<String>()
        for (n in yours) {
            have += key(n.item.title) + "|" + n.year
            fresh.getOrPut(if (n.kind == "lives" && artist.sections.none { it.kind == "lives" }) "albums" else n.kind) { ArrayList() } += n.year to n.item
        }
        for (shelf in releaseShelves) for (item in shelf.items) {
            val id = item.browseId?.takeIf { it.startsWith("MPRE") } ?: continue
            val year = YEAR.findAll(item.subtitle).lastOrNull()?.value.orEmpty()
            if (id in pages.known || !seen.add(id) || !have.add(key(item.title) + "|" + year)) continue
            val kind = when {
                isLive(item.title) && artist.sections.any { it.kind == "lives" } -> "lives"
                SINGLES.containsMatchIn(shelf.title) && !Regex("(?i)album|álbum|アルバム").containsMatchIn(shelf.title) -> "singles"
                else -> "albums"
            }
            fresh.getOrPut(kind) { ArrayList() } += year to item
        }
        fun cards(kind: String, items: List<Card>, fallback: String? = null): List<ShelfItem> {
            val out = items.mapTo(ArrayList()) { it.year to shelfItem(it, cover, fallback) }
            for (new in fresh.remove(kind).orEmpty().sortedByDescending { it.first }) {
                val at = out.indexOfFirst { it.first <= new.first }
                if (at >= 0) out.add(at, new) else out.add(new)
            }
            return out.map { it.second }
        }
        val out = ArrayList<HomeShelf>()
        for (s in artist.sections) when (s.kind) {
            "soundtracks" -> out += HomeShelf(s.title ?: labels.soundtracks, s.groups.map { g ->
                val years = listOf(g.first.take(4), g.date.take(4)).filter { it.isNotEmpty() }.distinct().joinToString("–")
                ShelfItem(
                    title = g.title,
                    subtitle = listOf(labels.releases(g.albums.size + g.singles.size), years).filter { it.isNotEmpty() }.joinToString(" · "),
                    thumbnailUrl = cover(g.cover),
                    videoId = null,
                    browseId = GROUP + artist.key + "/" + g.id,
                )
            })
            "projects" -> out += HomeShelf(s.title ?: labels.projects, s.artists.mapNotNull { k ->
                val a = pages.artists[k] ?: return@mapNotNull null
                val own = a.sections.flatMap { it.items }
                ShelfItem(
                    title = a.name,
                    subtitle = labels.releases(own.size),
                    // What its page has behind it; a cover of theirs until that is known.
                    thumbnailUrl = portrait(k) ?: cover(own.firstNotNullOfOrNull { it.cover }),
                    videoId = null,
                    browseId = pageIdOf(a),
                )
            })
            else -> out += HomeShelf(s.title ?: titleOf(s.kind, labels), cards(s.kind, s.items))
        }
        // New releases of a kind the layout has no shelf for.
        for (kind in listOf("singles", "albums")) if (kind in fresh) out.add(0, HomeShelf(titleOf(kind, labels), cards(kind, emptyList())))
        return out.filter { it.items.isNotEmpty() } + youtube.filter { it !in releaseShelves }
    }

    private fun titleOf(kind: String, labels: Labels) = when (kind) {
        "albums" -> labels.albums
        "singles" -> labels.singles
        "lives" -> labels.lives
        "events" -> labels.events
        "compilations" -> labels.compilations
        else -> kind.replaceFirstChar { it.uppercase() }
    }

    /** The shelves of the YouTube Music artist page [browseId], or null for an artist not laid out. */
    fun shelvesFor(browseId: String, name: String, youtube: List<HomeShelf>, labels: Labels, picture: String? = null): List<HomeShelf>? {
        val pages = pages() ?: return null
        val artist = artistOf(browseId, name) ?: return null
        return shelvesOf(artist, pages, youtube, labels, picture)
    }

    /** [picture], the artist's own, stands on a release no cover is known for (a bootleg, an unreleased recording). */
    fun shelvesOf(artist: Artist, pages: Pages, youtube: List<HomeShelf>, labels: Labels, picture: String? = null): List<HomeShelf> =
        shelves(
            withoutGone(artist), pages, youtube, labels, { SeriesCatalog.anyUrl(it) ?: picture }, OwnFileMatcher::key, OwnFileMatcher::isLiveRelease,
            yours = runCatching { newOf(artist, pages) }.onFailure { TrackLog.w(TAG, "artist pages: new folders of ${artist.name} not read (${it.message})") }.getOrDefault(emptyList()),
            portrait = ArtistPortraits::of,
        )

    /**
     * [artist] without the releases whose every file is gone, with none in their place; one whose
     * preview was replaced by the song no longer says it is one.
     */
    private fun withoutGone(artist: Artist): Artist {
        val moved = ArtistFolders.moved()
        if (moved.isEmpty()) return artist
        val only = laid().only.filterValues { moved.keys.containsAll(it) }
        if (only.isEmpty()) return artist
        val gone = only.filterValues { l -> l.all { moved[it].isNullOrEmpty() } }.keys
        fun List<Card>.left() = filterNot { it.id in gone }.map { c ->
            if (c.id !in only) c else Card(c.id, ArtistFolders.whole(c.title), c.date, c.source, c.singer, c.cover, c.was)
        }
        return Artist(artist.key, artist.name, artist.channel, artist.sections.map { s ->
            Section(s.kind, s.title, s.items.left(), s.groups.map { Group(it.id, it.title, it.date, it.first, it.cover, it.albums.left(), it.singles.left()) }, s.artists)
        })
    }

    /** The page an artist's card opens. */
    internal fun pageIdOf(a: Artist): String = a.channel ?: (ARTIST + a.key)

    /** The projects on the page of [artist]. */
    fun projectsOf(artist: Artist): List<Artist> {
        val all = pages()?.artists ?: return emptyList()
        return artist.sections.filter { it.kind == "projects" }.flatMap { it.artists }.mapNotNull(all::get)
    }

    // ── Folders of yours the layout doesn't know ───────────────────────────

    private const val DAY_MS = 24L * 60 * 60 * 1000
    /** The Mac lists the library some time before it writes the layout. */
    private const val MARGIN_DAYS = 3

    /**
     * What the layout's releases play from: their files' [folders], [only], the releases with nothing
     * but files, and [online], the release of each file of OnlineOnly (the library doesn't list those).
     * [dirs]: the release of each folder of Biblioteca; [copies]: each file's others of the same track.
     */
    private class Laid(
        val files: Set<String>, val folders: Set<String>, val only: Map<String, List<String>>,
        val online: Map<String, String>, val dirs: Map<String, String>, val copies: Map<String, List<String>>,
    )

    @Volatile private var laid: Pair<String, Laid>? = null

    private fun laid(): Laid {
        val file = File(dir ?: return NOTHING, RELEASES).takeIf { it.exists() } ?: return NOTHING
        val stamp = "${file.length()}|${file.lastModified()}"
        laid?.takeIf { it.first == stamp }?.let { return it.second }
        val files = HashSet<String>()
        val only = HashMap<String, List<String>>()
        val online = HashMap<String, String>()
        val dirs = HashMap<String, String>()
        val copies = HashMap<String, List<String>>()
        StreamJson.readRootEntries(file) { id, o ->
            val tracks = o.optJSONArray("tr").objects()
            val paths = tracks.mapNotNull { it.text("p")?.let(::nfc) }
            files += paths
            o.text("dir")?.let { dirs.putIfAbsent(nfc(it).trim('/'), id) }
            val before = tracks.mapNotNull { it.text("po")?.let(::nfc) }
            files += before
            (paths + before).forEach { if (it.startsWith(ArtistFolders.ONLINE + "/")) online.putIfAbsent(it, id) }
            tracks.forEach { t -> together(listOfNotNull(t.text("p"), t.text("po")) + (t.optJSONArray("same").strings().ifEmpty { listOfNotNull(t.text("same")?.takeUnless { it.startsWith("[") }) }), copies) }
            // OnlineOnly's alone: the only files known to be gone.
            if (paths.isNotEmpty() && paths.size == tracks.size && tracks.none { it.text("v") != null } && paths.all { it.startsWith(ArtistFolders.ONLINE + "/") }) only[id] = paths
        }
        val folders = files.filter { '/' in it }.mapTo(HashSet()) { ArtistFolders.release(it.substringBeforeLast('/')) }
        return Laid(files, folders + dirs.keys, only, online, dirs, copies).also { laid = stamp to it }
    }

    private val NOTHING = Laid(emptySet(), emptySet(), emptyMap(), emptyMap(), emptyMap(), emptyMap())

    /** The [paths] of one track into [copies], each with the others. */
    internal fun together(paths: List<String>, copies: MutableMap<String, List<String>>) {
        val all = paths.map(::nfc).distinct()
        if (all.size > 1) all.forEach { p -> copies[p] = (copies[p].orEmpty() + (all - p)).distinct() }
    }
    private fun nfc(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC)

    /** The page of the release that plays the file [songId] of OnlineOnly; null for any other song. */
    fun pageOfOnlineFile(songId: String): String? {
        val path = pathIn(songId)?.takeIf { it.startsWith(ArtistFolders.ONLINE + "/") } ?: return null
        return laid().online[path]?.let { RELEASE + it }
    }

    /** The file [songId] as the layout writes it: from OnlineOnly, or in Biblioteca. */
    private fun pathIn(songId: String): String? {
        val path = nfc(android.net.Uri.decode(WebDavConfig.fileUrlOf(songId) ?: return null).substringAfter("://").substringAfter('/'))
        val online = path.indexOf(ArtistFolders.ONLINE + "/")
        return if (online == 0) path else LibraryRoot.relative("/$path") ?: path.takeIf { online > 0 }?.substring(online)
    }

    private val OWN_ID = Regex("r[0-9a-f]{12}")

    /**
     * The page [browseId] is the release of, when it is one of the layout said another way: its bare
     * id, or the folder of Biblioteca ("dir:…") it is. Null for any other.
     */
    fun pageOf(browseId: String): String? = when {
        OWN_ID.matches(browseId) -> RELEASE + browseId
        Releases.isFolderAlbum(browseId) -> laid().dirs[nfc(Releases.folderParts(browseId).first)]?.let { RELEASE + it }
        else -> null
    }

    /**
     * The other files of the track the file [songId] is, by the layout. Asked for each row of a list:
     * only what was read already ([warm]).
     */
    fun copiesOf(songId: String): List<String> {
        val copies = laid?.second?.copies?.takeIf { it.isNotEmpty() } ?: return emptyList()
        if (!WebDavConfig.isWebDavId(songId)) return emptyList()
        return copies[pathIn(songId) ?: return emptyList()].orEmpty().mapNotNull { SeriesCatalog.anyUrl(it)?.let(WebDavConfig::idFor) }
    }

    /** Reads the releases' index, for [copiesOf]. Off the main thread. */
    fun warm() { runCatching { laid() } }

    /** Every file the layout plays from. */
    fun laidOutFiles(): Set<String> = laid().files

    /** [name], and who shares their folder: the artist they are a project of, and its other projects. */
    fun sharingFolder(name: String): Set<String> {
        val artists = pages()?.artists.orEmpty()
        val me = artists.values.firstOrNull { OwnFileMatcher.key(it.name) == OwnFileMatcher.key(name) } ?: return setOf(name)
        return setOf(name) + artists.values.filter { a -> a.sections.any { s -> s.kind == "projects" && me.key in s.artists } }.map { it.name }
    }

    private val YEAR_FIRST = Regex("""^((?:19|20)\d{2})(?:[-.]\d{2}){0,2}\s+-\s+(.+)$""")

    internal class NewFolder(val folder: String, val title: String, val year: String)

    /**
     * Which of the [recent] folders are new releases of [artist]: put in pCloud since the layout was
     * made, in no release of it ([laidOut]) nor under a name it has, and theirs — the nearest folder
     * above named after somebody laid out is [artist]'s.
     */
    internal fun newFolders(artist: Artist, pages: Pages, recent: List<ArtistFolders.Recent>, laidOut: Set<String>, key: (String) -> String): List<NewFolder> {
        val made = runCatching { java.time.LocalDate.parse(pages.date).toEpochDay() * DAY_MS }.getOrNull() ?: return emptyList()
        val since = recent.filter { it.created >= made - MARGIN_DAYS * DAY_MS && it.folder !in laidOut }
        if (since.isEmpty()) return emptyList()
        val people = pages.artists.values.mapTo(HashSet()) { key(it.name) }
        val titles = pages.artists.values.flatMap { a -> a.sections.flatMap { s -> s.items + s.groups.flatMap { it.albums + it.singles } } }.mapTo(HashSet()) { key(it.title) }
        return since.mapNotNull { r ->
            if (ownerOf(r.folder, pages, key)?.key != artist.key) return@mapNotNull null
            val (title, year) = titleOf(r.folder)
            // Just a shelf's folder ("Lives") with a loose file in it is no release.
            if (LibraryNames.isSorting(title) || key(title) in people || key(title) in titles || key(ArtistFolders.whole(title)) in titles) null
            else NewFolder(r.folder, title, year)
        }
    }

    private val YEAR_ONLY = Regex("""^(19|20)\d{2}$""")

    /** What is on its own in [files]: a release's folder, or each file loose in a year's or an artist's. */
    internal fun units(files: List<ArtistFolders.Recent>, loose: (String) -> Boolean): List<ArtistFolders.Recent> =
        files.groupBy { it.folder.substringBeforeLast('/') }.flatMap { (folder, inside) ->
            val leaf = folder.substringAfterLast('/')
            if (YEAR_ONLY.matches(leaf) || loose(leaf)) inside
            else listOf(ArtistFolders.Recent(ArtistFolders.release(folder), inside.minOf { it.created }))
        }.distinctBy { it.folder }

    private fun newOf(artist: Artist, pages: Pages): List<New> {
        val names = pages.artists.values.mapTo(HashSet()) { OwnFileMatcher.key(it.name) }
        val moved = ArtistFolders.moved().values
        val online = units(ArtistFolders.online().filter { it.folder !in moved }) { OwnFileMatcher.key(it) in names || LibraryNames.isSorting(it) }
        val recent = ArtistFolders.recent() + online
        if (recent.isEmpty()) return emptyList()
        val laid = laid()
        return newFolders(artist, pages, recent, laid.folders + laid.files + moved.mapNotNull(::discOf), OwnFileMatcher::key).mapNotNull { n ->
            val songs = newSongs(n.folder)
            if (songs.isEmpty()) return@mapNotNull null
            val kind = when {
                n.folder.split('/').any { it.equals("Lives", true) } || OwnFileMatcher.isLiveRelease(n.title) -> "lives"
                songs.size <= 3 || LibraryNames.inSingles(n.folder + "/x") -> "singles"
                else -> "albums"
            }
            New(kind, n.year, shelfItem(Card(NEW + n.folder, n.title, n.year, "own", cover = songs.firstNotNullOfOrNull { it.thumbnailUrl }), { it }))
        }.also { if (it.isNotEmpty()) TrackLog.d(TAG, "artist pages: '${artist.name}' — new in pCloud, not laid out yet: ${it.joinToString { n -> n.item.title }}") }
    }

    /** The release's folder the file [path] is in, or null for one loose in a year's. */
    internal fun discOf(path: String): String? =
        ArtistFolders.release(path.substringBeforeLast('/', "")).takeIf { it.isNotEmpty() && !YEAR_ONLY.matches(it.substringAfterLast('/')) }

    /** The disc that came out of a preview: where the only file of [o] is now, when it is with others. */
    private fun cameOut(o: JSONObject): String? {
        val path = o.optJSONArray("tr").objects().singleOrNull()?.text("p") ?: return null
        return ArtistFolders.moved()[nfc(path)]?.takeIf { it.isNotEmpty() }?.let(::discOf)
    }

    /** Before the path of a release that is only a folder, or a file, of pCloud: its id. */
    private const val NEW = "new:"

    /** The songs of the folder or file [path] the layout doesn't have. */
    private fun newSongs(path: String): List<Song> {
        if (!path.startsWith(ArtistFolders.ONLINE + "/")) return WebDavRepository.inFolder(path)
        val who = pages()?.let { ownerOf(path, it, OwnFileMatcher::key) }?.name
        return ArtistFolders.online().map { it.folder }.filter { it == path || it.startsWith("$path/") }.sorted().mapNotNull { p ->
            val s = WebDavRepository.fileSong(SeriesCatalog.anyUrl(p) ?: return@mapNotNull null, titleOf(path).first.takeIf { p != path })
            if (WebDavRepository.named(s.artist) || who == null) s else s.copy(artist = who)
        }
    }

    /** What the last folder, or the file, of [path] is called, and its year. */
    private fun titleOf(path: String): Pair<String, String> {
        val parts = path.split('/')
        val file = com.music.bitchord.data.webdav.WebDavConfig.isAudioFile(parts.last())
        val name = if (file) parts.last().substringBeforeLast('.') else parts.last()
        val dated = YEAR_FIRST.matchEntire(name)
        return (dated?.groupValues?.get(2) ?: name) to (dated?.groupValues?.get(1) ?: parts.dropLast(1).lastOrNull()?.takeIf(YEAR_ONLY::matches).orEmpty())
    }

    /** Whose [path] is: the nearest folder above named after somebody laid out. */
    private fun ownerOf(path: String, pages: Pages, key: (String) -> String): Artist? {
        val people = pages.artists.values.associateBy { key(it.name) }
        return path.split('/').dropLast(1).asReversed().firstNotNullOfOrNull { people[key(it)] }
    }

    /** A series' page: its albums and its singles, each newest first, and all their songs. */
    fun group(browseId: String, labels: Labels): View? {
        val (key, id) = browseId.removePrefix(GROUP).split('/', limit = 2).takeIf { it.size == 2 } ?: return null
        val artist = artist(key) ?: return null
        val g = artist.sections.flatMap { it.groups }.firstOrNull { it.id == id } ?: return null
        fun shelf(title: String, cards: List<Card>) =
            // A disc with no picture of its own shows the series'.
            HomeShelf(title, cards.map { shelfItem(it, SeriesCatalog::anyUrl, g.cover) })
        val cards = g.albums + g.singles
        return View(
            title = g.title,
            subtitle = artist.name,
            cover = SeriesCatalog.anyUrl(g.cover),
            songs = songsOf(cards.map { it.id }),
            sections = listOf(shelf(labels.albums, g.albums), shelf(labels.singles, g.singles)).filter { it.items.isNotEmpty() },
        )
    }

    // ── The releases ───────────────────────────────────────────────────────

    /** The release [o] into [out], when it is one of the [wanted], by its [id] or by one it had before ([was]). */
    internal fun <T : Any> take(id: String, was: List<String>, o: T, wanted: Set<String>, out: MutableMap<String, T>) {
        if (id in wanted) out[id] = o
        // An id that is some release's own now is that one's.
        was.forEach { if (it in wanted) out.putIfAbsent(it, o) }
    }

    private fun records(ids: Collection<String>): Map<String, JSONObject> {
        val file = File(dir ?: return emptyMap(), RELEASES).takeIf { it.exists() } ?: return emptyMap()
        val wanted = ids.toHashSet()
        val out = HashMap<String, JSONObject>()
        StreamJson.readRootEntries(file) { id, o -> take(id, o.optJSONArray("was").strings(), o, wanted, out) }
        return out
    }

    /** The songs of the releases [ids], in that order, each once. */
    fun songsOf(ids: List<String>): List<Song> {
        val records = records(ids)
        return ids.flatMap { id -> if (id.startsWith(NEW)) newSongs(id.removePrefix(NEW)) else records[id]?.let { songs(id, it, includeMissing = false) }.orEmpty() }.distinctBy { it.videoId }
    }

    internal fun songs(id: String, o: JSONObject, includeMissing: Boolean = false): List<Song> {
        val album = o.optString("t")
        val by = o.optString("a")
        val cover = SeriesCatalog.anyUrl(o.text("c"))
        cameOut(o)?.let { newSongs(it) }?.takeIf { it.isNotEmpty() }?.let { return it }
        val moved = ArtistFolders.moved()
        val songs = o.optJSONArray("tr").objects().mapIndexedNotNull { i, t ->
            val title = t.text("t") ?: return@mapIndexedNotNull null
            val length = t.optInt("s", 0).takeIf { it > 0 }?.let { "%d:%02d".format(java.util.Locale.ROOT, it / 60, it % 60) }
            val number = t.optInt("n", 0).takeIf { it > 0 } ?: (i + 1)
            // A file that was replaced under another name is played from the new one; one that is gone, from nothing.
            val path = t.text("p")?.let { p -> moved[nfc(p)] ?: p }?.takeIf { it.isNotEmpty() }
            val file = path?.let { fileSong(it, album) }
            val video = t.text("v")
            when {
                file != null -> file.copy(
                    title = title,
                    artist = file.artist.takeIf { it.isNotBlank() && it != "Unknown Artist" } ?: by,
                    thumbnailUrl = cover ?: file.thumbnailUrl,
                    // The file's own when it was read: it may have changed since the layout was made.
                    durationText = file.durationText.takeIf { path.startsWith(ArtistFolders.ONLINE + "/") } ?: length ?: file.durationText,
                    albumName = album,
                    albumId = RELEASE + id,
                    trackNumber = number,
                )
                video != null -> Song(
                    videoId = video, title = title, artist = by, thumbnailUrl = cover,
                    durationText = length, albumName = album, albumId = RELEASE + id, trackNumber = number,
                )
                else -> if (!includeMissing || title.isBlank()) null else com.music.bitchord.data.AlbumReference.missing(
                    place = "ap|" + id,
                    at = "${t.optInt("d", 1)}:$number:${title.hashCode().toString(16)}:$i",
                    title = title,
                    artist = by,
                    album = album,
                    cover = cover,
                    seconds = t.optInt("s", 0).takeIf { it > 0 },
                    number = number,
                )
            }
        }
        // A concert there is only the film of: its sound is the album.
        return songs.ifEmpty { videos(o, cover).mapNotNull { videoSong(it, by) } }
    }

    private fun fileSong(path: String, album: String): Song? {
        // A file of the library as the library knows it (its tags); OnlineOnly isn't indexed.
        if (!path.startsWith("OnlineOnly/")) LibraryLinks.fileIdOf(path)?.let { id ->
            (WebDavRepository.song(id) ?: LibraryLinks.songFor(id))?.let { return it }
        }
        return SeriesCatalog.anyUrl(path)?.let { WebDavRepository.fileSong(it, album) }
    }

    private fun videos(o: JSONObject, cover: String?): List<ShelfItem> = o.optJSONArray("vid").objects().mapNotNull { v ->
        val url = SeriesCatalog.anyUrl(v.text("p")) ?: return@mapNotNull null
        ShelfItem(v.text("t") ?: return@mapNotNull null, "", cover, WebDavConfig.idFor(url), null, isVideo = true)
    }

    /** The song a concert film of yours on pCloud plays as, with the film linked to it; null for any other card. */
    fun videoSong(item: ShelfItem, artist: String): Song? {
        val url = item.videoId?.takeIf { item.isVideo }?.let(WebDavConfig::fileUrlOf) ?: return null
        val song = WebDavConfig.songFor(url, item.title).copy(title = item.title, artist = artist, thumbnailUrl = item.thumbnailUrl)
        VideoMode.link(song, VideoRef(VideoRef.Site.PCLOUD, url))
        return song
    }

    /** The songs of the release page [browseId], or null when it isn't one or isn't here. */
    fun releaseSongs(browseId: String): List<Song>? =
        if (!isRelease(browseId)) null else songsOf(listOf(browseId.removePrefix(RELEASE)))

    /** The release page [browseId]: its songs — your files, else YouTube Music's — and its films. */
    fun release(browseId: String, labels: Labels): View? {
        val id = browseId.removePrefix(RELEASE)
        if (id.startsWith(NEW)) {
            val songs = newSongs(id.removePrefix(NEW)).ifEmpty { return null }
            val (title, year) = titleOf(id.removePrefix(NEW))
            return View(title, listOf(songs.first().artist, year).filter { it.isNotEmpty() }.joinToString(" · "), songs.firstNotNullOfOrNull { it.thumbnailUrl }, songs, emptyList())
        }
        val o = records(listOf(id))[id] ?: return null
        val cover = SeriesCatalog.anyUrl(o.text("c"))
        val films = videos(o, cover)
        return View(
            title = o.optString("t").let { if (o.optJSONArray("tr").objects().any { t -> t.text("p")?.let { p -> nfc(p) in ArtistFolders.moved() } == true }) ArtistFolders.whole(it) else it },
            subtitle = listOfNotNull(o.text("a"), o.text("d")?.take(4)).joinToString(" · "),
            cover = cover,
            songs = songs(id, o, includeMissing = true).distinctBy { it.videoId },
            sections = if (films.isEmpty()) emptyList() else listOf(HomeShelf(labels.videos, films, layout = ShelfLayout.VIDEO)),
        )
    }
}
