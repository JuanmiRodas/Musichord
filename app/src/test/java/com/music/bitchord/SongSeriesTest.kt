package com.music.bitchord

import com.music.bitchord.data.catalog.CatalogSongs
import com.music.bitchord.data.catalog.SongSeries
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongSeriesTest {

    @Test
    fun `only a file of the library is looked up in recs`() {
        assertTrue(SongSeries.isLibraryRec("bc:103ff3b3-0e7e-4c60-a891-f926daa52c65"))
        assertTrue(SongSeries.isLibraryRec("103ff3b3-0e7e-4c60-a891-f926daa52c65"))
        assertFalse(SongSeries.isLibraryRec("y:6Gg49EhYx84"))
        assertFalse(SongSeries.isLibraryRec("ytm:6Gg49EhYx84"))
    }

    @Test
    fun `a YouTube Music song has the rec its page gives it`() {
        assertEquals("ytm:6Gg49EhYx84", SongSeries.pageRec("y:6Gg49EhYx84", "6Gg49EhYx84"))
        assertEquals("ytm:6Gg49EhYx84", SongSeries.pageRec("ytm:6Gg49EhYx84", "6Gg49EhYx84"))
        assertEquals("bc:abc", SongSeries.pageRec("bc:abc", "6Gg49EhYx84"))
    }

    @Test
    fun `a song remembers the series page that listed it`() {
        val song = Song(videoId = "6Gg49EhYx84", title = "Dreamers", artist = "ATEEZ", thumbnailUrl = null, fromAutoplay = false)
        CatalogSongs.put("ytm:6Gg49EhYx84", song, null, emptyList(), page = "anime/digimon")
        assertEquals("anime/digimon", CatalogSongs.pageOf("6Gg49EhYx84"))
        assertNull(CatalogSongs.pageOf("aaaaaaaaaaa"))
    }
}
