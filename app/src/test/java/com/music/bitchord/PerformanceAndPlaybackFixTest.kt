package com.music.bitchord

import com.music.bitchord.data.dna.PackedMap
import com.music.bitchord.data.names.DisplayNames
import com.music.bitchord.data.sources.VgmdbNet
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for the performance, memory-backing, and background-throttling fixes. */
class PerformanceAndPlaybackFixTest {

    @After
    fun tearDown() {
        VgmdbNet.resetCircuitBreaker()
        DisplayNames.latin = null
    }

    private data class Item(val label: String, val until: Long)

    private class FakeJson(private val payload: String) : JSONObject() {
        override fun toString(): String = payload
    }

    @Test
    fun `PackedMap supports in-memory CRUD, slim metadata, and LRU eviction`() {
        var decodeCalls = 0
        val map = PackedMap<Item, String>(
            encode = { FakeJson("""{"l":"${it.label}","u":${it.until}}""") },
            decode = {
                decodeCalls++
                Item("rehydrated-$decodeCalls", 999L)
            },
            slim = { it.label.take(3) },
            freshUntil = { it.until },
            recent = 1,
            slimEncode = { it },
            slimDecode = { it },
        )
        map["k1"] = Item("alpha", 1000L)
        map["k2"] = Item("bravo", 2000L) // evicts k1 from recent=1 LRU

        assertEquals(2, map.size)
        assertTrue(map.containsKey("k1"))
        assertTrue(map.containsKey("k2"))
        // k2 is served straight from LRU without decoding.
        assertEquals(Item("bravo", 2000L), map["k2"])
        assertEquals(0, decodeCalls)
        // k1 was evicted from LRU, so reading it inflates its compressed blob and decodes.
        assertEquals(Item("rehydrated-1", 999L), map["k1"])
        assertEquals(1, decodeCalls)

        assertEquals("alp", map.slimOf("k1"))
        assertEquals("bra", map.slimOf("k2"))
        assertEquals(2000L, map.freshUntil("k2"))
        assertNull(map["missing"])
        assertEquals(setOf("k1" to "alp", "k2" to "bra"), map.slimEntries().toSet())
    }

    @Test
    fun `VgmdbNet circuit breaker rests half an hour after three 429s and a week after three 403s`() {
        var now = 1_000_000L
        VgmdbNet.resetCircuitBreaker()
        VgmdbNet.clock = { now }

        assertFalse(VgmdbNet.isBlocked())
        VgmdbNet.recordBlock(403)
        assertFalse(VgmdbNet.isBlocked())
        VgmdbNet.recordBlock(403)
        assertFalse(VgmdbNet.isBlocked())

        // Refused three times running: left alone for a week.
        VgmdbNet.recordBlock(403)
        assertTrue(VgmdbNet.isBlocked())
        now += 6 * 24 * 60 * 60_000L
        assertTrue(VgmdbNet.isBlocked())
        now += 25 * 60 * 60_000L
        assertFalse(VgmdbNet.isBlocked())

        // Too many requests: half an hour.
        VgmdbNet.resetCircuitBreaker()
        VgmdbNet.clock = { now }
        repeat(3) { VgmdbNet.recordBlock(429) }
        now += 29 * 60_000L
        assertTrue(VgmdbNet.isBlocked())
        now += 2 * 60_000L
        assertFalse(VgmdbNet.isBlocked())
        VgmdbNet.recordSuccess()

        // A successful response resets the consecutive counter.
        VgmdbNet.recordBlock(429)
        VgmdbNet.recordBlock(429)
        VgmdbNet.recordSuccess()
        VgmdbNet.recordBlock(403)
        assertFalse(VgmdbNet.isBlocked())
    }

    @Test
    fun `DisplayNames preserves Latin formatting and version notes`() {
        DisplayNames.latin = { _, _, _ -> DisplayNames.Latin("Homura (Live)", guessed = false) }
        val formatted = DisplayNames.title("炎 (Live)", "LiSA")
        assertEquals("Homura (炎) (Live)", formatted)
    }
}
