package com.music.bitchord

import com.music.bitchord.data.ArtistReleases
import com.music.bitchord.data.ArtistReleases.Facts
import com.music.bitchord.data.ArtistReleases.Place
import com.music.bitchord.data.library.LibraryNames
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: which releases an artist's page shows, where, and each once. */
class ArtistReleasesTest {

    @Test fun `under a fifth of the whole release is not the artist's`() {
        assertEquals(Place.APPEARS, ArtistReleases.place(Facts(total = 21, theirs = 4)))
        assertEquals(Place.ALBUM, ArtistReleases.place(Facts(total = 20, theirs = 4)))
        // Nothing but the files at hand, and all theirs.
        assertEquals(Place.ALBUM, ArtistReleases.place(Facts(total = null, theirs = 1)))
        // Their own album, of which only a song is here.
        assertEquals(Place.ALBUM, ArtistReleases.place(Facts(total = 14, theirs = 1, credited = true)))
        // Counted song by song, whatever its credit says.
        assertEquals(Place.APPEARS, ArtistReleases.place(Facts(total = 14, theirs = 1, credited = true, counted = true)))
    }

    @Test fun `a compilation is theirs only when half of it is`() {
        assertEquals(Place.APPEARS, ArtistReleases.place(Facts(total = 15, theirs = 3, credited = false, type = "compilation")))
        assertEquals(Place.ALBUM, ArtistReleases.place(Facts(total = 10, theirs = 5, credited = false, type = "compilation")))
    }

    @Test fun `a single is a single unless it has an album's songs`() {
        assertEquals(Place.SINGLE, ArtistReleases.place(Facts(total = 6, theirs = 6, type = "single", songs = 3)))
        assertEquals(Place.SINGLE, ArtistReleases.place(Facts(total = null, theirs = 2, asSingle = true)))
        assertEquals(Place.ALBUM, ArtistReleases.place(Facts(total = 9, theirs = 9, type = "single", songs = 9)))
        assertEquals(Place.ALBUM, ArtistReleases.place(Facts(total = 3, theirs = 3, type = "album")))
        // One file of an album whose list isn't known is no single.
        assertEquals(Place.ALBUM, ArtistReleases.place(Facts(total = 1, theirs = 1)))
        assertEquals(Place.SINGLE, ArtistReleases.place(Facts(total = 2, theirs = 1, whole = true)))
        assertTrue(ArtistReleases.namedSingle("One x Show SPECIAL SINGLE"))
        assertFalse(ArtistReleases.namedSingle("SINGLE COLLECTION VOL.2"))
        assertEquals(1, ArtistReleases.differentSongs(listOf("One", "One (Instrumental)", "One - Club Mix")))
        assertEquals(2, ArtistReleases.differentSongs(listOf("(One)", "(Two)")))
    }

    private fun card(id: String, title: String, subtitle: String) = ShelfItem(title, subtitle, null, null, id)
    private fun shelves(albums: List<ShelfItem>, singles: List<ShelfItem>) = listOf(HomeShelf("\u00c1lbumes", albums), HomeShelf("Singles y EP", singles))

    @Test fun `one release listed as an album and as a single is shown once`() {
        val lists = mapOf("a" to (9 to 9), "s" to (9 to 9), "x" to (12 to 12), "t" to (3 to 1), "e" to (4 to 4), "f" to (4 to 4))
        val page = shelves(
            listOf(card("a", "The Band", "\u00c1lbum \u2022 2019"), card("x", "Title", "\u00c1lbum \u2022 2001"), card("e", "Four", "\u00c1lbum \u2022 2003")),
            listOf(card("s", "The Band", "Single \u2022 2019"), card("t", "Title", "Single \u2022 2001"), card("f", "Four", "EP \u2022 2003")),
        )
        val out = ArtistReleases.once(page, "\u00c1lbum") { lists[it] }
        assertEquals(listOf("a", "x"), out[0].items.map { it.browseId })
        assertEquals(listOf("t", "f"), out[1].items.map { it.browseId })
        // Not known yet: nothing is taken away.
        assertEquals(page, ArtistReleases.once(page, "\u00c1lbum") { null })
        // Another year is another release.
        assertTrue(ArtistReleases.twins(shelves(listOf(card("a", "The Band", "\u00c1lbum \u2022 2019")), listOf(card("s", "The Band", "Single \u2022 2004")))).isEmpty())
    }

    @Test fun `an album sold as a single goes among the albums`() {
        val page = shelves(listOf(card("a", "Other", "\u00c1lbum \u2022 2010")), listOf(card("s", "The Band", "Single \u2022 2019")))
        val out = ArtistReleases.once(page, "\u00c1lbum") { if (it == "s") 9 to 9 else null }
        assertEquals(1, out.size)
        assertEquals(listOf("\u00c1lbum \u2022 2010", "\u00c1lbum \u2022 2019"), out[0].items.map { it.subtitle })
    }

