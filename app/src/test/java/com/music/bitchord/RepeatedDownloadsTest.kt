package com.music.bitchord

import com.music.bitchord.download.RepeatedDownloads
import com.music.bitchord.download.RepeatedDownloads.Copy
import org.junit.Assert.assertEquals
import org.junit.Test

class RepeatedDownloadsTest {
    private fun copy(id: String, library: Boolean, kbps: Int?, flac: Boolean = false, uri: String = "file:$id") =
        Copy(id, uri, library, flac, kbps, 1000)

    @Test
    fun `your library's copy is kept over YouTube's, whatever its quality says`() {
        assertEquals(mapOf("yt" to "own"), RepeatedDownloads.toDelete(listOf(copy("yt", false, 141), copy("own", true, null))) { _, _ -> true })
        assertEquals(mapOf("yt" to "own"), RepeatedDownloads.toDelete(listOf(copy("yt", false, 325), copy("own", true, 320))) { _, _ -> true })
    }

    @Test
    fun `a copy nothing else plays for is never deleted`() {
        assertEquals(emptyMap<String, String>(), RepeatedDownloads.toDelete(listOf(copy("live", false, 259), copy("own", true, 320))) { _, _ -> false })
        // Neither plays for "c" but "b", which goes itself: "c" stays.
        val plays = setOf("b" to "a", "c" to "b")
        assertEquals(mapOf("b" to "a"), RepeatedDownloads.toDelete(listOf(copy("a", true, 320), copy("b", false, 256), copy("c", false, 128))) { id, o -> (id to o) in plays })
    }

    @Test
    fun `the higher bitrate stays, a flac or one file under two ids doesn't count`() {
        assertEquals(mapOf("low" to "high"), RepeatedDownloads.toDelete(listOf(copy("low", false, 131), copy("high", false, 259))) { _, _ -> true })
        assertEquals(mapOf("flac" to "own"), RepeatedDownloads.toDelete(listOf(copy("flac", true, null, flac = true), copy("own", false, 320))) { _, _ -> true })
        assertEquals(emptyMap<String, String>(), RepeatedDownloads.toDelete(listOf(copy("a", true, 320, uri = "file:x"), copy("b", false, 320, uri = "file:x"))) { _, _ -> true })
        assertEquals(emptyMap<String, String>(), RepeatedDownloads.toDelete(listOf(copy("a", false, 259), copy("b", false, null))) { _, _ -> true })
    }
}
