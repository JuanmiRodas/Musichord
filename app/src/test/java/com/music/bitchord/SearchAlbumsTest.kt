package com.music.bitchord

import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.SearchAlbums
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: your albums in a search: each once, its artist's, marked as where it really is. */
class SearchAlbumsTest {

    private fun card(name: String, artist: String?, credits: Set<String> = setOfNotNull(artist), own: Boolean = true, id: String? = null) =
        SearchAlbums.Card(name, artist, credits, if (own) "own-$name" else null, id, id != null, "pCloud", null)

    private fun album(id: String, title: String, by: String) = BrowseItem(id, title, "Album • $by • 2021", "cover-$id", BrowseType.ALBUM)

    private fun song(id: String, artist: String) = Song(videoId = id, title = id, artist = artist, thumbnailUrl = null, albumName = "Record")

    @Test fun `an album is by who sings most of it, not by a guest`() {
        assertEquals("Singer", SearchAlbums.artistOf(listOf("Guest, Singer", "Singer", "Singer", "Another, Singer, Third")))
        assertEquals("Singer", SearchAlbums.artistOf(listOf("Guest, Singer", "Other & Singer", "Singer feat. Third")))
        assertEquals("A & B", SearchAlbums.artistOf(listOf("A & B", "A & B", "A & B, C")))
        assertNull(SearchAlbums.artistOf(listOf("One", "Two", "Three")))
        assertNull(SearchAlbums.artistOf(emptyList()))
    }

    @Test fun `a song with the album's artist as guest is on the album, wherever it is filed`() {
        val folders = mapOf("a" to "x", "b" to "x", "c" to "loose", "d" to "other")
        val releases = OwnLibrary.releasesOf(listOf(song("c", "Guest, Singer"), song("a", "Singer"), song("b", "Singer"), song("d", "Stranger"))) { folders[it.videoId] }
        assertEquals(setOf(setOf("a", "b", "c"), setOf("d")), releases.map { r -> r.map { it.videoId }.toSet() }.toSet())
    }

    @Test fun `an album of both is one row, marked as in both`() {
        val merged = SearchAlbums.merge(
            listOf(card("Record (Night Edition)", "Singer", id = "MPREb_1"), card("Record", "Guest", setOf("Guest", "Singer")), card("Record", "Stranger")),
            listOf(album("MPREb_2", "Record", "Singer"), album("MPREb_1", "Record (Night Edition)", "Singer"), album("MPREb_3", "Other", "Singer")),
        )
        assertEquals(listOf("MPREb_1", "MPREb_2", "own-Record"), merged.mine.map { it.browseId })
        assertEquals(setOf("MPREb_1", "MPREb_2"), merged.taken)
        assertEquals("${OwnLibrary.BOTH} Album • Singer • 2021", merged.mine[0].subtitle)
        assertEquals("${OwnLibrary.CLOUD} Stranger · pCloud", merged.mine[2].subtitle)
    }

    @Test fun `the cloud alone is only for what only you have`() {
        fun subtitle(c: SearchAlbums.Card) = SearchAlbums.merge(listOf(c), emptyList()).mine.single().subtitle
        assertEquals("${OwnLibrary.CLOUD} Singer · pCloud", subtitle(card("Record", "Singer")))
        assertEquals("${OwnLibrary.BOTH} Singer · pCloud + YouTube Music", subtitle(card("Record", "Singer", id = "MPREb_1")))
        assertEquals("Singer · YouTube Music", subtitle(card("Record", "Singer", own = false, id = "MPREb_1")))
    }

    @Test fun `a folder of loose songs is not the album's`() {
        assertFalse(OwnLibrary.folderNames("Club Record (DJ Mix)", listOf("Remixes")))
        assertTrue(OwnLibrary.folderNames("Record (Night Edition)", listOf("2021 - Record (Night Edition)")))
        assertTrue(OwnLibrary.folderNames("Record (Night Edition)", listOf("Record")))
    }
}
