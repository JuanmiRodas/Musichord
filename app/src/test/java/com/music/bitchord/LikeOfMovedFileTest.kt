package com.music.bitchord

import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.model.Song
import java.net.URLEncoder
import java.text.Normalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: a like only leaves its file when the file is really gone, and never for another version. */
class LikeOfMovedFileTest {
    private fun id(path: String, form: Normalizer.Form) =
        "webdav:https://host/" + path.split('/').joinToString("/") { URLEncoder.encode(Normalizer.normalize(it, form), "UTF-8").replace("+", "%20") }

    private fun song(title: String, length: String) =
        Song(videoId = title, title = title, artist = "Psychic Lover", thumbnailUrl = null, durationText = length)

    @Test fun `one file is one address however its accents are written`() {
        val path = "Anime/Serie/OP12 - Canción - サイキックラバー.mp3"
        val composed = id(path, Normalizer.Form.NFC)
        val apart = id(path, Normalizer.Form.NFD)
        assertNotEquals(composed, apart)
        assertEquals(LocalLikes.address(composed), LocalLikes.address(apart))
        assertNotEquals(LocalLikes.address(composed), LocalLikes.address(id("Otros/" + path, Normalizer.Form.NFC)))
        assertEquals("webdav:https://host/a+b.mp3", LocalLikes.address("webdav:https://host/a+b.mp3"))
    }

    @Test fun `only an un-like as late as the like keeps it off a file`() {
        assertTrue(LocalLikes.likedAfter(200L, 100L, null))
        assertFalse(LocalLikes.likedAfter(200L, 100L, 300L))
        assertFalse(LocalLikes.likedAfter(200L, Long.MAX_VALUE))
        assertFalse(LocalLikes.likedAfter(200L, 0L))
        assertFalse(LocalLikes.likedAfter(0L, 100L))
    }

    @Test fun `a new recording is told from the original`() {
        val original = song("Precious Time, Glory Days", "4:12")
        assertTrue(LocalLikes.otherVersion(original, song("Precious Time, Glory Days 2018", "4:13")))
        assertTrue(LocalLikes.otherVersion(original, song("Precious Time, Glory Days", "4:17")))
        assertFalse(LocalLikes.otherVersion(original, song("Precious Time, Glory Days", "4:14")))
    }

    @Test fun `a like is found under its file however the address is written`() {
        val path = "Biblioteca/Serie/01 - タキシード・ミラージュ.mp3"
        val apart = id(path, Normalizer.Form.NFD)
        assertNull(LocalLikes.likedAs(apart))
        LocalLikes.put(song("Tuxedo Mirage", "4:00").copy(videoId = apart), 100L)
        try {
            assertEquals(apart, LocalLikes.likedAs(id(path, Normalizer.Form.NFC)))
        } finally {
            LocalLikes.take(listOf(apart))
        }
    }
}
