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

    @Test fun `one artist written in two ways is one`() {
        assertEquals("Yusuke", SearchAlbums.artistOf(listOf("Yusuke", "Yusuke (遊助)")))
    }

    @Test fun `albums of one name by different artists stay apart`() {
        val folders = mapOf("a" to "One/Record", "b" to "One/Record", "c" to "Two/Record", "d" to "Two/Record")
        val releases = OwnLibrary.releasesOf(listOf(song("a", "Singer"), song("b", "Singer feat. Guest"), song("c", "Band"), song("d", "Band"))) { folders[it.videoId] }
        assertEquals(listOf(listOf("a", "b"), listOf("c", "d")), releases.map { r -> r.map { it.videoId } })
    }

    @Test fun `a compilation is one with its loose songs, and not its version in another language`() {
        val name = "Series Best Vocal Collection"
        val folders = mapOf("a" to "Series/2006 - $name", "b" to "Series/2006 - $name", "c" to "Series/Openings", "x" to "Series/Spanish/2007 - $name")
        val tracks = listOf(song("a", "One"), song("b", "Two"), song("c", "Three"), song("x", "Otra"))
        fun ids(linked: (String) -> String?) = OwnLibrary.compilationsNamed(name, tracks, { folders[it.videoId] }, linked).map { r -> r.map { it.videoId } }
        assertEquals(listOf(listOf("a", "b", "c"), listOf("x")), ids { if ("2006" in it) "rel1" else "rel2" })
        assertEquals(2, ids { "dir:$it" }.size)
        assertEquals(1, ids { "rel1" }.size)
        // All its songs in one folder, whoever sings each.
        assertEquals(1, OwnLibrary.compilationsNamed(name, tracks, { "Series/2006 - $name" }) { "rel1" }.size)
    }

    @Test fun `a folder of loose songs is not the album's`() {
        assertFalse(OwnLibrary.folderNames("Club Record (DJ Mix)", listOf("Remixes")))
        assertTrue(OwnLibrary.folderNames("Record (Night Edition)", listOf("2021 - Record (Night Edition)")))
        assertTrue(OwnLibrary.folderNames("Record (Night Edition)", listOf("Record")))
    }
}
