package com.music.bitchord

import com.music.bitchord.data.BackgroundHours
import com.music.bitchord.data.NightShift
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** BitChord Audio: the night's jobs one at a time, none left out and none stuck. */
class NightShiftTest {
    @Volatile private var night = true
    @Volatile private var inUse = false

    @Before fun setUp() {
        NightShift.now = { night && !inUse }
        NightShift.hours = { night }
        NightShift.pollMs = 5
        NightShift.sliceMs = 60_000
    }

    @After fun tearDown() {
        NightShift.now = { BackgroundHours.now() }
        NightShift.hours = { BackgroundHours.hours() }
        NightShift.pollMs = 30_000
        NightShift.sliceMs = 15 * 60_000L
    }

    private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) { withTimeout(10_000, block) }

    @Test fun `never two at once, and all get done`() = test {
        val running = AtomicInteger(); val most = AtomicInteger(); val done = AtomicInteger()
        NightShift.sliceMs = 0
        (1..6).map { n -> async {
            NightShift.work("job $n") {
                repeat(5) {
                    assertTrue(NightShift.breathe())
                    most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                    delay(3)
                    running.decrementAndGet()
                }
                done.incrementAndGet()
            }
        } }.awaitAll()
        assertEquals(1, most.get())
        assertEquals(6, done.get())
    }

    @Test fun `a long job lets a waiting one go`() = test {
        NightShift.sliceMs = 20
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val long = launch { NightShift.work("long") { repeat(40) { NightShift.breathe(); delay(5) }; order += "long" } }
        delay(10)
        val short = launch { NightShift.work("short") { order += "short" } }
        long.join(); short.join()
        assertEquals(listOf("short", "long"), order.toList())
    }

    @Test fun `waits for the night, and ends with it`() = test {
        night = false
        val steps = AtomicInteger(); var finished = true
        val job = launch { NightShift.work("job") { while (true) { if (!NightShift.breathe()) { finished = false; break }; steps.incrementAndGet(); delay(2) } } }
        delay(40)
        assertEquals(0, steps.get())
        night = true
        while (steps.get() < 3) delay(2)
        night = false
        job.join()
        assertFalse(finished)
    }

    @Test fun `using the app pauses it, and it carries on after`() = test {
        val steps = AtomicInteger()
        val job = launch { NightShift.work("job") { repeat(20) { assertTrue(NightShift.breathe()); steps.incrementAndGet(); delay(2) } } }
        while (steps.get() < 3) delay(1)
        inUse = true
        delay(20)
        val at = steps.get()
        delay(40)
        assertEquals(at, steps.get())
        inUse = false
        job.join()
        assertEquals(20, steps.get())
    }

    @Test fun `one that fails or is cancelled, held or in line, frees the turn`() = test {
        runCatching { NightShift.work("fails") { error("no") } }
        val holder = launch { NightShift.work("holder") { delay(60_000) } }
        delay(20)
        val inLine = launch { NightShift.work("in line") { delay(60_000) } }
        delay(20)
        inLine.cancelAndJoin(); holder.cancelAndJoin()
        var ran = false
        NightShift.work("next") { ran = true }
        assertTrue(ran)
    }

    @Test fun `work inside work simply runs`() = test {
        var ran = false
        NightShift.work("outer") { NightShift.work("inner") { ran = true } }
        assertTrue(ran)
    }
}
