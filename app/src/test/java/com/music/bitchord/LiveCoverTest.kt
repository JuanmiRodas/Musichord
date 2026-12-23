package com.music.bitchord

import com.music.bitchord.data.library.LibraryCovers
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCoverTest {

    @Test
    fun concertFolders() {
        assertTrue(LibraryCovers.isLive("Yuki Kajiura/Lives/2025-12-20 - Yuki Kajiura LIVE vol.21"))
        assertTrue(LibraryCovers.isLive("Yuki Kajiura/Lives/2025 - LIVE/Disc 2"))
    }

    @Test
    fun albumsNamedAfterLivesAreNot() {
        assertFalse(LibraryCovers.isLive("Garnet Crow/Albums/2004 - Lives"))
        assertFalse(LibraryCovers.isLive("Garnet Crow/Albums/Lives"))
        assertFalse(LibraryCovers.isLive("Someone/Singles/2001 - Live and let live"))
    }
}
