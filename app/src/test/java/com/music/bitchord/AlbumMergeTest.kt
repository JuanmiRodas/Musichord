package com.music.bitchord

import com.music.bitchord.data.AlbumAppearances.Album
import com.music.bitchord.data.AlbumMerge
import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumMergeTest {

    private fun yt(name: String, id: String, type: String? = null, date: String? = null) =
        Album(name, "MPREb_$id", "YouTube Music", null, type, date)

    private fun own(name: String) = Album(name, "local:group:album:webdav:$name", "pCloud")

    private fun names(title: String, vararg albums: Album) = AlbumMerge.merge(title, albums.toList()).map { it.name }

    @Test
    fun `a song's single and its album are both listed, oldest first`() {
        assertEquals(
            listOf("Darenimo Iwanai", "BADモード"),
            names(
                "誰にも言わない - Darenimo Iwanai",
                yt("BADモード", "b", "album", "2022"),
                yt("Darenimo Iwanai", "a", "single", "2020"),
                own("BAD Mode (BADモード)"),
                own("Darenimo Iwanai"),
            ),
        )
    }

    @Test
    fun `a single and the album of its name are two releases`() {
        assertEquals(2, names("First Love", yt("First Love", "s", "single", "1999"), yt("First Love", "a", "album", "1999")).size)
        // Nothing says which of the two the second is: both stay.
        assertEquals(2, names("First Love", yt("First Love", "s", "single", "1999"), yt("First Love", "a")).size)
    }

    @Test
    fun `the same release from several places is one, with what each knew`() {
        val one = AlbumMerge.merge(
            "Automatic",
            listOf(
                Album("First Love", null, "pCloud", "cover"),
                yt("First Love", "a", "album", "1999-03-10"),
                yt("First Love", "again"),
            ),
        ).single()
        assertEquals("MPREb_a", one.browseId)
        assertEquals("cover", one.cover)
        assertEquals("album", one.type)
        assertEquals("1999-03-10", one.date)
    }

    @Test
    fun `different albums stay apart, live and best-of included`() {
        val all = arrayOf(
            yt("DEEP RIVER", "1", "album", "2002"),
            yt("Utada Hikaru Single Collection Vol.1", "2", "compilation", "2004"),
            own("Utada Hikaru Single Collection Vol.2"),
            own("DEEP RIVER Live"),
        )
        assertEquals(4, names("traveling", *all).size)
    }

    @Test
    fun `brackets that aren't the name in another script join nothing`() {
        assertEquals(2, names("x", own("Bleach Best Tunes (Disc 1)"), own("Naruto Best Hit (Disc 1)")).size)
    }

    @Test
    fun `an album of yours opens as the Mac lists it, not as the album its files say`() {
        val one = AlbumMerge.merge(
            "Can You Keep A Secret?",
            listOf(Album("distance", "dir:Artist/2001 - distance", "pCloud", null, "album", "2001"), own("distance")),
        ).single()
        assertEquals("dir:Artist/2001 - distance", one.browseId)
    }

    @Test
    fun `the folder most songs of an album are in may be a single's`() {
        val releases = com.music.bitchord.data.library.Releases
        val single = List(4) { "Artist/Singles/2000 - Wait & See" }
        assertEquals(false, releases.isOf("Wait & See", "distance", single + "Artist/2001 - distance"))
        assertEquals(true, releases.isOf("distance", "distance", single + "Artist/2001 - distance"))
        // All in one folder: it is that album, however each names it.
        assertEquals(true, releases.isOf("初恋", "Hatsukoi (Deluxe)", single))
    }
}
