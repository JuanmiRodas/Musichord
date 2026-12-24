package com.music.bitchord.data

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.webdav.LibraryIndex
import com.music.bitchord.data.webdav.TypedNames
import com.music.bitchord.data.webdav.TypedQuery
import com.music.bitchord.data.webdav.TypedText
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * BitChord Audio: everything of yours named like what is being typed: your liked songs first, then
 * the artists, albums and songs of your library, uploads and downloads. All of it is on the phone,
 * so it is there before YouTube Music answers, and without a connection.
 */
object TypedSearch {

    data class Found(
        val query: String,
        val liked: List<Song>,
        val artists: List<BrowseItem>,
        val albums: List<SearchAlbums.Card>,
        val songs: List<Song>,
    )

    private const val LIKED = 5
    private const val ARTISTS = 3
    private const val ALBUMS = 4
    private const val SONGS = 5
    private const val KEPT_MS = 3 * 60_000L

    private class Named<T>(val it: T, val text: TypedText)
    private class LikedArtist(val name: String, val id: String?, val cover: String?, var songs: Int)
    private class LikedAlbum(val name: String, val songs: MutableList<Song>)

    /** What isn't in the library's database — likes, uploads, downloads — ready to be looked in. */
    private class Held(
        val likes: List<Song>, val uploads: List<Song>, val downloads: Int, val readings: Boolean,
        val liked: List<Named<Song>>, val others: List<Named<Song>>,
        val artists: List<Named<LikedArtist>>, val albums: List<Named<LikedAlbum>>,
    )

    @Volatile private var held: Held? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var letGo: Job? = null

    private fun current(): Held? = held?.takeIf {
        it.likes === LikedMusicCache.likedSongs.value && it.uploads === OwnLibrary.uploads.value &&
            it.downloads == com.music.bitchord.download.Downloads.savedCount() && it.readings == com.music.bitchord.data.sources.JapaneseReading.ready
    }

    /** Whether [find] can already look among your likes ([warmUp]). */
    val ready: Boolean get() = current() != null

    /** Gets your likes, uploads and downloads ready, and the library's names if they changed. */
    @Synchronized
    fun warmUp() {
        TypedNames.refresh()
        if (current() != null) return
        val likes = LikedMusicCache.likedSongs.value
        val uploads = OwnLibrary.uploads.value
        val downloads = com.music.bitchord.download.Downloads.savedMetadataSongs()
        val readings = com.music.bitchord.data.sources.JapaneseReading.ready
        val songs = likes.filter { !it.isVideo }.distinctBy { it.videoId }
        val ids = songs.mapTo(HashSet()) { it.videoId }
        val artists = LinkedHashMap<String, LikedArtist>()
        val albums = LinkedHashMap<String, LikedAlbum>()
        for (s in songs) {
            val refs = s.artists.associate { OwnFileMatcher.key(it.name) to it.browseId }
            OwnLibrary.namesIn(s.artist).forEachIndexed { i, name ->
                val key = OwnFileMatcher.key(name).ifEmpty { return@forEachIndexed }
                val id = (refs[key] ?: s.artistId?.takeIf { i == 0 })?.takeIf { it.startsWith("UC") }
                val before = artists[key]
                if (before == null || (before.id == null && id != null)) artists[key] = LikedArtist(name, id, s.thumbnailUrl, (before?.songs ?: 0) + 1)
                else before.songs++
            }
            s.albumName?.trim()?.takeIf { it.isNotEmpty() }?.let { a -> albums.getOrPut(OwnFileMatcher.key(a).ifEmpty { a }) { LikedAlbum(a, ArrayList(2)) }.songs += s }
        }
        held = Held(
            likes, uploads, downloads.size, readings,
            liked = songs.map { Named(it, TypedText.of(it.title, it.artist)) },
            others = (uploads + downloads).filter { it.videoId !in ids }.distinctBy { it.videoId }.map { Named(it, TypedText.of(it.title, it.artist)) },
            artists = artists.values.map { Named(it, TypedText.of(it.name)) },
            albums = albums.values.map { a -> Named(a, TypedText.of(a.name, a.songs.map { it.artist }.distinct().take(3).joinToString(" "))) },
        )
    }

    private fun <T> best(among: List<Named<T>>, q: TypedQuery): List<Pair<T, Int>> =
        among.mapNotNull { n -> q.rank(n.text)?.let { Triple(n.it, it, n.text.words.length) } }
            .sortedWith(compareBy({ it.second }, { it.third })).map { it.first to it.second }