    @Test fun `a series' openings are no album`() {
        val path = "Show/Singles/Show OP1 Single - First Song/01 - First Song - Band - Show OP1 Single - First Song - 2000.mp3"
        assertTrue(LibraryNames.isRoleAlbum("Show Openings", path))
        assertTrue(LibraryNames.isRoleAlbum("Show Pel\u00edculas", path))
        assertFalse(LibraryNames.isRoleAlbum("Happy Endings", path))
        assertFalse(LibraryNames.isRoleAlbum("Show", path))
        assertFalse(LibraryNames.isRoleAlbum(null, path))
        assertEquals("First Song", LibraryNames.releaseOf(path))
        assertEquals("Last Song", LibraryNames.releaseOf("Show/Singles/Final Act - Single - OP 1 - Last Song/01 - Last Song - Band - Final Act - Single - OP 1 - Last Song - 2009.mp3"))
        assertEquals("TAO", LibraryNames.releaseOf("Game/07 - Game Two/2005 - TAO - Band/01 - TAO - Band - TAO - 2005.mp3"))
        assertEquals("Chain", LibraryNames.releaseOf("Anime/Show/Show - OP01 - Chain - Band - Chain - 2006.m4a", "Show Openings"))
        assertNull(LibraryNames.releaseOf("Show/Endings/01 - Mine - Band - Show Endings - 2000.mp3", "Show Endings"))
    }

    @Test fun `a file tagged with them takes the album of its folder`() {
        fun file(path: String, album: String) = Song(
            videoId = "webdav:https://ewebdav.pcloud.com/Biblioteca/" + path.replace(" ", "%20"), title = "x", artist = "Band", thumbnailUrl = null, albumName = album,
        )
        val folder = "Show/Singles/Show OP1 Single - First Song/"
        val one = file(folder + "01 - First Song - Band.mp3", "Show Openings")
        val two = file(folder + "02 - Other - Band.mp3", "First song")
        val loose = file("Show/Openings/02 - Third - Band - Show Openings - 2004.mp3", "Show Openings")
        val game = file("Band/TAO - Band - TAO.mp3", "Show Openings")
        val out = LibraryNames.realAlbums(listOf(one, two, loose, game))
        assertEquals(mapOf(one.videoId to "First song", loose.videoId to null, game.videoId to "TAO"), out)
    }

    @Test fun `songs of yours complete an album, never a single of the same name`() {
        assertFalse(ArtistReleases.completes(shown = 2, both = 0, more = 7, single = true))
        assertFalse(ArtistReleases.completes(shown = 10, both = 0, more = 7, single = false))
        assertTrue(ArtistReleases.completes(shown = 8, both = 8, more = 4, single = false))
        assertTrue(ArtistReleases.completes(shown = 0, both = 0, more = 5, single = false))
        assertTrue(ArtistReleases.saysSingle("The Band \u2022 Single \u2022 2019"))
        assertFalse(ArtistReleases.saysSingle("Single Band \u2022 \u00c1lbum \u2022 2019"))
    }

    @Test fun `an advance single and its album stay two cards`() {
        val page = shelves(listOf(card("a", "The Band", "\u00c1lbum \u2022 2019")), listOf(card("s", "The Band", "Single \u2022 2019")))
        assertEquals(page, ArtistReleases.once(page, "\u00c1lbum") { if (it == "a") 10 to 10 else 2 to 2 })
    }

    @Test fun `the links' album goes first, and an empty one is none`() {
        fun file(path: String, album: String?) = Song(
            videoId = "webdav:https://ewebdav.pcloud.com/Biblioteca/" + path.replace(" ", "%20"), title = "x", artist = "Band", thumbnailUrl = null, albumName = album,
        )
        val dub = file("Show/Dubs/01 - One - Band.mp3", "Songs in Spanish")
        val untold = file("Show/Dubs/02 - Two - Band.mp3", "Songs in Spanish")
        val told = file("Show/Openings/01 - Three - Band.mp3", "Show Openings")
        val official = mapOf(
            com.music.bitchord.data.webdav.WebDavConfig.pathKey(dub.videoId) to ("Band" to ""),
            com.music.bitchord.data.webdav.WebDavConfig.pathKey(told.videoId) to ("Band" to "Three"),
        )
        assertEquals(
            mapOf(dub.videoId to null, told.videoId to "Three"),
            LibraryNames.realAlbums(listOf(dub, untold, told), official),
        )
    }

    @Test fun `a loose file in an artist's folder has no album of the artist's name`() {
        fun url(path: String) = "https://ewebdav.pcloud.com/Biblioteca/" + path.replace(" ", "%20")
        val repo = com.music.bitchord.data.webdav.WebDavRepository
        assertEquals(null, repo.albumFolderOf(url("The Band/Four - The Band.m4a")))
        assertEquals("First", repo.albumFolderOf(url("The Band/First/01 - Four - The Band.m4a")))
        assertEquals("Mixes", repo.albumFolderOf("https://ewebdav.pcloud.com/Elsewhere/Mixes/Four.m4a"))
    }
}
