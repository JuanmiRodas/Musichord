package com.music.bitchord.ui.player

import kotlin.test.Test
import kotlin.test.assertTrue

class PacedFramesTest {
    /** Frames drawn in ten seconds of a screen at [hz], per second. */
    private fun drawn(hz: Int, every: Int, light: Boolean): Int =
        (0L until hz * 10L).map { pacedSlot(it * 1_000_000_000L / hz, every, light) }.distinct().size / 10

    @Test
    fun theBackdropMovesFifteenTimesASecondOnAnyScreen() {
        for (hz in listOf(60, 90, 120)) {
            assertTrue(drawn(hz, 1, false) in 55..63, "waves at $hz")
            assertTrue(drawn(hz, 4, false) in 14..16, "backdrop at $hz")
            assertTrue(drawn(hz, 1, true) in 28..32, "waves, saving, at $hz")
            assertTrue(drawn(hz, 4, true) in 7..8, "backdrop, saving, at $hz")
        }
    }

    @Test
    fun theBackdropIsOnlyDrawnOnFramesOfTheWaves() {
        val waves = (0L until 1_200L).map { it * 1_000_000_000L / 120 }.zipWithNext().filter { (a, b) -> pacedSlot(a, 1, false) != pacedSlot(b, 1, false) }.map { it.second }.toSet()
        val backdrop = (0L until 1_200L).map { it * 1_000_000_000L / 120 }.zipWithNext().filter { (a, b) -> pacedSlot(a, 4, false) != pacedSlot(b, 4, false) }.map { it.second }
        assertTrue(waves.containsAll(backdrop))
    }
}
