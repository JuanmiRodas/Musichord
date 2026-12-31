package com.music.bitchord.data.sources

import com.music.bitchord.data.model.Song
import com.music.bitchord.download.DownloadOrigin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A take named in Spanish is another take, and which downloads are heard before they go to the library. */
class SpanishTakesTest {
    private fun row(title: String, album: String? = null) =
        Song(videoId = "x", title = title, artist = "Amaral", thumbnailUrl = null, durationText = "3:29", albumName = album)

    private fun score(wanted: String, row: Song, album: String? = null) = TrackMatcher.score(row, TrackMatcher.Target(wanted, "Amaral", 208, album))

    @Test
    fun `a Spanish take never stands in for the song, nor the song for it`() {
        for (take in listOf("Nocturnal (Versión Acústica)", "Nocturnal - Versión acústica", "Nocturnal (En Directo)", "Nocturnal (en vivo)", "Nocturnal [Acústico]", "Nocturnal (Maqueta)")) {
            assertNull(take, score("Nocturnal", row(take)))
            assertNull(take, score(take, row("Nocturnal")))
            assertNotNull(take, score(take, row(take)))
        }
    }

    @Test
    fun `the same take is found in either language`() {
        assertNotNull(score("Nocturnal (Versión Acústica)", row("Nocturnal (Acoustic Version)")))
        assertNotNull(score("Nocturnal (En Directo)", row("Nocturnal (Live)")))
    }

    @Test
    fun `the ordinary release named in Spanish is still the song`() {
        assertNotNull(score("Nocturnal", row("Nocturnal (Versión Original)")))
        assertNotNull(score("Vivo por ella", row("Vivo por ella")))
        assertNotNull(score("Nocturnal", row("Nocturnal (Yo vivo aquí)")))
    }

    @Test
    fun `the acoustic edition of the same album isn't the album`() {
        assertNull(score("Nocturnal", row("Nocturnal", "Nocturnal (Versión Acústica)"), "Nocturnal"))
        assertNotNull(score("Nocturnal", row("Nocturnal", "Nocturnal (Deluxe Edition)"), "Nocturnal"))
        assertNotNull(score("Nocturnal", row("Nocturnal", "Nocturnal"), "Nocturnal"))
    }

    @Test
    fun `only what YouTube or Biblioteca gave goes without being heard`() {
        assertTrue(DownloadOrigin.isSure("YouTube", null))
        assertTrue(DownloadOrigin.isSure("Biblioteca", "MP3"))
        assertTrue(DownloadOrigin.isSure(null, "MP3 · 320 kbps (your library)"))
        assertFalse(DownloadOrigin.isSure("JioSaavn", "MP4 · 320 kbps"))
        assertFalse(DownloadOrigin.isSure("song cache", null))
        assertFalse(DownloadOrigin.isSure(null, "FLAC"))
    }
}
