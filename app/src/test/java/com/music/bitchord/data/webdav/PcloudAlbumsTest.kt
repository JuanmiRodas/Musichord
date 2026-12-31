package com.music.bitchord.data.webdav

import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PcloudAlbumsTest {
    private fun song(id: String, title: String, length: String?, artist: String = "A Band", album: String? = null) =
        Song(videoId = id, title = title, artist = artist, thumbnailUrl = null, durationText = length, albumName = album)

    private val onAlbum = song("abcdefghijk", "Tick Tock", "3:36")

    @Test fun `a file of another length is another recording`() {
        assertFalse(PcloudAlbums.isTake(song("webdav:x/a.mp3", "Tick - Tock", "2:45"), onAlbum))
        assertTrue(PcloudAlbums.isTake(song("webdav:x/a.mp3", "Tick - Tock", "3:37"), onAlbum))
        assertTrue(PcloudAlbums.isTake(song("webdav:x/a.mp3", "Tick - Tock", null), onAlbum))
    }

    @Test fun `a video keeps its own length`() {
        assertTrue(PcloudAlbums.isTake(song("ABCDEFGHIJK", "Tick Tock", "4:20"), onAlbum))
    }

    @Test fun `a demo or another artist is not on the album`() {
        assertFalse(PcloudAlbums.isTake(song("webdav:x/a.mp3", "Tick Tock (Maqueta)", "3:36"), onAlbum))
        assertFalse(PcloudAlbums.isTake(song("webdav:x/a.mp3", "Tick Tock", "3:36", artist = "Someone Else"), onAlbum))
    }

    @Test fun `the page is called as its songs say`() {
        assertEquals("B", PcloudAlbums.nameOn(listOf(song("1", "a", null, album = "A"), song("2", "b", null, album = "B"), song("3", "c", null, album = "B "))))
        assertNull(PcloudAlbums.nameOn(listOf(song("1", "a", null), song("2", "b", null, album = " "))))
    }
}
