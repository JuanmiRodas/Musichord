package com.music.bitchord.data

import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.isSameTrackAs
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * BitChord Audio: the albums a song is on — its studio album, a single, a
 * compilation, a deluxe edition — and whether it is liked on any of them.
 *
 * "The same song" is the same title and artist exactly (a live version or a
 * remix is a song of its own). Known straight away from your Liked Music and
 * your pCloud files; [search] also asks YouTube Music, for the song's menu.
 *
 * Where a song is on is asked of everything that knows: the Mac's release mapping
 * ([com.music.bitchord.data.library.Releases]) for every copy of the recording, each folder of
 * yours it is in, the series catalog, your likes, and YouTube Music. [AlbumMerge] makes one list of it.
 */
object AlbumAppearances {

    data class Album(
        val name: String,
        val browseId: String?,
        val source: String,
        val cover: String? = null,
        /** "single", "ep", "album", "soundtrack", "compilation" when known. */
        val type: String? = null,
        /** "YYYY", "YYYY-MM" or "YYYY-MM-DD" when known. */
        val date: String? = null,
    )

    /**
     * BitChord Audio: the page of [song]'s own album — YouTube Music's, else the album of
     * yours (pCloud) it is on, by name in either script.
     */
    fun pageOf(song: Song): String? = runCatching {
        com.music.bitchord.data.webdav.PcloudAlbums.pageIdOf(song)
            ?: song.albumId
            ?: song.albumName?.takeIf { it.isNotBlank() }?.let { name ->
                OwnLibrary.pcloudAlbumPage(name, song.artist)
                    ?: WebDavRepository.albumCredits().keys.asSequence().filter { OwnLibrary.sameAlbum(name, it) }
                        .firstNotNullOfOrNull { OwnLibrary.pcloudAlbumPage(it, song.artist) }
            }
    }.getOrNull() ?: song.albumId

    private val ARTIST_SPLIT = Regex("""\s*(?:,|&|/|;|\bfeat\.?|\bft\.?|、)\s*""", RegexOption.IGNORE_CASE)

    private val NOTE = Regex("""[(\[（【][^)\]）】]*[)\]）】]?""")

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    fun keyOf(title: String, artist: String): String? {
        val t = norm(title)
        if (t.isEmpty()) return null
        // BitChord Audio: "AiM (前田愛)" and "AiM" are one singer.
        val first = artist.split(ARTIST_SPLIT).firstOrNull().orEmpty()
        val a = norm(first.replace(NOTE, " ")).ifEmpty { norm(first) }
        return "$t|$a"
    }

    // BitChord Audio: only liked songs live in Index (~1 MB); pCloud's 22k files stay separate in
    // [ofLibrary] so rendering stars never forces building the full library key map (~14 MB).
    private class Index(
        val liked: List<Song>,
        /** The songs liked only here (files of yours), too. */
        val local: Map<String, Song>,
        val byKey: Map<String, List<String>>,
        val likedByKey: Map<String, List<Song>>,
        val likedById: Map<String, Song>,
    )

    private val EMPTY_INDEX = Index(emptyList(), emptyMap(), emptyMap(), emptyMap(), emptyMap())

    private fun seconds(s: Song): Int? = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    /** BitChord Audio: the same recording — not just the same title (see OwnFileMatcher.sameRecording). */
    internal fun same(one: Song, other: Song): Boolean {
        if (one.videoId == other.videoId) return true
        if (com.music.bitchord.data.sources.NotSame.blocked(one.videoId, other.videoId)) return false
        if (com.music.bitchord.data.sources.HeardLinks.isSameRecording(one.videoId, other.videoId)) return true
        // Each as its own file says it is, not as the list it is shown in does.
        val a = com.music.bitchord.data.sources.RecordingIdentity.of(one)
        val b = com.music.bitchord.data.sources.RecordingIdentity.of(other)
        return OwnFileMatcher.sameRecording(
            a.title, a.albumName, seconds(a),
            b.title, b.albumName, seconds(b),
            artist = a.artist.ifBlank { b.artist },
        )
    }

    private class Playing(val song: Song, val asOf: Int, val ids: Set<String>)
    @Volatile private var playing: Playing? = null

