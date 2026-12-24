package com.music.bitchord.data

import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher
import kotlinx.coroutines.delay

/**
 * BitChord Audio: a song looked for where its artist has it on YouTube Music, for when the songs
 * search doesn't give it: it leaves out songs that are there, on their releases (ZARD's 眠り,
 * B'z's 衝動), and now and then says there are none at all.
 *
 * The releases of the song's name or its album's first, then every other one of the artist's page.
 * Slow (a release at a time), so only for the night's look ([LikeLinker]), which forgets it when done.
 */
internal object YouTubeCatalogue {

    private const val PAUSE_MS = 1_500L
    private const val MOST_RELEASES = 80

    /** Release id → its tracks; artist page → its releases. Kept while the look lasts. */
    private val tracks = HashMap<String, List<Song>>()
    private val releases = HashMap<String, List<Pair<String, String>>>()
    private val pages = HashMap<String, String?>()

    fun forget() {
        tracks.clear()
        releases.clear()
        pages.clear()
    }

    /** [pick]'s choice among the tracks of the releases [song] may be on, or null. */
    suspend fun find(song: Song, pick: (List<Song>) -> Song?): Song? {
        val names = OwnFileMatcher.allKeys(song.title) + OwnFileMatcher.allKeys(song.albumName.orEmpty())
        fun likely(title: String) = OwnFileMatcher.allKeys(title).any { it in names }
        val seen = HashSet<String>()
        suspend fun among(ids: List<String>): Song? {
            // A release lists a song's music video in its place when it has one: the song YouTube pairs with it.
            for (id in ids) if (seen.add(id)) pick(tracksOf(id))?.let { YtMusicRepository.songReleaseOf(it) ?: it }
                ?.takeUnless(com.music.bitchord.data.library.LikesImport::takenAway)?.let { return it }
            return null
        }

        val searched = search("${song.title} ${song.artist}", SearchFilter.ALBUMS)
            .mapNotNull { (it as? SearchResult.Browse)?.item }
            .filter { it.browseId.startsWith("MPREb") && likely(it.title) && it.subtitle.split(" • ").any { s -> LocalLikes.credits(song.artist, s) } }
            .map { it.browseId }
        among(searched.take(4))?.let { return it }

        val page = pageOf(song.artist) ?: return null
        val all = releasesOf(page)
        among(all.filter { likely(it.second) }.map { it.first })?.let { return it }
        return among(all.map { it.first }.take(MOST_RELEASES))
    }

    /** A search asked again when it comes back with nothing: the same one often has rows a moment later. */
    suspend fun search(query: String, filter: SearchFilter): List<SearchResult> {
        repeat(3) { n ->
            if (n > 0) delay(PAUSE_MS)
            YtMusicRepository.search(query, filter).getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return emptyList()
    }

    /** The page of [artist]: the one your liked songs of theirs lead to, else the one of that very name. */
    private suspend fun pageOf(artist: String): String? {
        val key = OwnFileMatcher.key(artist)
        if (key in pages) return pages[key]
        val found = LikedMusicCache.byId().values.asSequence()
            .filter { LocalLikes.isYouTubeId(it.videoId) && !it.isVideo && OwnFileMatcher.sameArtist(artist, it.artist) }
            .take(2).toList()
            .firstNotNullOfOrNull { s ->
                val there = s.takeIf { it.artistId != null || it.artists.isNotEmpty() } ?: YtMusicRepository.trackLinks(s.videoId).getOrNull()
                there?.artists?.firstOrNull { it.browseId != null && OwnFileMatcher.sameArtist(artist, it.name) }?.browseId ?: there?.artistId
            }
            ?: artist.split('(', ')', '（', '）', ',', '&').map { it.trim() }.filter { it.isNotEmpty() }.take(3)
                .firstNotNullOfOrNull { YtMusicRepository.findArtistPageId(it).getOrNull() }
        pages[key] = found
        return found
    }

    /** The albums and singles of an artist's page: id and name. */
    private suspend fun releasesOf(page: String): List<Pair<String, String>> {
        releases[page]?.let { return it }
        val shelves = YtMusicRepository.artistPage(page).getOrNull()?.sections.orEmpty()
        val own = listOf(ArtistReleases.albumShelf(shelves), ArtistReleases.singleShelf(shelves)).mapNotNull(shelves::getOrNull)
        val out = own.flatMap { it.items }.mapNotNull { i -> i.browseId?.takeIf { it.startsWith("MPREb") }?.let { it to i.title } }.distinctBy { it.first }
        TrackLog.d("BitChord", "likes: artist page $page has ${out.size} releases")
        if (out.isNotEmpty()) releases[page] = out
        return out
    }

    private suspend fun tracksOf(release: String): List<Song> {
        tracks[release]?.let { return it }
        delay(PAUSE_MS)
        val found = YtMusicRepository.browseSongs(release).getOrNull()?.songs.orEmpty().filterNot { it.isVideo }
        if (found.isNotEmpty()) tracks[release] = found
        return found
    }
}
