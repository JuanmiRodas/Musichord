package com.music.bitchord.data.library

import com.music.bitchord.data.model.Song
import com.music.bitchord.download.DownloadLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which downloads are looked for in the library, and which were settled before. */
class DownloadsToLibraryTest {
    private val saved = mapOf("a" to "content://1", "b" to "content://2", "c" to "file:///3")

    @Test
    fun `the first time, what the copy to Music sent is left as it was decided`() {
        assertEquals(setOf("c"), StarredToLibrary.unseen(saved, null, setOf("content://1", "content://2")::contains))
    }

    @Test
    fun `after that, only what is new, whatever its file`() {
        assertEquals(setOf("c"), StarredToLibrary.unseen(saved, setOf("a", "b")) { false })
        assertTrue(StarredToLibrary.unseen(saved, saved.keys) { false }.isEmpty())
    }

    @Test
    fun `a download made again with another file isn't new`() {
        val again = saved + ("a" to "content://99")
        assertTrue(StarredToLibrary.unseen(again, saved.keys) { false }.isEmpty())
    }

    @Test
    fun `there is one answer at most for each reason`() {
        assertEquals(StarredToLibrary.Say.entries.size, StarredToLibrary.Say.entries.map { it.of }.toSet().size)
    }

    @Test
    fun `album completion requires strictly more than 40 percent and at least 3 tracks`() {
        assertFalse(StarredToLibrary.shouldCompleteAlbum(1, 2))
        assertFalse(StarredToLibrary.shouldCompleteAlbum(2, 5)) // exactly 40%
        assertTrue(StarredToLibrary.shouldCompleteAlbum(3, 5))  // 60%
        assertFalse(StarredToLibrary.shouldCompleteAlbum(4, 10)) // exactly 40%
        assertTrue(StarredToLibrary.shouldCompleteAlbum(5, 10))  // 50%
        assertTrue(StarredToLibrary.shouldCompleteAlbum(4, 9))   // 44.4%
    }

    @Test
    fun `track number prefers album tracklist over an older album in SourceMap`() {
        val song = Song(
            videoId = "umZHz06ndO4",
            title = "En qué estrella estará",
            artist = "Nena Daconte",
            thumbnailUrl = null,
            albumId = "MPREb_2026",
            albumName = "20 años buscando los zapatos",
        )
        val album2026 = listOf(
            Song(videoId = "eY8s_kQhSjw", title = "Disparé", artist = "Nena Daconte", thumbnailUrl = null, trackNumber = 1),
            Song(videoId = "umZHz06ndO4", title = "En qué estrella estará", artist = "Nena Daconte", thumbnailUrl = null, trackNumber = 2),
        )
        val old2006 = Song(
            videoId = "umZHz06ndO4",
            title = "En Que Estrella Estara",
            artist = "Nena Daconte",
            thumbnailUrl = null,
            albumName = "He Perdido Los Zapatos",
            trackNumber = 7,
        )
        assertEquals(2, DownloadLayout.pickTrackNumber(song, album2026, old2006))
        // Different album in SourceMap must not bleed into the 2026 album when absent from tracklist
        assertNull(DownloadLayout.pickTrackNumber(song, emptyList(), old2006))
        // Same album in SourceMap is still accepted as fallback
        val sameAlbumSm = old2006.copy(albumName = "20 años buscando los zapatos", trackNumber = 2)
        assertEquals(2, DownloadLayout.pickTrackNumber(song, emptyList(), sameAlbumSm))
    }

    @Test
    fun `dubs filename omits redundant album suffix`() {
        val rel = LibraryFiling.Release("One Piece en español", null, single = false)
        assertEquals(
            "One Piece - ED01 (Castellano) - memories - Diana Torres.m4a",
            LibraryFiling.fileName(null, "One Piece - ED01 (Castellano) - memories", "Diana Torres", rel, "m4a", noAlbum = true),
        )
    }
}
