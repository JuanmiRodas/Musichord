package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.ArtistLinks
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.text.NameText
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * BitChord Audio: your own music — your pCloud library and the songs you uploaded to
 * YouTube Music — blended into the catalogue rather than kept in a corner of its own.
 * An artist's page gets your albums and songs of theirs, among YouTube Music's own,
 * each only once (an album you have that YouTube Music has too stays YouTube's card,
 * whichever script either names it in), marked with a small cloud.
 */
object OwnLibrary {

    private const val TAG = "BitChord"
    const val CLOUD = "☁"
    /** BitChord Audio: an album in your pCloud and on YouTube Music — it plays from your files. */
    const val BOTH = "☁▶"
    /** BitChord Audio: an album only partly in your pCloud (its full track list has more songs). */
    const val PARTIAL = "◐"

    private val YEAR = Regex("""(?<!\d)(19[5-9]\d|20[0-4]\d)(?!\d)""")

    /** The year in a card's subtitle ("Álbum • 2013"). */
    private fun yearIn(text: String): Int? = YEAR.findAll(text).lastOrNull()?.value?.toIntOrNull()

    /** Your album's year: its folder ("2013 - Terminus") or its files' names ("… - 2013.mp3"). */
    private fun yearOf(tracks: List<Song>): Int? = tracks.asSequence().mapNotNull { t ->
        val path = runCatching { java.net.URLDecoder.decode(t.videoId.replace("+", "%2B"), "UTF-8") }.getOrDefault(t.videoId)
        val folder = path.substringBeforeLast('/').substringAfterLast('/')
        Regex("""^(\d{4}) - """).find(folder)?.groupValues?.get(1)?.toIntOrNull()
            ?: YEAR_AT_END.find(path)?.groupValues?.get(1)?.toIntOrNull()
    }.firstOrNull()

    /**
     * Whether you have only part of album [name]: its full track list (the catalogues', kept
     * once the album has been opened) has songs that aren't among [have] (the title keys of the artist's files).
     */
    private fun partial(name: String, tracks: List<Song>, have: Lazy<Set<String>>): Boolean {
        val missing = com.music.bitchord.data.AlbumReference.knownMissing(name, tracks) ?: return false
        if (missing.isEmpty()) return false
        // A song filed on another album of yours (an alias in this album's folder) isn't missing.
        return missing.any { m -> OwnFileMatcher.allKeys(m.title).none { it in have.value } }
    }

    // ---- YouTube Music uploads ------------------------------------------------------

