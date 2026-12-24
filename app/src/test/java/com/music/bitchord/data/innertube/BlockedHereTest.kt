package com.music.bitchord.data.innertube

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BitChord Audio: a song YouTube Music blocks in this country is never asked of YouTube, by any way in. */
class BlockedHereTest {
    @After fun open() { StreamResolver.blockedHere = null }

    private fun refusal(ask: suspend () -> Unit): String? =
        runCatching { runBlocking { ask() } }.exceptionOrNull().let { (it as StreamResolver.BlockedHereException).message }

    @Test
    fun aBlockedSongIsRefusedBeforeAsking() {
        val asked = ArrayList<String>()
        StreamResolver.blockedHere = { id -> asked += id; "blocked".takeIf { id == "aaaaaaaaaaa" } }
        assertEquals("blocked", refusal { StreamResolver.resolve("aaaaaaaaaaa") })
        assertEquals("blocked", refusal { StreamResolver.resolveForDownload("aaaaaaaaaaa", 128) })
        assertEquals("blocked", refusal { StreamResolver.contentLength("aaaaaaaaaaa") })
        assertNull(runBlocking { InnerTubeXResolver.extractVideo("aaaaaaaaaaa", 720) })
        assertEquals(4, asked.size)
    }
}
