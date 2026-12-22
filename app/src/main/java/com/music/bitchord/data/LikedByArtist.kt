package com.music.bitchord.data

import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.catalog.SeriesV3
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.text.NameText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale

/**
 * BitChord Audio: your liked songs by one artist — the artist page's "Liked
 * songs" row, as Spotify has. Read off Liked Music as last synced, the files
 * liked only here and the device's own Liked playlist; an artist is matched by
 * their page id where the song carries one, else by name in the credit
 * ("A, B & C feat. D"). A series page's row counts the stars of its own songs.
 */
object LikedByArtist {
    const val PREFIX = "likedby:"

    fun browseIdFor(artistName: String, artistBrowseId: String?): String =
        PREFIX + (artistBrowseId.orEmpty()) + "|" + artistName

    fun parse(browseId: String): Pair<String?, String>? {
        if (!browseId.startsWith(PREFIX)) return null
        val rest = browseId.removePrefix(PREFIX)
        val id = rest.substringBefore('|').ifBlank { null }
        val name = rest.substringAfter('|', "")
        return id to name
    }

    private val SPLIT = Regex("""\s*(?:,|&|/|;|、|[()（）\[\]]|\bcv\b[.:：]?|\bfeat\.?|\bft\.?|\bwith\b|\bx\b)\s*""", RegexOption.IGNORE_CASE)
    private val BRACKETS = Regex("""[(（][^()（）]*[)）]""")

    /** A name whichever way round it is written: "Utada Hikaru" is "Hikaru Utada". */
    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .split(NameText.NOT_WORD).filter { it.isNotEmpty() }.sorted().joinToString("")

    /** The names a page goes by: whole, without its brackets, and the Japanese one in them. */
    private fun namesOf(page: String): Set<String> =
        (listOf(page, page.replace(BRACKETS, " ")) + BRACKETS.findAll(page).map { it.value }.filter { b -> b.any { it.code >= 0x3040 && it.isLetter() } })
            .map(::norm).filterTo(HashSet()) { it.isNotEmpty() }

    fun isBy(song: Song, artistName: String, artistBrowseId: String?): Boolean {
        if (artistBrowseId != null && (song.artistId == artistBrowseId || song.artists.any { it.browseId == artistBrowseId })) return true
        val want = namesOf(artistName)
        val names = (song.artists.map { it.name } + song.artist).flatMap { listOf(it) + it.split(SPLIT) }
        return names.any { norm(it) in want }
    }

    /** One row per like: two copies of a song that share a heart are one. */
    private fun oneOfEach(songs: List<Song>): List<Song> = songs.distinctBy(::likeOf)

    private fun likeOf(s: Song): String = LocalLikes.heartOf(s.videoId, s)?.takeIf(LocalLikes::hasLike) ?: s.videoId

    /**
     * The liked songs of a page, newest like first. A series or game page has no artist to look
     * for ("Pokémon" sings three songs): its likes are the songs of all its tabs and albums whose
     * star is on, asked as the star itself asks, in the page's order. Told again as the page is
     * read and as likes change.
     */
    fun flow(name: String, browseId: String?): Flow<List<Song>> {
        val page = browseId?.takeIf(SeriesCatalog::isPage)
        val likes = combine(LikeLookup.changes, AlbumAppearances.version) { a, b -> a to b }
        val found = if (page == null) likes.conflate().map { byArtist(name, browseId) } else {
            combine(SeriesV3.songsOf(page), likes) { songs, _ -> songs }.conflate().map(::starred)
        }
        return found.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    /** [flow]'s list as it is now, whole. */
    suspend fun songs(name: String, browseId: String?): List<Song> = withContext(Dispatchers.Default) {
        val page = browseId?.takeIf(SeriesCatalog::isPage) ?: return@withContext byArtist(name, browseId)
        starred(SeriesV3.songsOf(page).lastOrNull().orEmpty())
    }

    /** Counted by the liked song each star is of, so two copies of it are one before they are linked too. */
    private fun starred(songs: List<Song>): List<Song> = songs
        .mapNotNull { s -> AlbumAppearances.likedCopy(s)?.let { s to likeOf(it) } }
        .distinctBy { it.second }.map { it.first }
        .also { TrackLog.d("BitChord", "liked songs of a series page: ${it.size} likes among its ${songs.size} songs") }

    private fun byArtist(name: String, browseId: String?): List<Song> {
        val liked = LikedMusicCache.load(LikedMusicCache.lastProfile)?.songs.orEmpty()
        val device = OfflinePlaylists.playlists.value.firstOrNull { it.isLiked }?.songs.orEmpty()
        return oneOfEach(
            (liked + LocalLikes.liked.value.values + device).filter {
                isBy(it, name, browseId) && LikeState.overrides.value[it.videoId] != LikeStatus.INDIFFERENT
            }.distinctBy { it.videoId },
        )
    }
}
