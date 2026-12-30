package com.music.bitchord

import com.music.bitchord.data.library.LikeTries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: YouTube Music is told of a like a few times, never for ever. */
class LikeTriesTest {
    private val hour = 60 * 60_000L

    @Test fun `five attempts further and further apart, then given up`() {
        var t = LikeTries()
        var now = 1_000L
        val waits = ArrayList<Long>()
        repeat(5) { n ->
            assertEquals("attempt ${n + 1}", n == 4, t.failed("a", true, now))
            t = LikeTries(t.text()) // The app was closed.
            t.dueAt("a", true)?.let { waits += it - now; now = it }
        }
        assertEquals(listOf(hour / 2, 2 * hour, 12 * hour, 24 * hour), waits)
        assertEquals(null, t.dueAt("a", true)); assertEquals(listOf("a" to true), t.gaveUp())
        t.again("a")
        assertEquals(0L, t.dueAt("a", true)); assertTrue(t.gaveUp().isEmpty())
    }

    @Test fun `taken and listed as before, told once more and no more`() {
        val t = LikeTries()
        t.took("a", false, 0L)
        t.keep(emptyMap(), hour) // Not listed at once.
        assertTrue(t.dueAt("a", false)!! > hour); assertFalse(t.useless("a", false)); assertEquals(1, t.taken("a", false))
        t.took("a", false, 24 * hour)
        assertTrue(t.useless("a", false)); assertFalse("told of once", t.useless("a", false))
        t.keep(mapOf("a" to false), 48 * hour); assertEquals(listOf("a" to false), t.gaveUp())
        t.keep(emptyMap(), 48 * hour); assertTrue("gone from there: nothing pending", t.gaveUp().isEmpty())
    }

    @Test fun `a failure forgotten once there is nothing to tell`() {
        val t = LikeTries()
        t.failed("a", true, 0L)
        t.keep(mapOf("a" to true), 1L); assertTrue(t.dueAt("a", true)!! > 0L)
        t.keep(mapOf("a" to false), 1L); assertEquals(0L, t.dueAt("a", true))
    }
}