    /** What of yours is named like [text]. [artistLabel]: "Artist", under one's name. Not on the main thread. */
    fun find(text: String, artistLabel: String): Found {
        val started = System.currentTimeMillis()
        val q = TypedQuery(text)
        if (q.isEmpty) return Found(text, emptyList(), emptyList(), emptyList(), emptyList())
        val mine = current()
        // One letter is in the middle of every name: only what starts with it.
        val far = if (q.words.sumOf { it.length } < 2 && !com.music.bitchord.data.sources.JapaneseReading.isJapanese(text)) 2 else 5

        val liked = best(mine?.liked.orEmpty(), q).filter { it.second <= far }.map { it.first }.distinctBy(::nameKey).take(LIKED)
        val taken = liked.mapTo(HashSet(), ::nameKey)
        val files = (TypedNames.find(q, TypedNames.SONG, SONGS * 3)?.filter { it.rank <= far }?.mapNotNull { r -> r.id?.let(WebDavRepository::song)?.let { it to r.rank } }
            // The names are being made for the first time: the songs, by their words.
            ?: WebDavRepository.withWords(q.words, SONGS * 3).map { it to 4 })
        val songs = (best(mine?.others.orEmpty(), q).filter { it.second <= far }.take(SONGS) + files).sortedBy { it.second }
            .map { it.first }.filter { s -> taken.add(nameKey(s)) && liked.none { same(it, s) } }.take(SONGS)

        val library = TypedNames.find(q, TypedNames.ARTIST, ARTISTS * 2).orEmpty()
        val likedArtists = best(mine?.artists.orEmpty(), q)
        val byKey = likedArtists.associateBy { OwnFileMatcher.key(it.first.name) }
        val artists = (library.map { r -> Triple(r.name, r.rank, r.songs + (byKey[OwnFileMatcher.key(r.name)]?.first?.songs ?: 0)) } +
            likedArtists.map { (a, rank) -> Triple(a.name, rank, a.songs) })
            .filter { it.second <= far }
            .sortedWith(compareBy({ it.second }, { -it.third })).distinctBy { OwnFileMatcher.key(it.first) }.take(ARTISTS)
            .map { (name, _, _) ->
                val known = byKey[OwnFileMatcher.key(name)]?.first
                BrowseItem(
                    // Its YouTube Music page has your own music in it as well.
                    browseId = known?.id ?: LocalGroups.artistPageId(WebDavConfig.BROWSE_ID, name),
                    title = name,
                    subtitle = artistLabel,
                    thumbnailUrl = known?.cover ?: LibraryIndex.artist(name).firstNotNullOfOrNull { it.thumbnailUrl },
                    type = BrowseType.ARTIST,
                )
            }

        val likedAlbums = best(mine?.albums.orEmpty(), q)
        val likedByKey = likedAlbums.associate { OwnFileMatcher.key(it.first.name) to it.first.songs }
        val albums = (likedAlbums.map { (a, rank) -> Triple(a.name, rank, a.songs.size) } +
            TypedNames.find(q, TypedNames.ALBUM, ALBUMS * 2).orEmpty().map { Triple(it.name, it.rank, it.songs) })
            .filter { it.second <= far }
            .sortedWith(compareBy({ it.second }, { -it.third })).distinctBy { OwnFileMatcher.key(it.first) }
            .asSequence()
            .flatMap { (name, _, _) -> OwnLibrary.albumsNamed(name, likedByKey[OwnFileMatcher.key(name)].orEmpty()) }
            // Another artist's album of that name doesn't answer "name and artist".
            .filter { q.rank(TypedText.of(it.name, it.credits.joinToString(" "))) != null }
            .take(ALBUMS).toList()

        TrackLog.d("BitChord", "typed '$text': ${liked.size} liked, ${artists.size} artists, ${albums.size} albums, ${songs.size} songs of yours in ${System.currentTimeMillis() - started} ms")
        letGo?.cancel()
        letGo = scope.launch { delay(KEPT_MS); held = null }
        return Found(text, liked, artists, albums, songs)
    }

    private fun nameKey(s: Song) = OwnFileMatcher.key(s.title) + "|" + OwnFileMatcher.key(OwnLibrary.mainName(s.artist))

    /** The list while typing: yours ([mine] and the [series]), then YouTube Music's [theirs], nothing twice. */
    fun rows(mine: Found?, series: List<SearchResult>, theirs: List<SearchResult>): List<SearchResult> {
        if (mine == null) return series + theirs
        val browse = theirs.mapNotNull { (it as? SearchResult.Browse)?.item }
        val albums = SearchAlbums.merge(mine.albums, browse)
        val taken = HashSet(albums.taken)
        val artists = mine.artists.map { a ->
            // YouTube Music's page of them has yours in it, and their photo.
            browse.firstOrNull { it.type == BrowseType.ARTIST && (it.browseId == a.browseId || OwnLibrary.sameName(it.title, a.title)) }?.also { taken += it.browseId } ?: a
        }
        val songs = mine.liked + mine.songs
        val rest = theirs.filter { r ->
            when (r) {
                is SearchResult.Browse -> r.item.browseId !in taken
                is SearchResult.Track -> songs.none { same(it, r.song) }
                is SearchResult.TopTrack -> songs.none { same(it, r.song) }
            }
        }
        return mine.liked.map { SearchResult.Track(it) } + series + (artists + albums.mine).distinctBy { it.browseId }.map { SearchResult.Browse(it) } +
            mine.songs.map { SearchResult.Track(it) } + rest
    }

    private fun same(a: Song, b: Song) = a.videoId == b.videoId || OwnLibrary.sameSong(a, b)
}
