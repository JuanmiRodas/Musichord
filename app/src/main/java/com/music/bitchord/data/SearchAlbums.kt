package com.music.bitchord.data

import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher

/**
 * BitChord Audio: your albums among the search's — whose each is, where it is (only in pCloud, or
 * on YouTube Music too), and one row for an album that both have.
 */
object SearchAlbums {

    /** An album of yours that a search found. */
    data class Card(
        val name: String,
        /** Who the album is by; null when it is nobody's more than the others' ("Varios artistas"). */
        val artist: String?,
        /** Everyone credited on a song of it. */
        val credits: Set<String>,
        /** The page of your own files of it, when there are some. */
        val ownId: String?,
        /** Its album on YouTube Music, when it is known. */
        val youTubeId: String?,
        val onYouTube: Boolean,
        /** Where your files are. */
        val source: String?,
        val cover: String?,
    ) {
        fun row(): BrowseItem? {
            val by = artist ?: OwnLibrary.VARIOUS
            return BrowseItem(
                browseId = ownId ?: youTubeId ?: return null,
                title = name,
                subtitle = when {
                    ownId == null -> "$by · $YOUTUBE_MUSIC"
                    onYouTube && source != YOUTUBE_MUSIC -> "${OwnLibrary.BOTH} $by · $source + $YOUTUBE_MUSIC"
                    onYouTube -> "${OwnLibrary.BOTH} $by · $YOUTUBE_MUSIC"
                    else -> "${OwnLibrary.CLOUD} $by · $source"
                },
                thumbnailUrl = cover,
                type = BrowseType.ALBUM,
            )
        }
    }

    const val YOUTUBE_MUSIC = "YouTube Music"

    /**
     * Who an album with [credits] (one for each song) is by: the credit most of its songs have, else
     * the name on more than half of them — not the guest of whichever song comes first. Null when
     * there is none.
     */
    fun artistOf(credits: List<String>): String? {
        val named = credits.map { it.trim() }.filter { it.isNotEmpty() }
        if (named.isEmpty()) return null
        fun <T> most(all: List<T>) = all.groupingBy { it }.eachCount().maxByOrNull { it.value }!!
        most(named.map(OwnFileMatcher::key)).let { (key, n) -> if (n * 2 > named.size) return named.first { OwnFileMatcher.key(it) == key } }
        val names = named.map { OwnLibrary.namesIn(it).distinctBy(OwnFileMatcher::key) }
        val count = names.flatten().groupingBy(OwnFileMatcher::key).eachCount()
        val first = names.mapNotNull { it.firstOrNull() }.groupingBy(OwnFileMatcher::key).eachCount()
        val key = count.filter { it.value * 2 > named.size }.keys.maxWithOrNull(compareBy({ count[it] }, { first[it] ?: 0 }))
        if (key != null) return names.flatten().first { OwnFileMatcher.key(it) == key }
        // One artist written in several ways ("Yusuke", "Yusuke (遊助)").
        val leads = names.mapNotNull { it.firstOrNull() }
        return leads.distinctBy(OwnFileMatcher::key).take(MANY).firstOrNull { a -> leads.count { OwnLibrary.samePerson(a, it) } * 2 > named.size }
    }

    /** Among more names than these, no one's is on most of the songs. */
    private const val MANY = 12

    /** The rows of a search: [mine] first, and what is left of YouTube Music's [theirs]. */
    class Merged(val mine: List<BrowseItem>, val taken: Set<String>)

    /**
     * [mine] with the albums YouTube Music's answer ([theirs]) has too as its own rows, marked as in
     * both places when you have files of them: each album once, and it opens the whole of it. The
     * ids of [theirs] used are in [Merged.taken].
     */
    fun merge(mine: List<Card>, theirs: List<BrowseItem>): Merged {
        val taken = LinkedHashSet<String>()
        val rows = mine.mapNotNull { card ->
            val left = theirs.filter { it.type == BrowseType.ALBUM && it.browseId !in taken }
            val same = left.firstOrNull { it.browseId == card.youTubeId } ?: left.firstOrNull { sameRelease(card, it) }
            if (same == null) return@mapNotNull card.row()
            taken += same.browseId
            if (card.ownId == null) same
            else same.copy(subtitle = "${OwnLibrary.BOTH} ${same.subtitle}".trim(), thumbnailUrl = same.thumbnailUrl ?: card.cover)
        }
        return Merged(rows.distinctBy { it.browseId }, taken)
    }

    /** The same edition (or the same name in the other script), by somebody credited on yours. */
    private fun sameRelease(card: Card, theirs: BrowseItem): Boolean {
        val named = OwnFileMatcher.key(card.name).let { it.isNotEmpty() && it == OwnFileMatcher.key(theirs.title) } ||
            (OwnFileMatcher.hasCjk(card.name) != OwnFileMatcher.hasCjk(theirs.title) && OwnLibrary.sameAlbum(card.name, theirs.title))
        if (!named) return false
        val by = theirs.subtitle.split(BULLET).flatMap(OwnLibrary::namesIn)
        // Various artists on both sides: the name is all there is to go by.
        return (card.artist == null && card.credits.size > 3) || by.any { a -> card.credits.any { OwnLibrary.samePerson(a, it) } }
    }

    private val BULLET = Regex("""\s*[•·]\s*""")

    /** The songs of an album name as [OwnLibrary] knows them, as a card. */
    internal fun creditsOf(songs: List<Song>): Set<String> = songs.flatMapTo(LinkedHashSet()) { OwnLibrary.namesIn(it.artist) }
}
