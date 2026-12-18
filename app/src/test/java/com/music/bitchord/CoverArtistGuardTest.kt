package com.music.bitchord

import com.music.bitchord.data.library.LibraryLinks
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverArtistGuardTest {

    @Test
    fun `detects cover by a different artist`() {
        assertTrue(LibraryLinks.isOtherArtist("Ellegarden", "Silver Storm"))
        assertTrue(LibraryLinks.isOtherArtist("ZARD", "SARD UNDERGROUND"))
    }

    @Test
    fun `treats same artist or blank artist as not another artist`() {
        assertFalse(LibraryLinks.isOtherArtist("Ellegarden", "ELLEGARDEN"))
        assertFalse(LibraryLinks.isOtherArtist("Aitana", "Aitana, Fangoria"))
        assertFalse(LibraryLinks.isOtherArtist("Ellegarden", ""))
        assertFalse(LibraryLinks.isOtherArtist("Ellegarden", null))
        assertFalse(LibraryLinks.isOtherArtist("", "Silver Storm"))
    }
}
