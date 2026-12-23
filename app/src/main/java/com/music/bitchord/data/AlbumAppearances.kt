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
 */
object AlbumAppearances {

    data class Album(val name: String, val browseId: String?, val source: String, val cover: String? = null)

    /**
     * BitChord Audio: the page of [song]'s own album — YouTube Music's, else the album of
     * yours (pCloud) it is on, by name in either script.
     */
    fun pageOf(song: Song): String? = runCatching {
        com.music.bitchord.data.webdav.PcloudAlbums.pageIdOf(song)
            ?: song.albumId
            ?: song.albumName?.takeIf { it.isNotBlank() }?.let { name ->
                (com.music.bitchord.data.webdav.LibraryIndex.album(name).firstOrNull()
                    ?.albumName ?: WebDavRepository.albumCredits().keys.firstOrNull { OwnLibrary.sameAlbum(name, it) })
                    ?.let { LocalGroups.albumPageId(WebDavConfig.BROWSE_ID, it) }
            }
    }.getOrNull() ?: song.albumId

    private val ARTIST_SPLIT = Regex("""\s*(?:,|&|/|;|\bfeat\.?|\bft\.?|、)\s*""", RegexOption.IGNORE_CASE)

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    fun keyOf(title: String, artist: String): String? {
        val t = norm(title)
        if (t.isEmpty()) return null
        val a = norm(artist.split(ARTIST_SPLIT).firstOrNull().orEmpty())
        return "$t|$a"
    }

    // BitChord Audio: the library's songs by id only (read from its database when asked for):
    // the index held the whole library before, for as long as the app ran.
    private class Index(
        val liked: List<Song>,
        /** The songs liked only here (files of yours), too. */
        val local: Map<String, Song>,
        val library: String,
        val byKey: Map<String, List<String>>,
        /** Your files, by the same key. */
        val files: Map<String, List<String>>,
        val likedByKey: Map<String, List<Song>>,
        val likedById: Map<String, Song>,
        val whole: Boolean,
    )

    private val EMPTY_INDEX = Index(emptyList(), emptyMap(), "", emptyMap(), emptyMap(), emptyMap(), emptyMap(), false)

    private fun seconds(s: Song): Int? = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    /** BitChord Audio: the same recording — not just the same title (see OwnFileMatcher.sameRecording). */
    private fun same(one: Song, other: Song): Boolean {
        if (one.videoId == other.videoId) return true
        if (com.music.bitchord.data.sources.NotSame.blocked(one.videoId, other.videoId)) return false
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
        val library = WebDavRepository.version()
        index?.takeIf { it.liked === liked && it.local === LocalLikes.liked.value && it.library == library && it.whole }?.let { return it }
        // BitChord Audio: on the main thread (every star on screen asks) the index is never
        // built there: the last one (or empty while starting) answers while the whole one
        // is built aside.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            if (!building) {
                building = true
                Thread({
                    try { build(LikedMusicCache.likedSongs.value, WebDavRepository.version(), whole = true) } finally { building = false }
                    version.value++
                }, "album-appearances-index").start()
            }
            return index ?: EMPTY_INDEX
        }
        return build(liked, library, whole = true)
    }

    private val lock = Any()

    /** The library's half of the index, kept until the library changes: a like changes only the other. */
    @Volatile private var ofLibrary: Pair<String, Map<String, List<String>>>? = null

    private fun libraryKeys(library: String): Map<String, List<String>> {
        ofLibrary?.takeIf { it.first == library }?.let { return it.second }
        val map = HashMap<String, MutableList<String>>()
        WebDavRepository.forEachLight { s -> keyOf(s.title, s.artist)?.let { map.getOrPut(it) { ArrayList(1) } += s.videoId } }
        ofLibrary = library to map
        return map
    }

    private fun build(liked: List<Song>, library: String, whole: Boolean): Index = synchronized(lock) {
        // Built meanwhile by whoever had the lock: several songs at once ask for it.
        index?.takeIf { it.liked === liked && it.local === LocalLikes.liked.value && it.library == library && it.whole }?.let { return it }
        val byKey = HashMap<String, MutableList<String>>()
        val likedByKey = HashMap<String, MutableList<Song>>()
        val likedById = HashMap<String, Song>(liked.size * 2)
        val local = LocalLikes.liked.value
        (liked + local.values).forEach { s ->
            likedById[s.videoId] = s
            keyOf(s.title, s.artist)?.let {
                byKey.getOrPut(it) { ArrayList(2) } += s.videoId
                likedByKey.getOrPut(it) { ArrayList(2) } += s
            }
        }
        val files = if (whole) runCatching { libraryKeys(library) }.getOrDefault(emptyMap()) else emptyMap()
        Index(liked, local, library, byKey, files, likedByKey, likedById, whole).also { index = it }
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

    private fun albumOf(s: Song, source: String): Album? {
        val name = s.albumName?.takeIf { it.isNotBlank() } ?: return null
        val id = when {
            WebDavConfig.isWebDavId(s.videoId) -> LocalGroups.albumPageId(WebDavConfig.BROWSE_ID, name)
            else -> s.albumId
        }
        return Album(name, id, source, s.thumbnailUrl)
    }

    /** The albums [song] is known to be on, from what is on the phone already. */
    fun known(song: Song): List<Album> {
        val key = keyOf(song.title, song.artist)
        val idx = index()
        val copies = listOf(song) + (key?.let { idx.byKey[it].orEmpty() + idx.files[it].orEmpty() }.orEmpty())
            .distinct().mapNotNull { id -> idx.likedById[id] ?: WebDavRepository.song(id) }.filter { same(song, it) }
        return copies.mapNotNull { s -> albumOf(s, if (WebDavConfig.isWebDavId(s.videoId)) "pCloud" else "YouTube Music") }
            .distinctBy { norm(it.name) }
    }

    /** On more than one album (as far as is known here). */
    fun onSeveral(song: Song): Boolean = known(song).size > 1

    /** [known], and what YouTube Music's song search says on top. */
    suspend fun search(song: Song): List<Album> = withContext(Dispatchers.IO) {
        // BitChord Audio: a song of the catalog: every release it is on there, first out first.
        val catalog = runCatching { com.music.bitchord.data.catalog.CatalogAlbums.of(song) }.getOrDefault(emptyList()).map { r ->
            Album(r.title, r.browseId, listOfNotNull(r.type?.replaceFirstChar { it.uppercase() }, r.date?.take(4)).joinToString(" · "), r.cover)
        }
        if (catalog.isNotEmpty()) return@withContext catalog
        val known = known(song)
        val key = keyOf(song.title, song.artist) ?: return@withContext known
        val found = withTimeoutOrNull(8_000) {
            YtMusicRepository.search("${song.title} ${song.artist}", SearchFilter.SONGS).getOrNull()
        }.orEmpty().mapNotNull { r ->
            val s = when (r) {
                is SearchResult.Track -> r.song
                is SearchResult.TopTrack -> r.song
                else -> null
            } ?: return@mapNotNull null
            // BitChord Audio: the same recording, not just the same title (a tribute, a live
            // album, a re-recording of other length are other recordings).
            if (keyOf(s.title, s.artist) != key || !same(song, s)) return@mapNotNull null
            albumOf(s, "YouTube Music")
        }
        (known + found).distinctBy { norm(it.name) }
    }
}