    /**
     * BitChord Audio: whether [row] is the song [current] is, for the mark of what is playing: a
     * copy of it by the links (whatever it is called there), the liked copy its star stands for,
     * else the same name (either script) and the same recording. A video's length, or one not
     * known, says nothing: then the names have to be the same as written.
     */
    fun isPlaying(row: Song, current: Song): Boolean {
        val asOf = LikeLookup.changes.value * 31 + version.value
        val now = playing?.takeIf { it.asOf == asOf && it.song == current } ?: Playing(
            current, asOf,
            runCatching {
                com.music.bitchord.data.library.LibraryLinks.membersOf(current.videoId, current) + LocalLikes.heartsOf(current.videoId, current)
            }.getOrDefault(emptySet()) + setOfNotNull(current.videoId, runCatching { likedCopy(current)?.videoId }.getOrNull()),
        ).also { playing = it }
        if (com.music.bitchord.data.sources.NotSame.blocked(row.videoId, current.videoId)) return false
        if (row.videoId in now.ids || LocalLikes.links.value[row.videoId] in now.ids) return true
        val written = row.isSameTrackAs(current)
        val lengths = seconds(row)?.let { a -> seconds(current)?.let { b -> a to b } }
        // The lengths first: reading the names of every row of a long list takes a while.
        if (!written && (lengths == null || !OwnFileMatcher.sameLength(lengths.first, lengths.second) || !OwnFileMatcher.sameName(row, current))) return false
        fun timeless(s: Song) = s.isVideo || SongVersions.looksLikeVideo(s)
        if (lengths != null && !timeless(row) && !timeless(current)) return same(row, current)
        return written && OwnFileMatcher.kindsOf(row.title, row.albumName) ==
            OwnFileMatcher.kindsOf(current.title, current.albumName)
    }

    @Volatile
    private var index: Index? = null

    /** BitChord Audio: bumped when a fresh [index] is ready — what the stars redraw on. */
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Forces stars and album appearance lookups to re-evaluate (e.g. after unlinking). */
    fun invalidate(clearContext: Boolean = true) {
        if (clearContext) com.music.bitchord.data.sources.AlbumVersionContext.invalidate()
        index = null
        version.value++
    }

    @Volatile private var building = false

