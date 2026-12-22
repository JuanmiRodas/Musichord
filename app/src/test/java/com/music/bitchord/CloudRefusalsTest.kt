package com.music.bitchord

import com.music.bitchord.data.library.CloudDocs
import com.music.bitchord.data.sync.SettingsSync
import com.music.bitchord.download.SavedList
import com.music.bitchord.download.SavedSongMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: what the sync server doesn't take is told apart, and the downloads list kept out of the settings. */
class CloudRefusalsTest {
    @Test fun `an entry too big for the server is known before it is sent`() {
        assertTrue(CloudDocs.fits("a", "x".repeat(1_800_000)))
        assertFalse(CloudDocs.fits("a", "x".repeat(1_800_001)))
        // Measured in bytes, as the server does.
        assertFalse(CloudDocs.fits("a", "あ".repeat(600_001)))
        assertTrue(CloudDocs.fits("a", null))
        assertFalse(CloudDocs.fits("", "x"))
        assertFalse(CloudDocs.fits("k".repeat(1025), "x"))
    }

    @Test fun `the refused ones are found when only their number is known`() {
        val bad = setOf(3, 77, 78, 499)
        assertEquals(bad.toList(), CloudDocs.refusedOf((0 until 500).toList()) { some -> some.count { it in bad } })
        assertEquals(emptyList<Int>(), CloudDocs.refusedOf(listOf(1, 2)) { 0 })
        assertEquals(listOf(1, 2), CloudDocs.refusedOf(listOf(1, 2)) { 2 })
    }

    @Test fun `the list of downloads is not a setting`() {
        for (k in listOf("downloaded_tracks", "downloaded_tracks_metadata", "downloaded_collections")) assertFalse(SettingsSync.synced(k))
        assertTrue(SettingsSync.synced("download_liked_songs"))
    }

    @Test fun `a list from the server keeps only the files that are here`() {
        fun meta(id: String, uri: String) = SavedSongMetadata(videoId = id, title = id, artist = "", uri = uri)
        val asked = ArrayList<String>()
        val list = SavedList(
            mapOf("a" to "file:1", "a2" to "file:1", "b" to "file:2"),
            mapOf("a" to meta("a", "file:1"), "b" to meta("b", "file:2")),
        ).present { asked += it; it == "file:1" }
        assertEquals(setOf("a", "a2"), list.tracks.keys)
        assertEquals(setOf("a"), list.metadata.keys)
        assertEquals(listOf("file:1", "file:2"), asked)
    }
}
