package com.music.bitchord

import com.music.bitchord.data.covers.OfflineCovers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class OfflineCoversKeyTest {

    /** The mark that skips the kept copy changes what is loaded, not which picture it is. */
    @Test
    fun `the picker's address is the same picture`() {
        for (url in listOf(
            "https://yt3.googleusercontent.com/abc=w1200-h1200-l90-rj",
            "https://is1-ssl.mzstatic.com/image/thumb/x/1200x1200bb.jpg",
        )) {
            assertNotEquals(url, OfflineCovers.real(url))
            assertEquals(OfflineCovers.key(url), OfflineCovers.key(OfflineCovers.real(url)))
            assertEquals(OfflineCovers.real(url), OfflineCovers.real(OfflineCovers.real(url)))
        }
        assertEquals("file:///a.jpg", OfflineCovers.real("file:///a.jpg"))
    }
}
