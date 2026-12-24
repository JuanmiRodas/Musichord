package com.music.bitchord

import com.music.bitchord.data.SearchAlbums
import com.music.bitchord.data.TypedSearch
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.JapaneseReading
import com.music.bitchord.data.webdav.TypedQuery
import com.music.bitchord.data.webdav.TypedText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** BitChord Audio: what of yours is listed while its name is being typed. */
class TypedSearchTest {

    @Before fun readings() { assertNotNull(JapaneseReading.tokenizerNow()) }

    private fun rank(typed: String, name: String, artist: String = "") = TypedQuery(typed).rank(TypedText.of(name, artist))

    @Test fun `the start of a name first, then a word of it, then anywhere`() {
        assertEquals(0, rank("nostalgia", "Nostalgia"))
        assertEquals(1, rank("nost", "Nostalgia"))
        assertEquals(2, rank("nost", "Future Nostalgia"))
        assertEquals(4, rank("stalg", "Nostalgia"))
        assertEquals(5, rank("dua nost", "Future Nostalgia", "Dua Lipa"))
        assertNull(rank("nostalgia", "Levitating", "Dua Lipa"))
        assertNull(rank("", "Levitating"))
    }

    @Test fun `accents and case don't matter`() {
        assertEquals(0, rank("así", "Asi"))
        assertEquals(1, rank("cancion de", "Canción de amor"))
    }

    @Test fun `a Japanese name by how it sounds, letter by letter`() {
        for (typed in listOf("aka", "akats", "akatsu", "akatsuki", "akatsuki no", "akatsuki no k", "akatsuki no kuruma")) {
            assertNotNull(typed, rank(typed, "暁の車", "FictionJunction YUUKA"))
        }
        for (typed in listOf("hana", "hana no", "hana no u", "hana no ut", "hana no uta")) assertNotNull(typed, rank(typed, "花の唄", "Aimer"))
        assertNull(rank("nostalgia", "暁の車"))
    }

    @Test fun `a Latin name typed in Japanese`() {
        assertNotNull(rank("暁の車", "Akatsuki no Kuruma"))
        assertNotNull(rank("暁の車", "暁の車"))
        assertNull(rank("暁の車", "Nostalgia"))
    }

    @Test fun `the database is asked with as many values as it has places for`() {
        for (typed in listOf("nost", "dua nost", "akats", "no", "wa no", "暁の車", "暁 車", "a", "ha")) {
            val sql = TypedQuery(typed).sql()
            assertEquals(typed, sql.where.count { it == '?' }, sql.whereArgs.size)
            assertEquals(typed, sql.rank.count { it == '?' }, sql.rankArgs.size)
        }
    }

    private fun song(id: String, title: String, artist: String) = Song(videoId = id, title = title, artist = artist, thumbnailUrl = null)

    @Test fun `yours first, and YouTube Music's only when it isn't there already`() {
        val mine = TypedSearch.Found(
            "nostalgia", listOf(song("liked", "Nostalgia", "Singer")),
            listOf(BrowseItem("local:one", "Singer", "Artist", null, BrowseType.ARTIST)),
            listOf(SearchAlbums.Card("Record", "Singer", setOf("Singer"), "own", null, false, "pCloud", null)),
            listOf(song("file", "Nostalgia Two", "Singer")),
        )
        val series = listOf(SearchResult.Browse(BrowseItem("series:anime/x", "X", "", null, BrowseType.ARTIST)))
        val theirs = listOf(
            SearchResult.Browse(BrowseItem("UC1", "Singer", "Artist", "photo", BrowseType.ARTIST)),
            SearchResult.Track(song("liked", "Nostalgia", "Singer")), SearchResult.Track(song("other", "Another", "Somebody")),
            SearchResult.Browse(BrowseItem("MPREb_1", "Record", "Album • Singer", "c", BrowseType.ALBUM)),
        )
        val ids = TypedSearch.rows(mine, series, theirs).map { (it as? SearchResult.Track)?.song?.videoId ?: (it as SearchResult.Browse).item.browseId }
        assertEquals(listOf("liked", "series:anime/x", "UC1", "MPREb_1", "file", "other"), ids)
        assertTrue(TypedSearch.rows(null, series, theirs).size == 5)
    }
}
