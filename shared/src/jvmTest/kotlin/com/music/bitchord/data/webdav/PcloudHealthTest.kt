package com.music.bitchord.data.webdav

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PcloudHealthTest {

    private var time = 1_000_000L

    @BeforeTest
    fun start() {
        PcloudHealth.now = { time }
        PcloudHealth.reset()
    }

    @AfterTest
    fun end() {
        PcloudHealth.now = System::currentTimeMillis
        PcloudHealth.reset()
    }

    private fun waits(): Long = assertFailsWith<PcloudHealth.Paused> { PcloudHealth.check() }.waitMs

    @Test
    fun oneFailureHoldsNothingBack() {
        PcloudHealth.failed("timeout")
        PcloudHealth.failed("timeout")
        PcloudHealth.check()
        PcloudHealth.answered()
        PcloudHealth.failed("timeout")
        PcloudHealth.failed("timeout")
        PcloudHealth.check()
    }

    @Test
    fun threeInARowPauseAndOneGoesToSee() {
        repeat(3) { PcloudHealth.failed("timeout") }
        assertEquals(15_000, waits())
        // The ones already on their way fail too: the pause is not made longer by them.
        repeat(5) { PcloudHealth.failed("timeout") }
        assertEquals(15_000, waits())
        time += 15_000
        PcloudHealth.check()
        waits()
        PcloudHealth.failed("timeout")
        assertEquals(30_000, waits())
        time += 30_000
        PcloudHealth.check()
        PcloudHealth.answered()
        PcloudHealth.check()
        PcloudHealth.check()
    }

    @Test
    fun aProbeThatNeverComesBackDoesNotCloseTheDoor() {
        repeat(3) { PcloudHealth.failed("timeout") }
        time += 15_000
        PcloudHealth.check()
        time += 25_000
        PcloudHealth.check()
    }

    @Test
    fun neverLongerThanFiveMinutes() {
        repeat(3) { PcloudHealth.failed("timeout") }
        repeat(12) {
            time += 300_000
            PcloudHealth.check()
            PcloudHealth.failed("timeout")
        }
        assertEquals(300_000, waits())
    }

    @Test
    fun anotherNetworkOpensItAtOnce() {
        repeat(3) { PcloudHealth.failed("timeout") }
        PcloudHealth.reset()
        PcloudHealth.check()
    }
}
