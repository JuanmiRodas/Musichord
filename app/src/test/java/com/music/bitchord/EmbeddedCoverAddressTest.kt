package com.music.bitchord

import com.music.bitchord.data.library.LibraryCovers
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.remote.RemoteArtworkStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedCoverAddressTest {

    private val file = "webdav:https://webdav.pcloud.com/Biblioteca/Serie/Recopilatories/2010%20-%20Best/01%20-%20Song%20%231.m4a"
    private val folder = "https://webdav.pcloud.com/Biblioteca/.bitchord-library/covers/img/e565055f851c2d78.jpg"

    @Test
    fun `the file and its folder's cover are both read back`() {
        val url = RemoteArtworkStore.embeddedUrlFor(file, folder)
        assertTrue(url.startsWith(RemoteArtworkStore.EMBEDDED))
        assertEquals(file, RemoteArtworkStore.embeddedId(url))
        assertEquals(folder, RemoteArtworkStore.embeddedFallback(url))
        assertEquals("asking for a size leaves it alone", url, url.artworkAt(544))
    }

    @Test
    fun `without a folder's cover there is only the file`() {
        val url = RemoteArtworkStore.embeddedUrlFor(file)
        assertEquals(file, RemoteArtworkStore.embeddedId(url))
        assertNull(RemoteArtworkStore.embeddedFallback(url))
        assertNull(RemoteArtworkStore.embeddedFallback(folder))
    }

    @Test
    fun `only the library's images count as a folder's cover`() {
        assertTrue(LibraryCovers.isCover(folder))
        assertFalse(LibraryCovers.isCover("https://yt3.googleusercontent.com/abc=w544-h544"))
        assertFalse(LibraryCovers.isCover(null))
    }
}
