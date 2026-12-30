package com.music.bitchord

import com.music.bitchord.data.covers.LibraryCoverLoad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryCoverLoadTest {
    private val cover = "https://webdav.pcloud.com/Biblioteca/.bitchord-library/covers/img/ab12.jpg"
    private val google = "https://lh3.googleusercontent.com/xyz=w544-h544-l90-rj"

    @Test
    fun coverGoesFirstAndKeepsTheOldAddress() {
        val both = LibraryCoverLoad.join(cover, google)!!
        assertEquals(cover to google, LibraryCoverLoad.split(both))
    }

    @Test
    fun oneAloneIsItself() {
        assertEquals(google, LibraryCoverLoad.join(null, google))
        assertEquals(cover, LibraryCoverLoad.join(cover, null))
        assertEquals(cover, LibraryCoverLoad.join(cover, cover))
        assertNull(LibraryCoverLoad.join(null, null))
        assertEquals(cover to null, LibraryCoverLoad.split(cover))
    }

    @Test
    fun smallCopyIsBesideTheLargeOne() {
        val small = "https://webdav.pcloud.com/Biblioteca/.bitchord-library/covers/img/480/ab12.jpg"
        assertEquals(small, LibraryCoverLoad.smallOf(cover))
        assertNull(LibraryCoverLoad.smallOf(small))
        assertNull(LibraryCoverLoad.smallOf(google))
    }

    @Test
    fun rowsAndCardsTakeTheSmallOne() {
        assertTrue(LibraryCoverLoad.isLittle(156, 156))
        assertTrue(LibraryCoverLoad.isLittle(498, 498))
        assertFalse(LibraryCoverLoad.isLittle(544, 544))
        assertFalse(LibraryCoverLoad.isLittle(null, 156))
    }

    @Test
    fun `a song's cover in the library gives way to the picture inside its file`() {
        val inside = com.music.bitchord.data.remote.RemoteArtworkStore.embeddedUrlFor("webdav:https://webdav.pcloud.com/Biblioteca/A/01%20%231.m4a")
        val both = LibraryCoverLoad.join(cover, inside)!!
        assertEquals(cover to inside, LibraryCoverLoad.split(both))
    }
}