    private fun index(): Index {
        val liked = LikedMusicCache.likedSongs.value
        val local = LocalLikes.liked.value
        index?.takeIf { it.liked === liked && it.local === local }?.let { return it }
        // BitChord Audio: on the main thread (every star on screen asks) the index is never
        // built there: the last one (or empty while starting) answers while the liked index
        // is built aside.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            if (!building) {
                building = true
                Thread({
                    try { build(LikedMusicCache.likedSongs.value) } finally { building = false }
                    version.value++
                }, "album-appearances-index").start()
            }
            return index ?: EMPTY_INDEX
        }
        return build(liked)
    }

    private val lock = Any()
    private val libraryLock = Any()

    /** The library's half of the index, kept until the library changes or memory pressure drops it. */
    @Volatile private var ofLibrary: Pair<String, Map<String, List<String>>>? = null

    private fun libraryKeys(library: String): Map<String, List<String>> {
        ofLibrary?.takeIf { it.first == library }?.let { return it.second }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return ofLibrary?.second.orEmpty()
        }
        return synchronized(libraryLock) {
            ofLibrary?.takeIf { it.first == library }?.let { return@synchronized it.second }
            val map = HashMap<String, MutableList<String>>()
            WebDavRepository.forEachLight { s -> keyOf(s.title, s.artist)?.let { map.getOrPut(it) { ArrayList(1) } += s.videoId } }
            ofLibrary = library to map
            map
        }
    }

    private fun build(liked: List<Song>): Index = synchronized(lock) {
        val local = LocalLikes.liked.value
        // Built meanwhile by whoever had the lock: several songs at once ask for it.
        index?.takeIf { it.liked === liked && it.local === local }?.let { return it }
        val byKey = HashMap<String, MutableList<String>>()
        val likedByKey = HashMap<String, MutableList<Song>>()
        val likedById = HashMap<String, Song>(liked.size * 2)
        (liked + local.values).forEach { s ->
            likedById[s.videoId] = s
            keyOf(s.title, s.artist)?.let {
                byKey.getOrPut(it) { ArrayList(2) } += s.videoId
                likedByKey.getOrPut(it) { ArrayList(2) } += s
            }
        }
        Index(liked, local, byKey, likedByKey, likedById).also { index = it }
    }

    /** BitChord Audio: drops cached appearance indexes (~15.8 MB) without flickering visible stars. */
    fun releaseCache() {
        synchronized(lock) { index = null }
        synchronized(libraryLock) { ofLibrary = null }
        playing = null
        searched.evictAll()
    }

    /**
     * The liked copy of [song]: itself when liked, else the same song liked
     * off another album (or another upload) — null when it isn't liked anywhere.
     */
    fun likedCopy(song: Song): Song? {
        // If a stale song-links entry falsely tied this track to a downloaded/linked recording of
        // a different version or length, record its metadata so DownloadedCopies drops the false badge.
        if (LocalLikes.seenSong(song.videoId) == null &&
            (song.videoId in LocalLikes.links.value || song.videoId in com.music.bitchord.download.DownloadedCopies.ids.value)
        ) {
            LocalLikes.saw(song)
            val rec = runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(song.videoId) }.getOrNull()
            if (rec != null && com.music.bitchord.data.library.LibraryLinks.isOtherRecording(rec, song)) {
                com.music.bitchord.download.DownloadedCopies.invalidate()
            }
        }
        if (LikeLookup.isLiked(song)) return song
        fun still(s: Song) = LikeLookup.status(s.videoId) != com.music.bitchord.data.model.LikeStatus.INDIFFERENT
        val named = keyOf(song.title, song.artist)?.let { key ->
            index().likedByKey[key].orEmpty().firstOrNull { same(song, it) && still(it) }
        }
        // BitChord Audio: else the liked song it is under another spelling (romaji, Japanese), the
        // way pages and search find it: every list with a star says the same.
        return named ?: runCatching { com.music.bitchord.data.sources.SourceMap.likedSongFor(song) }.getOrNull()?.takeIf(::still)
    }

    /**
     * BitChord Audio: whether two lengths outside [OwnFileMatcher.sameLength] are worth verifying
     * by audio fingerprint — either 5–12 s of trailing silence / reissue fade drift on a full song,
     * or a CD hidden track (+60 s appended after a >= 2 min studio song, e.g. 7:45 vs 4:03).
     */
    internal fun isAudioCheckLengthPair(songSec: Int, likedSec: Int): Boolean {
        if (songSec <= 0 || likedSec <= 0) return false
        val drift = kotlin.math.abs(songSec - likedSec)
        if (OwnFileMatcher.sameLength(songSec, likedSec)) return false
        if (drift in 5..12 && minOf(songSec, likedSec) >= 90) return true
        return songSec >= likedSec + 60 && likedSec >= 120
    }

    /**
     * BitChord Audio: finds a liked recording of the same title+artist whose duration is either
     * 5–12 s off (trailing silence) or >= 60 s shorter (CD hidden track) and has no audio-check
     * verdict yet. Returns `(likedSong, copyIdToCompare)` for [com.music.bitchord.data.sources.HeardLinks.ask].
     */
    fun audioCheckCandidate(song: Song, alreadyMatchedLikedIds: Set<String> = emptySet()): Pair<Song, String>? {
        if (!LocalLikes.isYouTubeId(song.videoId) || song.isVideo || SongVersions.looksLikeVideo(song)) return null
        val songSec = seconds(song) ?: return null
        val key = keyOf(song.title, song.artist) ?: return null
        fun still(s: Song) = LikeLookup.status(s.videoId) != com.music.bitchord.data.model.LikeStatus.INDIFFERENT
        val a = com.music.bitchord.data.sources.RecordingIdentity.of(song)
        val aKinds = OwnFileMatcher.kindsOf(a.title, a.albumName)
        val aVer = OwnFileMatcher.versionLabel(a.title)
        for (liked in index().likedByKey[key].orEmpty()) {
            if (liked.videoId == song.videoId || liked.videoId in alreadyMatchedLikedIds || !still(liked)) continue
            if (com.music.bitchord.data.sources.NotSame.blocked(song.videoId, liked.videoId)) continue
            val b = com.music.bitchord.data.sources.RecordingIdentity.of(liked)
            val likedSec = seconds(b) ?: continue
            if (!isAudioCheckLengthPair(songSec, likedSec)) continue
            if (OwnFileMatcher.kindsOf(b.title, b.albumName) != aKinds) continue
            if (OwnFileMatcher.versionLabel(b.title) != aVer) continue
            val artist = a.artist.ifBlank { b.artist }
            if (artist.isNotBlank() && com.music.bitchord.data.sources.AlbumVersionContext.areIncompatibleAlbums(artist, a.albumName, b.albumName)) continue
            val copyId = runCatching { com.music.bitchord.data.library.LibraryLinks.libraryFileFor(liked.videoId, liked) }.getOrNull()
                ?: runCatching { com.music.bitchord.data.sources.SourceMap.entry(liked.videoId)?.file }.getOrNull()
                ?: liked.videoId
            if (com.music.bitchord.data.sources.HeardLinks.hasVerdict(song.videoId, copyId) ||
                com.music.bitchord.data.sources.HeardLinks.hasVerdict(song.videoId, liked.videoId)
            ) continue
            return liked to copyId
        }
        return null
    }

    private fun albumOf(s: Song, source: String): Album? {
        val name = s.albumName?.takeIf { it.isNotBlank() } ?: return null
        val id = when {
            WebDavConfig.isWebDavId(s.videoId) -> OwnLibrary.pcloudAlbumPage(name, s.artist)
            else -> s.albumId
        }
        return Album(name, id, source, s.thumbnailUrl)
    }

    /** Every id of [song]'s recording the song links and the release mapping tie to it; its own first. */
    internal fun idsOf(song: Song): Set<String> {
        val links = com.music.bitchord.data.library.LibraryLinks
        val out = linkedSetOf(song.videoId)
        runCatching { out += links.membersOf(song.videoId, song) }
        runCatching { com.music.bitchord.data.library.Releases.fileIdFor(song.videoId, song) }.getOrNull()?.let { file ->
            out += file
            runCatching { out += links.membersOf(file) }
        }
        return out.filterTo(LinkedHashSet()) { it == song.videoId || !com.music.bitchord.data.sources.NotSame.blocked(song.videoId, it) }
    }

    /** The page of your pCloud album [name], when you have files on it by [by]: by name alone it was anybody's. */
    private fun ownPage(name: String?, by: String): String? = OwnLibrary.pcloudAlbumPage(name, by)

    /** The releases the Mac mapped the recording to, by any of its [ids]. */
    private fun mapped(song: Song, ids: Collection<String>): List<Album> = ids.filter(LocalLikes::isYouTubeId).flatMap { id ->
        val releases = com.music.bitchord.data.library.Releases
        releases.releasesOf(id, song).filter { it.title.isNotBlank() && !com.music.bitchord.data.library.Gatherings.isPage(it.id) }.map { r ->
            // Its page is its own id's, YouTube Music's or a folder of yours ("dir:…"): the tracks the
            // Mac lists on it. Never the album of one of its files: that is often a single's.
            Album(r.title, r.id, if (releases.isFolderAlbum(r.id)) "pCloud" else "YouTube Music", r.thumbnail ?: releases.cachedAlbum(r.id)?.thumbnail, r.type.ifBlank { null }, r.year?.toString())
        }
    }

    /** The albums of yours the recording's files are on: the one the Mac linked the folder to, else the file's own. */
    private fun ofFiles(song: Song, ids: Collection<String>, mapped: Boolean): List<Album> = ids.filter(WebDavConfig::isWebDavId).mapNotNull { id ->
        val releases = com.music.bitchord.data.library.Releases
        val names = com.music.bitchord.data.library.LibraryNames
        val file = WebDavRepository.song(id)
        releases.folderOf(id)?.takeUnless(com.music.bitchord.data.library.Gatherings::isFolder)?.let(releases::cachedAlbumOfFolder)?.let { a ->
            return@mapNotNull Album(a.title, a.id, "pCloud", a.thumbnail ?: file?.thumbnailUrl, a.type.ifBlank { null }, a.sortKey.ifBlank { null })
        }
        // An alias in another album's folder is no file of the listing: its folder says the album.
        val path = names.pathOf(id) ?: return@mapNotNull null
        // A file loose in its artist's folder is in no release's: the album its tag says (often the
        // series: "Koutetsushin JEEG") is no release when the ones the recording is on are known.
        if (mapped && names.isLoose(path)) return@mapNotNull null
        val name = (if (file != null) file.albumName else names.releaseOf(path))
            ?.takeIf { it.isNotBlank() && !names.isRoleAlbum(it, path) } ?: return@mapNotNull null
        ownPage(name, file?.artist ?: song.artist)?.let { Album(name, it, "pCloud", file?.thumbnailUrl) }
    }

    private fun named(song: Song): List<Album> {
        val key = keyOf(song.title, song.artist)
        val idx = index()
        val files = key?.let { k ->
            runCatching { libraryKeys(WebDavRepository.version())[k].orEmpty() }.getOrDefault(emptyList())
        }.orEmpty()
        val copies = listOf(song) + (key?.let { idx.byKey[it].orEmpty() + files }.orEmpty())
            .distinct().mapNotNull { id -> idx.likedById[id] ?: WebDavRepository.song(id) }.filter { same(song, it) }
        return copies.mapNotNull { s -> albumOf(s, if (WebDavConfig.isWebDavId(s.videoId)) "pCloud" else "YouTube Music") }
    }

    /**
     * The releases this very recording is on, as the Mac mapped them (of what is on the phone):
     * nothing found by its name, which could be another take.
     */
    fun ofRecording(song: Song): List<Album> {
        val ids = idsOf(song)
        val mapped = mapped(song, ids)
        return AlbumMerge.merge(song.title, mapped + ofFiles(song, ids, mapped.isNotEmpty())).map { a ->
            // The cover you picked for the release comes before the one it was given.
            val picked = a.browseId?.let { com.music.bitchord.data.covers.ReleaseCovers.run {
                // Picked on a folder's page when that was your album's of its name: still its cover.
                val before = it.takeIf(com.music.bitchord.data.library.Releases::isFolderAlbum)?.let { ownPage(a.name, song.artist) }
                urlOf(listOfNotNull(it, before).map(::idOf))
            } }
            if (picked != null) a.copy(cover = picked) else a
        }
    }

    /** Has [ofRecording] answer with the newest of what the Mac says (only what changed since is fetched). */
    suspend fun refreshRecording(song: Song) {
        val releases = com.music.bitchord.data.library.Releases
        withTimeoutOrNull(12_000) { idsOf(song).filter(LocalLikes::isYouTubeId).take(8).forEach { releases.of(it) } }
        releases.refreshFolders(idsOf(song).mapNotNull(releases::folderOf).distinct().take(16))
    }

    /**
     * Where [song]'s album button can go: the pages of the releases this very recording is on,
     * the series catalog's among them. [soFar] gets those known at once.
     */
    suspend fun destinations(song: Song, soFar: (List<Album>) -> Unit = {}): List<Album> = withContext(Dispatchers.IO) {
        fun open(all: List<Album>) = all.filter { it.browseId != null }
        soFar(open(ofRecording(song)))
        val catalog = runCatching { com.music.bitchord.data.catalog.CatalogAlbums.of(song) }.getOrDefault(emptyList()).map { r ->
            Album(r.title, r.browseId, "", r.cover, r.type, r.date)
        }
        runCatching { refreshRecording(song) }
        open(AlbumMerge.merge(song.title, catalog + ofRecording(song)))
    }

    /** The albums [song] is known to be on, from what is on the phone already. */
    fun known(song: Song): List<Album> {
        val ids = idsOf(song)
        val mapped = mapped(song, ids)
        return AlbumMerge.merge(song.title, mapped + ofFiles(song, ids, mapped.isNotEmpty()) + named(song))
    }

    /** On more than one album (as far as is known here). */
    fun onSeveral(song: Song): Boolean {
        val ids = idsOf(song)
        val mapped = mapped(song, ids)
        val direct = AlbumMerge.merge(song.title, mapped + ofFiles(song, ids, mapped.isNotEmpty()))
        if (direct.size > 1) return true
        return AlbumMerge.merge(song.title, direct + named(song)).size > 1
    }

    /** What YouTube Music's search said of a song this run: a menu opened again doesn't ask again. */
    private val searched = android.util.LruCache<String, List<Album>>(200)

    private suspend fun onYouTube(song: Song): List<Album> {
        val memo = song.videoId + "|" + song.title
        searched.get(memo)?.let { return it }
        if (YouTubeLimit.active()) return emptyList()
        val matcher = com.music.bitchord.data.sources.OwnFileMatcher
        val results = withTimeoutOrNull(8_000) {
            YtMusicRepository.search("${song.title} ${song.artist}", SearchFilter.SONGS).getOrNull()
        } ?: return emptyList()
        val wanted = matcher.wantedKeys(song.title, song.artist)
        return results.mapNotNull { r ->
            val s = when (r) {
                is SearchResult.Track -> r.song
                is SearchResult.TopTrack -> r.song
                else -> null
            } ?: return@mapNotNull null
            // BitChord Audio: the same recording, not just the same title (a tribute, a live
            // album, a re-recording of other length are other recordings), in either script.
            if (matcher.allKeys(s.title).none { it in wanted } || !matcher.sameArtist(song.artist, s.artist) || !same(song, s)) return@mapNotNull null
            albumOf(s, "YouTube Music")
        }.also { searched.put(memo, it) }
    }

    /**
     * Every album [song] is on: [known], with the newest mapping pCloud has, the series catalog's
     * releases and what YouTube Music's song search adds. [soFar] gets the list as it grows.
     */
    suspend fun search(song: Song, soFar: (List<Album>) -> Unit = {}): List<Album> = withContext(Dispatchers.IO) {
        val releases = com.music.bitchord.data.library.Releases
        soFar(known(song))
        val catalog = runCatching { com.music.bitchord.data.catalog.CatalogAlbums.of(song) }.getOrDefault(emptyList()).map { r ->
            Album(r.title, r.browseId, "", r.cover, r.type, r.date)
        }
        // The recording's other copies: by the links, the liked one, and your files of its name.
        val liked = runCatching { likedCopy(song) }.getOrNull()
        val files = runCatching {
            com.music.bitchord.data.sources.OwnFileMatcher.matches(song.title, song.artist, seconds(song), song.albumName)
        }.getOrDefault(emptyList()).filter { !com.music.bitchord.data.sources.NotSame.blocked(song.videoId, it.videoId) }
        val ids = LinkedHashSet(idsOf(song))
        (listOfNotNull(liked) + files.take(12)).forEach { ids += idsOf(it) }
        // The newest of what the Mac says about each (only what changed since is fetched).
        withTimeoutOrNull(12_000) { ids.filter(LocalLikes::isYouTubeId).take(8).forEach { releases.of(it) } }
        val own = LinkedHashSet(ids + idsOf(song))
        releases.refreshFolders(own.mapNotNull(releases::folderOf).distinct().take(16))
        releases.albumsById(own.filter(LocalLikes::isYouTubeId).flatMap { releases.releasesOf(it, song) }.map { it.id }.filter { it.startsWith("dir:") }.distinct())
        val mapped = mapped(song, own)
        val here = catalog + mapped + ofFiles(song, own, mapped.isNotEmpty()) + named(song) + files.mapNotNull { albumOf(it, "pCloud") }
        soFar(AlbumMerge.merge(song.title, here))
        val all = AlbumMerge.merge(song.title, here + onYouTube(song))
        // An album known by name only: its page looked for, so that it opens.
        val lost = all.filter { it.browseId == null }.take(3)
        val pages = lost.associateWith { a ->
            runCatching { com.music.bitchord.data.webdav.PcloudAlbums.resolveYouTubeAlbum(song.copy(albumName = a.name, albumId = null)) }.getOrNull() ?: ownPage(a.name, song.artist)
        }
        AlbumMerge.merge(song.title, all.map { a -> pages[a]?.let { a.copy(browseId = it) } ?: a }).also { found ->
            TrackLog.d("BitChord", "appears on: '${song.title}' — ${found.size} albums (${found.joinToString { it.name }}), ${found.count { it.browseId == null }} without a page")
        }
    }
}
