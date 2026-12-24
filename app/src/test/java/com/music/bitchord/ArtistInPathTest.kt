package com.music.bitchord

import com.music.bitchord.data.library.LibraryLinks
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: another place of a recording counts when its path names the artist, surname first or last. */
class ArtistInPathTest {
    @Test fun `the artist is found in either order of names`() {
        assertTrue(LibraryLinks.artistInPath("Suga Shikao", "Shikao Suga/Hit Chart (Clover Version) - Shikao Suga - 2007.m4a"))
        assertTrue(LibraryLinks.artistInPath("Shikao Suga", "Suga Shikao/1997 - Clover/06 - Hittochaato (ヒットチャート) - Suga Shikao - Clover - 1997.mp3"))
        assertTrue(LibraryLinks.artistInPath("Mai Kuraki (倉木麻衣)", "Best/02 - Secret of my heart - Kuraki Mai - Best - 2014.mp3"))
    }

    @Test fun `a cover filed elsewhere is still left out`() {
        assertFalse(LibraryLinks.artistInPath("ZARD", "SAD UNDERGROUND/01 - My Friend - SAD UNDERGROUND.m4a"))
        assertFalse(LibraryLinks.artistInPath("Mai Kuraki", "Covers/01 - Secret of my Heart - Manami Nishida.m4a"))
        assertFalse(LibraryLinks.artistInPath("Suga Shikao", "Shikao Tanaka/01 - Song - Shikao Tanaka.m4a"))
    }
}
