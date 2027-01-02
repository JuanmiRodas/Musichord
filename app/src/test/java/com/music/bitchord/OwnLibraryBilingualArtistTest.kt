package com.music.bitchord

import com.music.bitchord.data.LocalGroups
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnLibraryBilingualArtistTest {

    private fun song(id: String, title: String, artist: String, album: String) = Song(
        videoId = id,
        title = title,
        artist = artist,
        albumName = album,
        thumbnailUrl = null,
        durationText = "3:30",
    )

    @Test
    fun `bilingual artist credits match bare Latin name without false positives`() {
        assertTrue(OwnLibrary.samePerson("Tatsuro Yamashita", "Tatsuro Yamashita (山下達郎)"))
        assertTrue(OwnLibrary.samePerson("Ayumi Hamasaki", "Ayumi Hamasaki (浜崎あゆみ)"))
        assertFalse(OwnLibrary.samePerson("LiSA", "ELISA"))
        assertFalse(OwnLibrary.samePerson("Hitomi", "Hitomi Shimatani"))
    }

    @Test
    fun `artistIndexKeys expands bilingual credit into full, Latin, and CJK keys`() {
        val keys = OwnLibrary.artistIndexKeys("Tatsuro Yamashita (山下達郎)")
        assertTrue("Expected tatsuoyamashita key in $keys", "tatsuroyamashita" in keys)
        assertTrue("Expected 山下達郎 key in $keys", "山下達郎" in keys)
        assertTrue("Expected full key in $keys", "tatsuroyamashita山下達郎" in keys)
    }

    @Test
    fun `local artist grouping merges bilingual and bare Latin tracks`() {
        val pageId = LocalGroups.artistPageId(WebDavConfig.BROWSE_ID, "Tatsuro Yamashita (山下達郎)")
        assertEquals("Tatsuro Yamashita (山下達郎)", LocalGroups.artistNameOf(pageId))

        val rows = listOf(
            song("1", "Bella Notte", "Tatsuro Yamashita (山下達郎)", "Season's Greetings"),
            song("2", "Be My Love", "Tatsuro Yamashita", "Season's Greetings"),
            song("3", "Ride on Time", "Ayumi Hamasaki (浜崎あゆみ)", "Other"),
        )
        val grouped = LocalGroups.songsOf(pageId, rows)
        assertEquals(listOf("Be My Love", "Bella Notte"), grouped.map { it.title })
    }

    @Test
    fun `mergeArtist returns clean merged result when YouTube Music returns empty songs`() = runBlocking {
        val labels = OwnLibrary.Labels(
            albums = "Álbumes",
            singles = "Singles",
            appears = "Aparece en",
            album = "Álbum",
        )
        val merged = OwnLibrary.mergeArtist("Tatsuro Yamashita", emptyList(), emptyList(), labels)
        assertTrue(merged.songs.isEmpty() || merged.songs.all { it.title.isNotBlank() })
    }
}
