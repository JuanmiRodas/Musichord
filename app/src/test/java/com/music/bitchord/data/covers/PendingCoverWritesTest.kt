package com.music.bitchord.data.covers

import com.music.bitchord.data.covers.PendingCoverWrites.Failure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: a cover that can't be written is given up after three tries, with its reason. */
class PendingCoverWritesTest {
    @Test fun threeTriesOnDifferentDays() {
        val day = 24 * 60 * 60_000L
        var f = Failure.of(null)
        assertFalse(f.waits(day * 9))
        f = Failure.of(f.again(day, "a").toString())
        assertTrue(f.waits(day + 60_000)); assertFalse(f.waits(2 * day)); assertFalse(f.givenUp())
        f = Failure.of(f.again(2 * day, "b").again(3 * day, "no | room").toString())
        assertTrue(f.givenUp())
        assertEquals("no | room", f.why)
    }
}