    private const val UPLOADS = "FEmusic_library_privately_owned_tracks"
    private val _uploads = MutableStateFlow<List<Song>>(emptyList())
    val uploads: StateFlow<List<Song>> = _uploads.asStateFlow()
    private var file: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + JobCost("OwnLibrary"))
    @Volatile private var refreshedAt = 0L
    @Volatile private var reading: kotlinx.coroutines.Job? = null
    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Pages read at most: a stop for a list that never ends, well past any real one. */
    private const val MAX_UPLOAD_PAGES = 1_000

    fun init(context: Context) {
        file = File(context.filesDir, "uploads.json")
        mineFile = File(context.filesDir, "own_shelves.bin")
        reading = scope.launch {
            val saved = file?.let { SongListStore.load(it) } ?: return@launch
            _uploads.value = saved.songs
            // BitChord Audio: read in an earlier run counts too: every start read all 80 pages again.
            refreshedAt = saved.savedAt.coerceAtMost(System.currentTimeMillis())
        }
    }

    /** Your uploads as kept on the phone are in: what is worked out before is worked out again. */
    suspend fun awaitUploads() { reading?.join() }

    /** Your uploads, read again from YouTube Music (signed in) at most every 6 hours. */
    fun refreshUploads(force: Boolean = false) {
        if (!refreshing.compareAndSet(false, true)) return
        scope.launch {
            try { readUploads(force) } finally { refreshing.set(false) }
        }
    }

    private suspend fun readUploads(force: Boolean) {
        reading?.join()
        val hasSaved = _uploads.value.isNotEmpty()
        val refreshEveryMs = if (hasSaved) 24 * 3_600_000L else 6 * 3_600_000L
        if (!force && System.currentTimeMillis() - refreshedAt < refreshEveryMs) return
        // BitChord Audio: defer the multi-page upload walk so startup (Home, Library, first play)
        // isn't slowed down by dozens of concurrent browse:more requests and GC churn.
        if (!force && hasSaved) kotlinx.coroutines.delay(45_000L)
        refreshedAt = System.currentTimeMillis()
        val all = ArrayList<Song>()
        var page = YtMusicRepository.browseSongs(UPLOADS).getOrNull() ?: return
        all += page.songs
        var guard = 0
        while (page.continuation != null && guard++ < MAX_UPLOAD_PAGES) {
            if (!force) kotlinx.coroutines.delay(300L)
            // Cut off half-way: the list there was is whole, this one isn't.
            page = YtMusicRepository.moreSongs(page.continuation!!).getOrNull() ?: run {
                TrackLog.d(TAG, "own library: your uploads stopped answering after ${all.size} songs; the ones known are kept")
                if (_uploads.value.isEmpty()) _uploads.value = all.distinctBy { it.videoId }
                return
            }
            all += page.songs
        }
        val songs = all.distinctBy { it.videoId }
        _uploads.value = songs
        file?.let { runCatching { SongListStore.save(it, songs) } }
        TrackLog.d(TAG, "own library: ${songs.size} songs uploaded to YouTube Music (${guard + 1} pages)")
    }

    // ---- the blend --------------------------------------------------------------------

    private fun isPcloud(s: Song) = WebDavConfig.isWebDavId(s.videoId)

    private val PARTS = Regex("""\s*(?:,|&|/|;|、|\bfeat\.?|\bft\.?|\bfeaturing\b|\bwith\b|\bcon\b|×)\s*""", RegexOption.IGNORE_CASE)

    // BitChord Audio: names → song ids (not the songs): kept by the library's version, the
    // songs read from the library's database when asked for. It held the whole library before.
    @Volatile private var byArtist: Triple<String, List<Song>, Map<String, List<String>>>? = null

    /** BitChord Audio: album names (as keys) that albums of more than one artist folder share ("Glad"). */
    @Volatile private var sharedNames: Set<String> = emptySet()

    /** Every song of yours under each name it credits (and its artist folder), built once per library. */
    private fun artistIndex(): Map<String, List<String>> {
        val version = WebDavRepository.version()
        val uploads = _uploads.value
        byArtist?.takeIf { it.first == version && it.second === uploads }?.let { return it.third }
        return synchronized(artistLock) {
            byArtist?.takeIf { it.first == version && it.second === uploads }?.third ?: buildArtists(version, uploads)
        }
    }

    private val artistLock = Any()
    private val shelvesLock = Any()

    /**
     * BitChord Audio: every index key for a single artist credit or folder name — e.g.
     * `"Tatsuro Yamashita (山下達郎)"` indexes under `"tatsuroyamashita山下達郎"`,
     * `"tatsuroyamashita"`, and `"山下達郎"`.
     */
    internal fun artistIndexKeys(credit: String): Set<String> {
        val raw = credit.trim()
        if (raw.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>(4)
        val bare = raw.replace(BRACKETED, " ").trim()
        val parts = ArrayList<String>(3)
        parts += raw
        if (bare.isNotEmpty() && bare != raw) parts += bare
        BRACKETED.findAll(raw).forEach { m ->
            val inner = m.groupValues[1].replace(VOICE, "").trim()
            if (inner.isNotEmpty()) parts += inner
        }
        val fullKey = OwnFileMatcher.key(raw)
        if (fullKey.isNotEmpty()) out += fullKey
        for (p in parts) {
            val k = OwnFileMatcher.key(p)
            if (k.length >= 2) out += k
        }
        return out
    }

    private fun buildArtists(version: String, uploads: List<Song>): Map<String, List<String>> {
        val map = HashMap<String, MutableList<String>>()
        val foldersOf = HashMap<String, String>() // an album's key → its artist folder ("" once there are two)
        fun add(s: Song) {
            val folder = WebDavRepository.artistFolderOf(s.videoId)
            if (folder != null) s.albumName?.takeIf { it.isNotBlank() }?.let { album ->
                val k = OwnFileMatcher.key(album)
                val before = foldersOf.putIfAbsent(k, folder)
                if (before != null && before != folder) foldersOf[k] = ""
            }
            val names = s.artist.split(PARTS) + listOfNotNull(folder)
            names.flatMapTo(HashSet(), ::artistIndexKeys)
                .forEach { map.getOrPut(it) { ArrayList(2) } += s.videoId }
        }
        WebDavRepository.forEachLight(::add)
        uploads.forEach(::add)
        sharedNames = foldersOf.filterValues { it.isEmpty() }.keys.toHashSet()
        byArtist = Triple(version, uploads, map)
        return map
    }

    /** Your songs by [artist] (any of their names), pCloud and uploads. */
    fun songsBy(artist: String): List<Song> {
        val index = artistIndex()
        val directKeys = artist.split(PARTS).flatMapTo(LinkedHashSet(), ::artistIndexKeys)
        val direct = directKeys.flatMap { index[it].orEmpty() }
        // Names it is linked to (a romaji credit for a kanji one), and the slower spelling match
        // over keys not already matched directly (so having 1-2 Latin tracks never hides bilingual ones).
        val linked = index.keys.filter { k -> k !in directKeys && (ArtistLinks.linked(artist, k) || OwnFileMatcher.sameArtist(artist, k)) }
            .flatMap { index[it].orEmpty() }
        val uploads by lazy { _uploads.value.associateBy { it.videoId } }
        return (direct + linked).distinct().mapNotNull { id -> WebDavRepository.song(id) ?: uploads[id] }
    }

    private fun seconds(s: Song): Int? = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    /** Whether [a] and [b] are the same song (any script), the same recording. */
    fun sameSong(a: Song, b: Song): Boolean {
        val ka = OwnFileMatcher.allKeys(a.title)
        val kb = OwnFileMatcher.allKeys(b.title)
        if (ka.none { it in kb }) return false
        return OwnFileMatcher.sameRecording(
            a.title, a.albumName, seconds(a),
            b.title, b.albumName, seconds(b),
            artist = a.artist.ifBlank { b.artist },
        )
    }

    /** Whether two album names are the same release, in either script. */
    fun sameAlbum(a: String, b: String): Boolean {
        if (OwnFileMatcher.sameAlbum(a, b)) return true
        // BitChord Audio: beyond the strict match, only the same name read in another script
        // (kanji / kana against its romaji) — never a live release for a studio one, nor two
        // albums that merely share a word.
        if (OwnFileMatcher.isLiveRelease(a) != OwnFileMatcher.isLiveRelease(b)) return false
        if (OwnFileMatcher.hasCjk(a) == OwnFileMatcher.hasCjk(b)) return false
        val ka = keysOf(a).filter { it.length >= 4 }
        val kb = keysOf(b)
        return ka.any { it in kb } &&
            minOf(OwnFileMatcher.key(a).length, OwnFileMatcher.key(b).length) > 0
    }

    /**
     * An album name's keys (reading it in every script is slow: a dictionary look-up per
     * word), worked out once per name — the Library tab compares thousands of albums.
     */
    private val keyCache = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    private fun keysOf(name: String): Set<String> {
        keyCache[name]?.let { return it }
        if (keyCache.size > 4_000) keyCache.clear()
        val (keys, whole) = com.music.bitchord.data.sources.JapaneseReading.reading { OwnFileMatcher.allKeys(name) }
        if (whole) keyCache[name] = keys
        return keys
    }

    private const val OWN_ALBUM = "own:album:"
    private const val ALL_ARTISTS = "*"
    internal const val VARIOUS = "Varios artistas"

    /**
     * BitChord Audio: whether [name] reads as a compilation's — a long, particular title
     * ("Pokémon TV Anime Theme Song BEST OF BEST OF BEST 1997-2023") or one with a
     * compilation word in it — so songs of several artists under it are one album. A short
     * common title ("Greatest Hits", "Love") stays each artist's own.
     */
    /**
     * An album's cover: the one you picked, else the catalogue's (Apple Music,
     * MusicBrainz, Discogs — the release itself, not whatever art one of its files carries),
     * else the first file's.
     */
    fun albumCover(name: String, tracks: List<Song>): String? {
        com.music.bitchord.data.covers.ReleaseCovers.folderRef(name, tracks)?.let { com.music.bitchord.data.covers.ReleaseCovers.urlOf(listOf(it)) }?.let { return it }
        tracks.firstOrNull()?.let { com.music.bitchord.data.covers.CoverOverrides.get(it) }?.let { return it }
        // BitChord Audio: the cover the library chose for the album (covers.json), not a file's —
        // when the folder is the album's: a loose song's ("Remixes") has another record's cover.
        val (theirs, loose) = tracks.filter(::isPcloud).partition { t ->
            releaseFolder(t.videoId)?.let { isFolderOf(name, it) } != false || com.music.bitchord.data.webdav.LibraryIndex.oneAlbumBeside(t.videoId)
        }
        val covers = com.music.bitchord.data.library.LibraryCovers
        theirs.firstNotNullOfOrNull { covers.coverFor(it.videoId) }?.let { return it }
        com.music.bitchord.data.AlbumReference.coverOf(name, tracks)?.let { return it }
        return (tracks - loose.toSet()).firstNotNullOfOrNull { it.thumbnailUrl } ?: loose.firstNotNullOfOrNull { covers.ownFirst(it) }
    }

    /** Whether the library's [folder] holds the album [name], by the album it is linked to or its own name. */
    private fun isFolderOf(name: String, folder: String): Boolean =
        folderNames(name, listOfNotNull(com.music.bitchord.data.library.Releases.cachedAlbumOfFolder(folder)?.title, folder.substringAfterLast('/')))

    internal fun folderNames(name: String, titles: List<String>): Boolean {
        val k = OwnFileMatcher.key(name)
        return k.isEmpty() || titles.any { t ->
            val of = OwnFileMatcher.key(t)
            k in of || (of.length >= 4 && of in k) || sameAlbum(name, t)
        }
    }

    fun isCompilationName(name: String): Boolean {
        val key = OwnFileMatcher.key(name)
        if (key.length >= 20) return true
        return COMPILATION.containsMatchIn(name) && key.length >= 12
    }

    private val COMPILATION = Regex(
        """(?i)\b(best|theme songs?|anthology|collection|compilation|soundtrack|o\.?s\.?t|various|tribute|anniversary|songbook)\b|ベスト|主題歌|コレクション|サウンドトラック|オムニバス|トリビュート""",
    )

    /** All your songs (pCloud and uploads) of compilation [name] — when several artists share it. */
    private val compilationCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, List<Song>>>()

    fun compilationSongs(name: String): List<Song> {
        if (!isCompilationName(name)) return emptyList()
        // Your songs of it wherever they are: pCloud, uploads, and the ones saved on the phone.
        val saved = runCatching { com.music.bitchord.download.Downloads.savedMetadataSongs() }.getOrDefault(emptyList())
        val k = OwnFileMatcher.key(name)
        val size = WebDavRepository.count() + _uploads.value.size + saved.size
        compilationCache[k]?.takeIf { it.first == size }?.let { return it.second }
        // BitChord Audio: looked for by album name in the library's database, not over the whole list.
        val songs = (WebDavRepository.onAlbums { OwnFileMatcher.sameAlbum(name, it) } +
            (_uploads.value + saved).filter { s -> OwnFileMatcher.sameAlbum(name, s.albumName) }).distinctBy { it.videoId }
        val artists = songs.map { OwnFileMatcher.key(it.artist.split(PARTS).first()) }.distinct()
        val out = if (artists.size >= 2) songs.sortedWith(compareBy({ it.trackNumber ?: Int.MAX_VALUE }, { it.title.lowercase() })) else emptyList()
        if (compilationCache.size > 2_000) compilationCache.clear()
        compilationCache[k] = size to out
        return out
    }
    private const val SEP = "\u0001"
    private val ALBUM_SHELF = Regex("(?i)album|álbum|アルバム")
    private val ARTIST_SHELF = Regex("(?i)artist|artista|アーティスト")
    private val YEAR_AT_END = Regex(""" - (\d{4})\.[A-Za-z0-9]+$""")

    /**
     * The page your album [name] opens: your pCloud album's when it is only there; else
     * one page joining your pCloud files and your uploads of it — each song once, the
     * best copy of it (see [albumSongs]).
     */
    private fun pageOf(name: String, songs: List<Song>): String? {
        val pcloudOnly = songs.all(::isPcloud)
        if (pcloudOnly) return LocalGroups.albumPageId(WebDavConfig.BROWSE_ID, songs.first().albumName ?: name, creditOf(songs))
        return OWN_ALBUM + (creditOf(songs) ?: songs.first().artist) + SEP + name
    }

    /**
     * BitChord Audio: the page of your album [album] by [artist] — pCloud and uploads — found
     * by name in any script, or null when no song of yours is on it.
     */
    fun albumPageFor(artist: String, album: String): String? {
        // A compilation (one album, many artists) is one page, whoever sings the song.
        if (compilationSongs(album).isNotEmpty()) return OWN_ALBUM + ALL_ARTISTS + SEP + album
        val songs = songsBy(artist).filter { s -> s.albumName?.let { sameAlbum(album, it) } == true }
        if (songs.isEmpty()) return null
        return pageOf(songs.first().albumName ?: album, songs)
    }

    fun isOwnAlbum(browseId: String) = browseId.startsWith(OWN_ALBUM)

    /** BitChord Audio: the album name of your album page [browseId]. */
    fun albumNameOf(browseId: String): String? =
        browseId.takeIf { isOwnAlbum(it) }?.removePrefix(OWN_ALBUM)?.split(SEP, limit = 2)?.getOrNull(1)

    /** The songs of your album page [browseId]: pCloud and uploads joined, the best copy of each. */
    fun albumSongs(browseId: String): List<Song>? {
        if (!isOwnAlbum(browseId)) return null
        val (artist, name) = browseId.removePrefix(OWN_ALBUM).split(SEP, limit = 2).let { it.getOrNull(0).orEmpty() to it.getOrNull(1).orEmpty() }
        val all = if (artist == ALL_ARTISTS) compilationSongs(name)
        else songsBy(artist).filter { s -> s.albumName?.let { sameAlbum(name, it) } == true }
        val picked = ArrayList<Song>()
        for (s in all.sortedByDescending { runCatching { OwnFileMatcher.qualityRank(it) }.getOrDefault(0) + if (isPcloud(it)) 1 else 0 }) {
            if (picked.none { sameSong(it, s) }) picked += s
        }
        // In the order the library holds them (track numbers lead file names).
        return all.filter { a -> picked.any { it.videoId == a.videoId } }
    }

    data class Merged(val songs: List<Song>, val sections: List<HomeShelf>)

    /**
     * YouTube Music albums of [artist]'s you like songs from that the page doesn't show
     * (its shelf holds a handful; live albums are often left out) — most liked first.
     */
    private fun likedAlbumsOf(artist: String, sections: List<HomeShelf>): List<ShelfItem> {
        val shownIds = sections.flatMap { it.items }.mapNotNull { it.browseId }.toSet()
        val shownNames = sections.flatMap { it.items }.map { it.title }
        return LikedMusicCache.likedSongs.value.asSequence()
            .filter { !it.isVideo && !it.albumId.isNullOrBlank() && !it.albumName.isNullOrBlank() }
            .filter { s -> s.artist.split(PARTS).firstOrNull()?.let { sameName(artist, it) } == true }
            .groupBy { it.albumId!! }
            .filterKeys { it !in shownIds }
            // Only the very same name: "LIVE vol.#19" is not "LIVE vol.#21".
            .filter { (_, t) -> shownNames.none { OwnFileMatcher.key(it) == OwnFileMatcher.key(t.first().albumName!!) } }
            .entries.sortedByDescending { it.value.size }
            .map { (id, t) -> ShelfItem(t.first().albumName!!, t.first().artist.split(PARTS).first(), albumCover(t.first().albumName!!, t), null, id) }
    }

    // ── BitChord Audio: the Library tab with your music in it ─────────────────────────

    @Volatile private var shelvesOf: Triple<String, List<Song>, Pair<List<LibraryAlbums.Own>, List<ShelfItem>>>? = null

    /** Every album and artist of yours as Library cards, kept until the library changes. */
    private fun ownShelves(): Pair<List<LibraryAlbums.Own>, List<ShelfItem>>? {
        val version = WebDavRepository.version()
        val uploads = _uploads.value
        shelvesOf?.takeIf { it.first == version && it.second === uploads }?.let { return it.third }
        return synchronized(shelvesLock) {
            shelvesOf?.takeIf { it.first == version && it.second === uploads }?.third ?: keptShelves(version, uploads) ?: buildShelves(version, uploads)
        }
    }

    // BitChord Audio: worked out from the whole library read into memory (some 50 MB) at every
    // opening of the app; now once for each library, and once a day for what else goes into it
    // (track lists learned at night, covers found).
    @Volatile private var mineFile: File? = null
    private const val MINE_KEPT_MS = 24 * 3_600_000L

    /** What the shelves are made from; null when it can't be told from one run to the next. */
    private fun shelvesKey(version: String, uploads: List<Song>): String? =
        if (version.startsWith("held:")) null
        else "$version|${uploads.size}:${uploads.sumOf { it.videoId.hashCode() }}|${com.music.bitchord.data.covers.CoverOverrides.stamp()}"

    private fun keptShelves(version: String, uploads: List<Song>): Pair<List<LibraryAlbums.Own>, List<ShelfItem>>? {
        val key = shelvesKey(version, uploads) ?: return null
        val kept = mineFile?.let { ScreensStore.loadMine(it, key, MINE_KEPT_MS) } ?: return null
        TrackLog.d(TAG, "own library: ${kept.albums.size} albums and ${kept.artists.size} artists as worked out before")
        return (kept.albums to kept.artists).also { shelvesOf = Triple(version, uploads, it) }
    }

    /** Every album of yours, by artist. */
    internal fun ownAlbums(): List<LibraryAlbums.Own> = ownShelves()?.first.orEmpty()

    /** The first name of a credit. */
    internal fun mainName(credit: String): String = credit.split(PARTS).first().trim()

    /** Every name of a credit. */
    internal fun namesIn(credit: String): List<String> = credit.split(PARTS).map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * The files of one album name as the releases they are: those of one artist or one folder
     * together ("Greatest Hits" is as many albums as artists have one). BitChord Audio: a song with
     * the album's artist as its guest, filed in another's folder, is on that album too.
     */
    internal fun releasesOf(tracks: List<Song>, by: (Song) -> String? = ::albumArtistOf, folder: (Song) -> String? = { releaseFolder(it.videoId) }): List<List<Song>> {
        class Group(val by: HashSet<String>, val names: HashSet<String>, val songs: ArrayList<Song>)
        val groups = ArrayList<Group>()
        for (s in tracks) {
            // Who the library says the album is by, before who sings the song.
            val name = by(s) ?: mainName(s.artist)
            val marks = setOfNotNull("a:" + OwnFileMatcher.key(name), folder(s)?.let { "f:$it" })
            // The same artist written otherwise too ("Shikao Suga", "スガシカオ (Suga Shikao)").
            val (same, rest) = groups.partition { g -> marks.any { it in g.by } || g.names.any { samePerson(it, name) } }
            val into = same.firstOrNull() ?: Group(HashSet(), HashSet(), ArrayList())
            same.drop(1).forEach { into.by += it.by; into.names += it.names; into.songs += it.songs }
            into.names += name
            into.by += marks
            into.songs += s
            groups.clear()
            groups += rest
            groups += into
        }
        return withGuests(groups.map { it.songs })
    }

    /** BitChord Audio: who the library says the album of your file [s] is by (song-links "aa"); null when it doesn't. */
    internal fun albumArtistOf(s: Song): String? =
        if (isPcloud(s)) com.music.bitchord.data.library.LibraryLinks.recFor(s.videoId)?.albumArtist else null

    /** Who [tracks], one album's, are by: what the library says of most that it knows, else [SearchAlbums.artistOf]. Null for a compilation. */
    internal fun artistOf(tracks: List<Song>, by: (Song) -> String? = ::albumArtistOf): String? {
        val said = tracks.mapNotNull(by).groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        return if (said == null) SearchAlbums.artistOf(tracks.map { it.artist }) else said.takeIf { it != com.music.bitchord.data.library.LibraryLinks.VARIOUS }
    }

    /** [releases], those whose every song credits the artist of a longer one put on it. */
    private fun withGuests(releases: List<List<Song>>): List<List<Song>> {
        if (releases.size < 2) return releases
        val out = releases.sortedByDescending { it.size }.map { it.toMutableList() }.toMutableList()
        for (r in out.toList().asReversed()) {
            val home = out.firstOrNull { o ->
                o !== r && o.size > r.size && SearchAlbums.artistOf(o.map { it.artist })?.let { by ->
                    r.all { s -> namesIn(s.artist).any { samePerson(it, by) } }
                } == true
            } ?: continue
            home += r
            out -= r
        }
        // In the order they came.
        return if (out.size == releases.size) releases else releases.mapNotNull { r -> out.firstOrNull { it.first() === r.first() } }
    }

    /** The releases among [tracks], files with the album name [name]: one when it is a compilation's. */
    internal fun releasesNamed(
        name: String, tracks: List<Song>, by: (Song) -> String? = ::albumArtistOf, folder: (Song) -> String? = { releaseFolder(it.videoId) },
        linked: (String) -> String? = { com.music.bitchord.data.library.Releases.cachedAlbumOfFolder(it)?.id },
    ): List<List<Song>> {
        if (tracks.size < 2) return listOf(tracks).filter { it.isNotEmpty() }
        val various = com.music.bitchord.data.library.LibraryLinks.VARIOUS
        // The name only has to tell when the library doesn't say whose each song's album is.
        if (isCompilationName(name) && tracks.any { s -> by(s).let { it == null || it == various } }) return compilationsNamed(name, tracks, folder, linked)
        return releasesOf(tracks, by, folder).flatMap { r -> if (r.any { by(it) != null }) compilationsNamed(name, r, folder, linked) else listOf(r) }
    }

    /**
     * BitChord Audio: the files of a compilation's [name] are one album wherever they are kept — but
     * two folders of that name, by nobody in common and [linked] to different releases (or, not
     * linked, of different years), are two (a collection and its version in Spanish). The loose files go with the one they share an artist
     * with, or else with the longest.
     */
    internal fun compilationsNamed(name: String, tracks: List<Song>, folder: (Song) -> String?, linked: (String) -> String?): List<List<Song>> {
        val folders = tracks.groupBy(folder)
        val homes = folders.filterKeys { it != null && folderNames(name, listOf(it.substringAfterLast('/'))) }
        if (homes.size < 2) return listOf(tracks)
        class Home(val id: String?, val year: String?, val names: HashSet<String>, val songs: ArrayList<Song>)
        val out = ArrayList<Home>()
        for ((f, songs) in homes.entries.sortedByDescending { it.value.size }) {
            // A folder of its own ("dir:…") is one linked to nothing, not another release.
            val id = linked(f!!)?.takeUnless { it.startsWith("dir:") }
            val year = FOLDER_YEAR.find(f.substringAfterLast('/'))?.value
            val names = songs.flatMapTo(HashSet()) { namesIn(it.artist) }
            val same = out.firstOrNull { h ->
                (if (id != null && h.id != null) id == h.id else year == null || h.year == null || year == h.year) || names.any { a -> h.names.any { samePerson(a, it) } } }
            if (same == null) out += Home(id, year, names, ArrayList(songs)) else { same.names += names; same.songs += songs }
        }
        if (out.size < 2) return listOf(tracks)
        for ((f, songs) in folders) if (f !in homes) for (s in songs) {
            (out.firstOrNull { h -> namesIn(s.artist).any { a -> h.names.any { samePerson(a, it) } } } ?: out.maxBy { it.songs.size }).songs += s
        }
        return out.map { it.songs }
    }

    private val FOLDER_YEAR = Regex("""^(19|20)\d{2}(?= - )""")

    /** The one of [releases] that [by] is on; without a name, the one with the most songs. None when [by] is on none. */
    internal fun releaseBy(releases: List<List<Song>>, by: String?): List<Song> =
        if (by.isNullOrBlank()) releases.maxByOrNull { it.size }.orEmpty()
        else releases.firstOrNull { r -> r.any { it.artist == by } }
            ?: releases.firstOrNull { r -> r.any { samePerson(mainName(it.artist), mainName(by)) } }
            ?: by.split(PARTS).filter { it.isNotBlank() }.let { names ->
                releases.firstOrNull { r -> r.any { s -> s.artist.split(PARTS).any { a -> names.any { samePerson(a, it) } } } }
            }
            // A longer credit of theirs ("FictionJunction YUUKA"), when no other release could be meant.
            ?: releases.filter { r -> r.any { longerCredit(mainName(it.artist), mainName(by)) } }.singleOrNull().orEmpty()

    /**
     * BitChord Audio: the page of your pCloud album [name] that [by] is on, or null when they have
     * no song on an album of that name: another artist's album of the same name is not it.
     */
    fun pcloudAlbumPage(name: String?, by: String): String? {
        if (name.isNullOrBlank()) return null
        val release = releaseBy(releasesNamed(name, com.music.bitchord.data.webdav.LibraryIndex.album(name)), by).ifEmpty { return null }
        return LocalGroups.albumPageId(WebDavConfig.BROWSE_ID, release.first().albumName ?: name, creditOf(release))
    }

    /** Who a release's page is told apart by: the artist with most songs on it. */
    private fun creditOf(songs: List<Song>): String? = songs.groupingBy { mainName(it.artist) }.eachCount().maxByOrNull { it.value }?.key

    private fun ownAlbum(name: String, tracks: List<Song>, compilation: Boolean): LibraryAlbums.Own? {
        val id = (if (compilation) OWN_ALBUM + ALL_ARTISTS + SEP + name else pageOf(name, tracks)) ?: return null
        val artists = tracks.groupingBy { mainName(it.artist) }.eachCount()
        // An album with guests under a long name ("… (The Moonlight Edition)") is still its artist's.
        val by = artistOf(tracks) ?: if (compilation || tracks.any { albumArtistOf(it) != null }) VARIOUS else artists.maxByOrNull { it.value }!!.key
        val mapped = com.music.bitchord.data.library.Releases.cachedAlbumFor(tracks)?.takeIf { sameAlbum(it.title, name) }
        val held = mapped?.takeIf { it.onYouTube }?.let { ArtistReleases.kept(it.id) }
        val listed = AlbumReference.knownTracks(name, tracks)?.map { it.title }?.takeIf { it.isNotEmpty() }
            ?: mapped?.tracks?.map { it.title }?.takeIf { it.isNotEmpty() }
        val official = held?.songs ?: listed?.let(ArtistReleases::differentSongs)
        val titles = tracks.map { t -> OwnFileMatcher.key(t.title) }
        val place = ArtistReleases.place(
            ArtistReleases.Facts(
                total = held?.tracks ?: listed?.size ?: titles.distinct().size,
                theirs = tracks.size,
                whole = official != null,
                credited = true,
                type = mapped?.type,
                songs = official,
                asSingle = ArtistReleases.namedSingle(name) || titles.distinct().singleOrNull() == OwnFileMatcher.key(name) ||
                    tracks.all { t -> com.music.bitchord.data.library.LibraryNames.let { n -> n.pathOf(t.videoId)?.let(n::inSingles) } == true },
            ),
        )
        return LibraryAlbums.Own(
            card = ShelfItem(name, "$CLOUD $by", albumCover(name, tracks), null, id),
            artist = by,
            official = official,
            single = place == ArtistReleases.Place.SINGLE,
            release = mapped?.id,
            files = LongArray(tracks.size) { LibraryAlbums.keyOf(tracks[it].videoId) },
            titles = IntArray(tracks.size) { titles[it].hashCode() },
        )
    }

    private fun buildShelves(version: String, uploads: List<Song>): Pair<List<LibraryAlbums.Own>, List<ShelfItem>>? {
        val library = WebDavRepository.library()
        val pool = (library + uploads).filter { !it.albumName.isNullOrBlank() && !isRole(it) }
        if (pool.isEmpty()) return null
        val albums = pool.groupBy { OwnFileMatcher.key(it.albumName!!.trim()).ifEmpty { it.albumName!!.trim() } }.values.flatMap { tracks ->
            val name = tracks.first().albumName!!.trim()
            val artists = tracks.map { OwnFileMatcher.key(mainName(it.artist)) }.distinct().size
            if (LibraryAlbums.isNoAlbum(name, artists)) return@flatMap emptyList()
            // A compilation's songs are one album, whoever sings each.
            val releases = releasesNamed(name, tracks)
            if (isCompilationName(name) && artists >= 2) releases.mapNotNull { ownAlbum(name, it, compilation = releases.size == 1) }
            else releases.mapNotNull { ownAlbum(it.first().albumName!!.trim(), it, compilation = false) }
        }
            // One card for each page (two with the same one closed the app when the shelf was
            // opened whole) and for each release: the one with the most songs.
            .sortedByDescending { it.songs }
            .distinctBy { it.card.browseId }
            .let { l -> val been = HashSet<String>(); l.filter { it.release == null || been.add(it.release) } }
            .sortedBy { it.card.subtitle.lowercase() + it.card.title.lowercase() }
        // The first cover under each credited name, and under each credit whole: an artist's is
        // looked up, not searched for among every song of the library.
        val coverByName = HashMap<String, String>()
        val coverByCredit = LinkedHashMap<String, String>()
        for (s in library) {
            val cover = s.thumbnailUrl?.takeIf { it.isNotBlank() } ?: continue
            if (coverByCredit.putIfAbsent(s.artist, cover) == null) {
                s.artist.split(PARTS).forEach { coverByName.putIfAbsent(OwnFileMatcher.key(it), cover) }
            }
        }
        val firstCover = HashMap<String, String?>()
        val artistNames = library.mapNotNull { s -> WebDavRepository.artistFolderOf(s.videoId)?.takeUnless(com.music.bitchord.data.library.LibraryNames::isSorting) ?: s.artist.split(PARTS).firstOrNull() }
            .map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy { OwnFileMatcher.key(it) }
            .sortedBy { it.lowercase() }
        for (a in artistNames) firstCover[a] = coverByName[OwnFileMatcher.key(a)]
            ?: coverByCredit.entries.firstOrNull { OwnFileMatcher.sameArtist(a, it.key) }?.value
        val artists = artistNames.map { a ->
            ShelfItem(a, "$CLOUD pCloud", firstCover[a], null, LocalGroups.artistPageId(WebDavConfig.BROWSE_ID, a))
        }
        // Names in Japanese are only told apart once the dictionary is in.
        if (com.music.bitchord.data.sources.JapaneseReading.ready) shelvesKey(version, uploads)?.let { key ->
            runCatching { mineFile?.let { ScreensStore.saveMine(it, ScreensStore.Mine(key, albums, artists)) } }
        }
        return (albums to artists).also { shelvesOf = Triple(version, uploads, it) }
    }

    /**
     * [shelves] (YouTube Music's library) with your artists among its own — each once, YouTube's
     * card kept when it has it too — and its albums as [LibraryAlbums] shows them.
     */
    fun mergeLibrary(shelves: List<HomeShelf>, albumsTitle: String, artistsTitle: String): List<HomeShelf> {
        val out = withAlbums(shelves, savedAlbums(shelves), albumsTitle).toMutableList()
        // Worked out once per library; only which of them YouTube's shelves already show is
        // decided each time.
        val allArtists = ownShelves()?.second ?: return out
        val shown = shelves.flatMap { it.items }.map { it.title }.distinct()
        val artists = allArtists.filter { a -> shown.none { OwnFileMatcher.sameArtist(a.title, it) } }
        if (artists.isNotEmpty()) {
            val i = out.indexOfFirst { ARTIST_SHELF.containsMatchIn(it.title) }
            if (i >= 0) out[i] = out[i].copy(items = out[i].items + artists) else out += HomeShelf(title = artistsTitle, items = artists)
        }
        TrackLog.d(TAG, "own library: ${artists.size} of your artists in the Library")
        return out
    }

    /** Whether a Library shelf called [title] is the albums'. */
    fun isAlbumShelf(title: String): Boolean = ALBUM_SHELF.containsMatchIn(title)

    /** YouTube Music's albums among its library's [shelves], as it sent them. */
    fun savedAlbums(shelves: List<HomeShelf>): HomeShelf? = shelves.firstOrNull { isAlbumShelf(it.title) }

    /** [shelves] with the albums' made again from [saved] ([savedAlbums]). */
    fun withAlbums(shelves: List<HomeShelf>, saved: HomeShelf?, title: String): List<HomeShelf> {
        val now = LibraryAlbums.shelf(saved, title)
        val i = shelves.indexOfFirst { isAlbumShelf(it.title) }
        return when {
            i < 0 -> if (now == null) shelves else shelves.toMutableList().apply {
                add(indexOfFirst { ARTIST_SHELF.containsMatchIn(it.title) }.takeIf { it >= 0 } ?: size, now)
            }
            now == null -> shelves.filterIndexed { n, _ -> n != i }
            else -> shelves.mapIndexed { n, s -> if (n == i) now else s }
        }
    }

    // ── BitChord Audio: search over your own music ────────────────────────────────────

    data class Found(val songs: List<Song>, val albums: List<SearchAlbums.Card>)

    /**
     * Your songs and albums answering [query] (pCloud, uploads, downloads), each word of
     * it found in the title, artist or album — in any script (romaji keys too).
     */
    fun search(query: String, downloaded: List<Song> = emptyList()): Found {
        val found = searchNow(query, downloaded)
        // BitChord Audio: the search text of 37,000 songs (some 17 MB) serves while you are
        // searching, and is let go of a few minutes after the last search.
        val at = System.currentTimeMillis()
        lastSearchAt = at
        hayRelease.schedule({ if (lastSearchAt == at) hayCache.clear() }, HAY_KEPT_MIN, java.util.concurrent.TimeUnit.MINUTES)
        return found
    }

    private const val HAY_KEPT_MIN = 3L
    private const val MAX_FILES_FOUND = 600
    @Volatile private var lastSearchAt = 0L
    private val hayCache = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private val hayRelease by lazy {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "search-release").apply { isDaemon = true } }
    }

    private fun hayId(s: Song): Long =
        (s.videoId.hashCode().toLong() shl 32) xor ((31L * s.title.hashCode() + s.artist.hashCode()) and 0xffffffffL)

    private fun searchNow(query: String, downloaded: List<Song>): Found {
        val words = query.split(NameText.SPACES).map { OwnFileMatcher.key(it) }.filter { it.isNotEmpty() }
        if (words.isEmpty()) return Found(emptyList(), emptyList())
        // BitChord Audio: your liked songs first, then your files, uploads and downloads.
        val liked = LikedMusicCache.likedSongs.value.filter { !it.isVideo }
        val likedIds = liked.mapTo(HashSet()) { it.videoId }
        // The searchable text of each song, worked out once (readings of kanji are slow).
        fun hay(s: Song): String = hayCache.getOrPut(hayId(s)) {
            buildString {
                append(OwnFileMatcher.key(s.title)); append(' ')
                append(OwnFileMatcher.key(s.artist)); append(' ')
                append(OwnFileMatcher.key(s.albumName.orEmpty())); append(' ')
                runCatching { OwnFileMatcher.allKeys(s.title).forEach { append(it.removePrefix("~")).append(' ') } }
            }
        }
        val q = OwnFileMatcher.key(query)
        fun answers(s: Song): Boolean = hay(s).let { h -> words.all { it in h } }
        // The library is gone through in the database, a row at a time: only the files that
        // answer are read whole, not the 37,000.
        val files = ArrayList<Song>()
        WebDavRepository.forEachLight { if (answers(it)) files += it }
        val own = files.sortedBy { !OwnFileMatcher.key(it.title).startsWith(q) }.take(MAX_FILES_FOUND)
            .mapNotNull { WebDavRepository.song(it.videoId) }
        val hits = (liked.filter(::answers) + own + _uploads.value.filter(::answers) + downloaded.filter(::answers)).distinctBy { it.videoId }
            // The title itself first ("Lacrimosa (Live)" for "lacrimosa"), liked before the rest.
            .sortedWith(compareBy<Song>({ !OwnFileMatcher.key(it.title).startsWith(q) }, { it.videoId !in likedIds }))
        val songs = hits.distinctBy { OwnFileMatcher.key(it.title) + "|" + OwnFileMatcher.key(it.artist) + "|" + ((seconds(it) ?: 0) / 3) }.take(40)
        val albums = hits.filter { !it.albumName.isNullOrBlank() && !isRole(it) }
            .filter { s -> words.all { w -> w in OwnFileMatcher.key(s.albumName!!) + " " + OwnFileMatcher.key(s.artist) } }
            .groupBy { OwnFileMatcher.key(it.albumName!!).ifEmpty { it.albumName!!.trim() } }
            .values.asSequence().flatMap(::albumCards).take(12).toList()
        return Found(songs, albums)
    }

    /** BitChord Audio: your albums called [name], [liked] being your liked songs of that name. */
    internal fun albumsNamed(name: String, liked: List<Song>): List<SearchAlbums.Card> {
        val songs = (liked + com.music.bitchord.data.webdav.LibraryIndex.album(name)).distinctBy { it.videoId }.filter { !it.albumName.isNullOrBlank() && !isRole(it) }
        if (songs.isEmpty() || LibraryAlbums.isNoAlbum(name, songs.map { OwnFileMatcher.key(mainName(it.artist)) }.distinct().size)) return emptyList()
        return albumCards(songs)
    }

    /**
     * BitChord Audio: the albums the songs [hits] are on, all of one album name. Each is one card
     * with all your files of it, so it is its artist's and not that of the one song that answered.
     */
    internal fun albumCards(hits: List<Song>): List<SearchAlbums.Card> {
        val name = hits.first().albumName!!.trim()
        val found = hits.mapTo(HashSet()) { it.videoId }
        val all = if (hits.none(::isPcloud)) hits
        else (hits + com.music.bitchord.data.webdav.LibraryIndex.album(name).filter { !isRole(it) }).distinctBy { it.videoId }
        val uploaded = _uploads.value.mapTo(HashSet()) { it.videoId }
        return releasesNamed(name, all).filter { r -> r.any { it.videoId in found } }.map { tracks ->
            val own = tracks.filter { isPcloud(it) || it.videoId in uploaded }
            val linked = own.takeIf { it.isNotEmpty() }?.let { com.music.bitchord.data.library.Releases.cachedAlbumFor(it) }
                ?.takeIf { it.onYouTube && folderNames(name, listOf(it.title)) }?.id
            val youTubeId = linked ?: tracks.mapNotNull { t -> t.albumId?.takeIf { it.startsWith("MPREb") } }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            SearchAlbums.Card(
                name = tracks.first { it.videoId in found }.albumName!!.trim(),
                artist = artistOf(tracks),
                credits = SearchAlbums.creditsOf(tracks) + listOfNotNull(artistOf(tracks)),
                ownId = if (own.isEmpty()) null else pageOf(name, own),
                youTubeId = youTubeId,
                onYouTube = youTubeId != null,
                source = if (own.any(::isPcloud)) "pCloud" else SearchAlbums.YOUTUBE_MUSIC,
                cover = albumCover(name, own.ifEmpty { tracks }),
            )
        }
    }

    /**
     * [artist]'s page with your music in it: your songs not already among [songs] after
     * them, and your albums not already among its shelves in its albums shelf
     * ([albumsTitle] when it has none).
     */
    /**
     * Whether [s] is [artist]'s: credited to them (or a name linked to theirs), or credited
     * to nobody and filed in their folder — not another singer's album that happens to
     * sit in their folder (an album they produced for someone else).
     */
    internal fun matchesArtist(credit: String, artist: String): Boolean = samePerson(credit, artist)

    private fun isBy(s: Song, artist: String): Boolean {
        val names = s.artist.split(PARTS).filter { it.isNotBlank() && WebDavRepository.named(it) }
        if (names.isEmpty()) return true
        // The first credit: "Revo & Yuki Kajiura" is Revo's, not hers.
        return samePerson(artist, names.first())
    }

    /**
     * The same artist, strictly: the same name (any order, any script, a linked name) —
     * not one name inside another ("YUKI" is not "Yuki Kajiura").
     */
    fun sameName(a: String, b: String): Boolean {
        val ka = OwnFileMatcher.key(a)
        val kb = OwnFileMatcher.key(b)
        if (ka.isEmpty() || kb.isEmpty() || !WebDavRepository.named(a) || !WebDavRepository.named(b)) return false
        if (ka == kb || ArtistLinks.linked(a, kb) || ArtistLinks.linked(b, ka)) return true
        fun latin(s: String) = s.none { it.code > 0x2FF && it.isLetter() }
        fun words(s: String) = s.lowercase().split(NameText.NOT_WORD).filter { it.isNotEmpty() }.sorted()
        if (latin(a) && latin(b)) return words(a) == words(b)
        // A kanji name against its romaji: its reading, word for word.
        fun read(s: String) = if (latin(s)) words(s).toSet() else com.music.bitchord.data.sources.JapaneseReading.romajiWords(s)
        val ra = read(a) ?: return false
        val rb = read(b) ?: return false
        return ra.isNotEmpty() && ra == rb
    }

    /**
     * The same artist however the credit writes them: [sameName] of the name or of what its brackets
     * add ("Ayumi Hamasaki (浜崎あゆみ)"), its official Latin name, a number said or written ("La 5ª
     * Estación", "La Quinta Estación") and long vowels ("MAHO-DO", "MAHO-Dou"). Never one name inside
     * another: "LiSA" is not "ELISA", nor "Hitomi" Hitomi Shimatani.
     */
    internal fun samePerson(a: String, b: String): Boolean {
        if (a == b) return true
        val pair = if (a < b) a to b else b to a
        personMemo[pair]?.let { return it }
        val (same, whole) = com.music.bitchord.data.sources.JapaneseReading.reading {
            val theirs = writings(b)
            writings(a).any { x -> theirs.any { y -> sameName(x, y) || spoken(x).let { it.isNotEmpty() && it == spoken(y) } } }
        }
        // Without the reading dictionary yet, a "no" may be only that.
        if (same || whole) {
            if (personMemo.size > 4_000) personMemo.clear()
            personMemo[pair] = same
        }
        return same
    }

    private val personMemo = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Boolean>()

    /** BitChord Audio: cached samePerson entries (for the memory census). */
    fun personMemoSize(): Int = personMemo.size

    /** BitChord Audio: drops cached samePerson and album key decisions under memory pressure. */
    fun clearPersonMemo() {
        personMemo.clear()
        keyCache.clear()
    }

    /** BitChord Audio: releases the artist index (~8.5 MB) under memory pressure; rebuilt lazily on demand. */
    fun releaseArtistIndex() {
        synchronized(artistLock) {
            byArtist = null
            sharedNames = emptySet()
        }
    }
    private val BRACKETED = Regex("""[(（\[【]([^)）\]】]+)[)）\]】]?""")
    private val VOICE = Regex("""(?i)^\s*cv\s*[.:：]?\s*""")

    private fun writings(credit: String): Set<String> {
        val names = listOf(credit, credit.replace(BRACKETED, " ")) + BRACKETED.findAll(credit).map { it.groupValues[1].replace(VOICE, "") }
        val official = names.mapNotNull { n ->
            com.music.bitchord.data.names.OfficialNames.run { get(com.music.bitchord.data.names.OfficialNames.Kind.ARTIST, n.trim(), null) }?.takeIf { it.source.official }?.latin
        }
        return (names + official).map { it.trim() }.filterTo(LinkedHashSet()) { it.isNotEmpty() }
    }

    /** A Latin name's words as said, in any order; none for another script's or for nobody's. */
    private fun spoken(name: String): List<String> {
        if (!WebDavRepository.named(name) || name.any { it.code > 0x2FF && it.isLetter() }) return emptyList()
        return NameText.searchable(name).split(' ').filter { it.isNotEmpty() }
            .map { w -> ORDINALS[w] ?: w.replace("ou", "o").replace("oo", "o").replace("uu", "u").replace(LONG_O, "o") }.sorted()
    }

    private val LONG_O = Regex("oh$")
    private val ORDINALS: Map<String, String> = buildMap {
        val es = listOf("primer", "segund", "tercer", "cuart", "quint", "sext", "septim", "octav", "noven", "decim")
        val en = listOf("first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")
        for (i in 1..10) {
            for (end in listOf("a", "o")) { put("$i$end", "#$i"); put(es[i - 1] + end, "#$i") }
            put(en[i - 1], "#$i")
            put(i.toString() + when (i) { 1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th" }, "#$i")
        }
    }

    /** One credit is the other and more, by whole words, and the shorter is long enough to be nobody else's. */
    private fun longerCredit(a: String, b: String): Boolean {
        val x = spoken(a).toSet(); val y = spoken(b).toSet()
        val (short, long) = if (x.size <= y.size) x to y else y to x
        return short.isNotEmpty() && long.containsAll(short) && (short.size > 1 || short.first().length >= 8)
    }

    /** The names an artist's page gives its shelves. */
    class Labels(val albums: String, val singles: String, val appears: String, /** "Album", on a card. */ val album: String)

    /** BitChord Audio: tagged with "<series> Openings" for an album, which is none. */
    private fun isRole(s: Song): Boolean = com.music.bitchord.data.library.LibraryNames.let { it.looksRole(s.albumName) && it.isRoleAlbum(s.albumName, it.pathOf(s.videoId)) }

    /** The folder of a release of yours, over its discs' own. */
    private fun releaseFolder(id: String): String? = com.music.bitchord.data.library.Releases.folderOf(id)
        ?.let { f -> if (WebDavRepository.discFolder(f.substringAfterLast('/'))) f.substringBeforeLast('/', "") else f }

    private fun creditedTo(artist: String, by: String?): Boolean? = by?.takeIf { it.isNotBlank() }?.let { c -> samePerson(artist, c) || samePerson(artist, c.split(PARTS).first()) }

    /** How many of [held]'s tracks name [artist], alone or with others. */
    private fun tracksOf(artist: String, held: ArtistReleases.Listing): Int =
        held.credits.entries.filter { (by, _) -> creditedTo(artist, by) == true || by.split(PARTS).any { sameName(artist, it) } }.sumOf { it.value }

    /**
     * BitChord Audio: what is known of your album [name] for [artist], [tracks] being their songs on
     * it: its whole track list as the Mac ([mapped]) or the catalogues have it, else every file of
     * it in the library, whoever sings it.
     */
    private fun factsOf(
        artist: String,
        name: String,
        tracks: List<Song>,
        mapped: com.music.bitchord.data.library.Releases.Album?,
        notTheirs: Boolean,
    ): ArtistReleases.Facts {
        fun different(l: List<Song>) = l.distinctBy { OwnFileMatcher.key(it.title) }.size
        val folders = tracks.mapNotNullTo(HashSet()) { releaseFolder(it.videoId) }
        val files = tracks.mapNotNull { it.albumName }.distinct().flatMap(WebDavRepository::albumNamed).filter { releaseFolder(it.videoId) in folders }
        val listed = AlbumReference.knownTracks(name, tracks).orEmpty()
        val credited = listed.filter { it.artists.isNotEmpty() }
        val held = mapped?.takeIf { it.onYouTube }?.let { ArtistReleases.kept(it.id) }
        val total = maxOf(mapped?.tracks?.size ?: 0, listed.size, different(files), held?.tracks ?: 0).takeIf { it > 0 }
        val inListed = credited.count { t -> t.artists.any { a -> creditedTo(artist, a) == true } }
        val inHeld = held?.let { tracksOf(artist, it) } ?: 0
        val theirs = maxOf(
            different(tracks),
            inListed,
            inHeld,
        )
        // A list that never names them writes their name another way: nothing was counted.
        val counted = inHeld > 0 && held?.tracks == total || inListed > 0 && credited.size == total
        val whole = total != null && (held != null || listed.isNotEmpty() || mapped?.onYouTube == true)
        val titles = mapped?.tracks?.map { it.title }?.takeIf { it.isNotEmpty() } ?: listed.map { it.title }
        return ArtistReleases.Facts(
            total = total,
            theirs = theirs,
            whole = whole,
            counted = counted,
            credited = if (notTheirs) false else creditedTo(artist, mapped?.artist),
            type = mapped?.type,
            songs = titles.takeIf { it.isNotEmpty() }?.let(ArtistReleases::differentSongs),
            asSingle = ArtistReleases.namedSingle(name) || tracks.all { t -> com.music.bitchord.data.library.LibraryNames.let { n -> n.pathOf(t.videoId)?.let(n::inSingles) } == true },
        )
    }

    suspend fun mergeArtist(artist: String, songs: List<Song>, shelves: List<HomeShelf>, labels: Labels): Merged {
        // BitChord Audio: a release YouTube Music lists both as an album and as a single, once.
        val twins = ArtistReleases.twins(shelves)
        ArtistReleases.fetch(twins.flatMap { (a, s) -> listOf(s.browseId!!, a.browseId!!) })
        val sections = ArtistReleases.once(shelves, labels.album) { id -> ArtistReleases.kept(id)?.let { it.tracks to it.songs } }
        if (twins.isNotEmpty()) TrackLog.d(TAG, "own library: '$artist' — ${twins.size} releases among both albums and singles, ${shelves.sumOf { it.items.size } - sections.sumOf { it.items.size }} of them the same one: ${twins.joinToString { it.first.title }}")
        val mine = runCatching { songsBy(artist) }.getOrDefault(emptyList()).filter { isBy(it, artist) }
        val likedAlbums = likedAlbumsOf(artist, sections)
        // BitChord Audio: the artist as the Mac mapped it (releases/artists): its albums newest
        // first, by date. Not mapped: the page as before.
        val mapped = runCatching { com.music.bitchord.data.library.Releases.artistFor(artist) }.getOrNull()
        val mappedAlbums = mapped?.let { runCatching { com.music.bitchord.data.library.Releases.albumsById(it.albums) }.getOrNull() }.orEmpty()
        val dates = HashMap<String, String>() // a card's browse id → its album's date (or year)
        val rank = HashMap<String, Int>()     // a card's browse id → its place in the Mac's list
        mapped?.albums?.forEachIndexed { i, id -> rank.putIfAbsent(id, i); mappedAlbums[id]?.sortKey?.takeIf { it.isNotEmpty() }?.let { dates[id] = it } }
        if (mapped != null) TrackLog.d(TAG, "own library: '$artist' — mapped by the Mac as '${mapped.name}': ${mapped.albums.size} albums, ${mappedAlbums.size} here, ${dates.size} dated")
        if (mine.isEmpty() && likedAlbums.isEmpty()) return Merged(songs, sortedReleases(sections, dates, rank))
        // Only songs sharing a name are weighed against each other (any script).
        val pageKeys = HashMap<String, MutableList<Song>>()
        songs.forEach { s -> OwnFileMatcher.allKeys(s.title).forEach { pageKeys.getOrPut(it) { ArrayList() } += s } }
        val extraSongs = mine.filter { m ->
            OwnFileMatcher.allKeys(m.title).flatMap { pageKeys[it].orEmpty() }.distinct().none { sameSong(it, m) }
        }
            .distinctBy { OwnFileMatcher.key(it.title) + "|" + (it.albumName ?: "") + "|" + ((seconds(it) ?: 0) / 3) }
            // The page's song list stays a list: your albums carry the rest.
            .take(30)
        // BitChord Audio: each album once. Yours (pCloud) grouped by name; one YouTube Music also
        // has keeps YouTube's card, marked as in both (it plays from your files); the rest are
        // pCloud's own cards. Albums newest first by their year.
        val own0 = mine.filter { !it.albumName.isNullOrBlank() && WebDavRepository.named(it.albumName!!) && !WebDavRepository.discFolder(it.albumName!!) && !isRole(it) }
            .groupBy { it.albumName!!.trim() }
            .filterKeys { name -> likedAlbums.none { sameAlbum(it.title, name) } }
        // BitChord Audio: with the artist mapped, each of your folders goes to the album the Mac
        // linked it to (YouTube Music's or one only yours), and folders of one album are one card.
        val mappedOf = HashMap<String, com.music.bitchord.data.library.Releases.Album>() // your album's name → its album
        if (mappedAlbums.isNotEmpty()) for ((name, tracks) in own0) {
            val folder = tracks.mapNotNull { com.music.bitchord.data.library.Releases.folderOf(it.videoId) }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: continue
            com.music.bitchord.data.library.Releases.albumOfFolder(folder, mappedAlbums.values)?.let { mappedOf[name] = it }
        }
        val own = LinkedHashMap<String, List<Song>>()
        val firstNameOf = HashMap<String, String>() // album id → the name its first folder is shown under
        for ((name, tracks) in own0) {
            val id = mappedOf[name]?.id
            val first = id?.let { firstNameOf.getOrPut(it) { name } } ?: name
            own[first] = own[first].orEmpty() + tracks
        }
        val haveKeys = lazy { mine.flatMapTo(HashSet()) { OwnFileMatcher.allKeys(it.title) } }
        val ytItems = sections.filter { it.layout == ShelfLayout.CARDS }.flatMap { it.items }
        val inBoth = HashMap<String, List<Song>>() // a YouTube card's browse id → your tracks of it
        val matchedOwn = HashSet<String>()
        // BitChord Audio: the Mac's link of each of your album folders to its YouTube Music
        // release first (releases/folders → albums): the same album whatever script or edition
        // name each side uses ("Fiction" / "FICTION"; 日本語 / romaji). Then the names.
        val linkedIds = HashMap<String, String>() // your album's name → its YouTube Music album id
        for ((name, album) in mappedOf) if (name in own && album.onYouTube) linkedIds[name] = album.id
        if (mappedOf.isEmpty()) kotlinx.coroutines.withTimeoutOrNull(6_000) {
            for ((name, tracks) in own) {
                val album = com.music.bitchord.data.library.Releases.cachedAlbumFor(tracks)
                    ?: runCatching { com.music.bitchord.data.library.Releases.albumFor(tracks) }.getOrNull()
                album?.id?.takeIf { it.startsWith("MPREb") }?.let { linkedIds[name] = it }
            }
        }
        for (item in ytItems) {
            val key = item.browseId ?: continue
            val name = own.keys.firstOrNull { it !in matchedOwn && linkedIds[it] == key }
                ?: own.keys.firstOrNull { it !in matchedOwn && sameAlbum(item.title, it) } ?: continue
            inBoth[key] = own.getValue(name)
            matchedOwn += name
        }
        if (linkedIds.isNotEmpty()) TrackLog.d(TAG, "own library: '$artist' — ${linkedIds.size} of your albums linked to YouTube Music by the Mac, ${matchedOwn.size} shown as one card")
        // BitChord Audio: a release that isn't theirs (under a fifth of it, or somebody else's) is
        // not among their albums, and a single is among the singles.
        val appears = mapped?.appears.orEmpty().toHashSet()
        val places = HashMap<String, ArtistReleases.Place>() // a card's browse id → its shelf
        val albums = own.filterKeys { it !in matchedOwn }
            .entries
            .mapNotNull { (name, tracks) ->
                // BitChord Audio: a name another artist's album has too opens only this artist's
                // songs of it — by the name alone it opened the other artist's album.
                val id = (if (OwnFileMatcher.key(name) in sharedNames && !isCompilationName(name)) OWN_ALBUM + artist + SEP + name else pageOf(name, tracks))
                    ?: return@mapNotNull null
                val source = if (tracks.any(::isPcloud)) "pCloud" else "YouTube Music"
                places[id] = ArtistReleases.place(factsOf(artist, name, tracks, mappedOf[name], mappedOf[name]?.id?.let { it in appears } == true))
                val year = mappedOf[name]?.year ?: yearOf(tracks)
                mappedOf[name]?.let { a ->
                    a.sortKey.takeIf { it.isNotEmpty() }?.let { dates[id] = it }
                    rank[a.id]?.let { rank[id] = it }
                }
                ShelfItem(
                    title = name,
                    // One the Mac linked to YouTube Music's is in both, though the page there doesn't list it.
                    subtitle = when {
                        partial(name, tracks, haveKeys) -> "$PARTIAL $source"
                        mappedOf[name]?.onYouTube == true -> "$BOTH $source"
                        else -> "$CLOUD $source"
                    } + (year?.let { " · $it" } ?: ""),
                    thumbnailUrl = albumCover(name, tracks),
                    videoId = null,
                    browseId = id,
                )
            }
        fun marked(item: ShelfItem): ShelfItem {
            val tracks = item.browseId?.let { inBoth[it] } ?: return item
            val icon = if (partial(item.title, tracks, haveKeys)) PARTIAL else BOTH
            return item.copy(subtitle = "$icon ${item.subtitle}".trim())
        }
        val out = sections.map { shelf -> if (shelf.items.any { i -> i.browseId?.let { it in inBoth } == true }) shelf.copy(items = shelf.items.map(::marked)) else shelf }.toMutableList()
        val liked = likedPlaces(artist, likedAlbums, appears)
        val cards = likedAlbums.map { it to (liked[it.browseId] ?: ArtistReleases.Place.ALBUM) } +
            albums.map { it to (places[it.browseId] ?: ArtistReleases.Place.ALBUM) }
        fun on(place: ArtistReleases.Place) = cards.filter { it.second == place }.map { it.first }
        on(ArtistReleases.Place.ALBUM).takeIf { it.isNotEmpty() }?.let { more ->
            val i = ArtistReleases.albumShelf(out)
            if (i >= 0) out[i] = out[i].copy(items = out[i].items + more) else out.add(0, HomeShelf(title = labels.albums, items = more))
        }
        on(ArtistReleases.Place.SINGLE).takeIf { it.isNotEmpty() }?.let { more ->
            val i = ArtistReleases.singleShelf(out)
            if (i >= 0) out[i] = out[i].copy(items = out[i].items + more)
            else out.add(ArtistReleases.albumShelf(out) + 1, HomeShelf(title = labels.singles, items = more))
        }
        on(ArtistReleases.Place.APPEARS).takeIf { it.isNotEmpty() }?.let { more ->
            val after = maxOf(ArtistReleases.albumShelf(out), ArtistReleases.singleShelf(out))
            out.add(after + 1, HomeShelf(title = labels.appears, items = newestFirst(more.distinctBy { it.browseId }, dates, rank)))
            TrackLog.d(TAG, "own library: '$artist' — not theirs, under \"${labels.appears}\": ${more.joinToString { it.title }}")
        }
        if (extraSongs.isNotEmpty() || albums.isNotEmpty()) {
            TrackLog.d(TAG, "own library: '$artist' — ${extraSongs.size} of your songs and ${albums.size} of your albums added to the page")
        }
        return Merged(songs + extraSongs, sortedReleases(out, dates, rank))
    }

    private val RELEASE_SHELF = Regex("(?i)album|álbum|アルバム|single|sencillo|シングル|\\bep\\b|\\beps\\b")

    /** BitChord Audio: every release shelf (albums, singles, EPs) newest first by year, always. */
    // BitChord Audio: by the Mac's date ("2024-03-01", "2024-03", "2024") when the artist is
    // mapped, else the card's year; the Mac's own order breaks ties. One card per album id.
    private fun sortedReleases(
        sections: List<HomeShelf>,
        dates: Map<String, String> = emptyMap(),
        rank: Map<String, Int> = emptyMap(),
    ): List<HomeShelf> = sections.map { shelf ->
        if (shelf.layout == ShelfLayout.CARDS && RELEASE_SHELF.containsMatchIn(shelf.title)) {
            val seen = HashSet<String>()
            shelf.copy(items = newestFirst(shelf.items.filter { i -> i.browseId == null || seen.add(i.browseId!!) }, dates, rank))
        } else shelf
    }

    private fun newestFirst(items: List<ShelfItem>, dates: Map<String, String>, rank: Map<String, Int>): List<ShelfItem> = items.sortedWith(
        compareByDescending<ShelfItem> { i -> i.browseId?.let(dates::get) ?: yearIn(i.subtitle)?.toString().orEmpty() }
            .thenBy { i -> i.browseId?.let(rank::get) ?: Int.MAX_VALUE },
    )

    /** BitChord Audio: where each of [albums] (YouTube Music's, with songs you like) goes on [artist]'s page. */
    private suspend fun likedPlaces(artist: String, albums: List<ShelfItem>, appears: Set<String>): Map<String, ArtistReleases.Place> {
        val ids = albums.mapNotNull { it.browseId }
        if (ids.isEmpty()) return emptyMap()
        val mapped = runCatching { com.music.bitchord.data.library.Releases.albumsById(ids) }.getOrDefault(emptyMap())
        // The most liked first: the rest at the next visits.
        ArtistReleases.fetch(ids)
        val likes = LikedMusicCache.likedSongs.value.filter { it.albumId in ids }.groupBy { it.albumId }
        return albums.filter { it.browseId != null }.associate { card ->
            val id = card.browseId!!
            val album = mapped[id]
            val held = ArtistReleases.kept(id)
            val counted = held?.let { tracksOf(artist, it) } ?: 0
            id to ArtistReleases.place(
                ArtistReleases.Facts(
                    total = held?.tracks ?: album?.tracks?.size?.takeIf { it > 0 },
                    theirs = maxOf(counted, likes[id].orEmpty().size),
                    whole = held != null || album?.onYouTube == true,
                    counted = counted > 0,
                    credited = if (id in appears) false else creditedTo(artist, album?.artist),
                    type = album?.type,
                    songs = held?.songs ?: album?.tracks?.map { it.title }?.takeIf { it.isNotEmpty() }?.let(ArtistReleases::differentSongs),
                    asSingle = ArtistReleases.namedSingle(card.title),
                ),
            )
        }
    }
}
