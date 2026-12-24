package com.music.bitchord.data

import com.music.bitchord.data.innertube.InnerTubeXResolver
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The room is given by the names inside InnerTubeX: this says when a new version changes them. */
class SolverMemoryTest {
    @Test
    fun theYouTubeSolverGetsItsRoom() = runBlocking {
        val js = assertNotNull(InnerTubeXResolver.roomForSolver())
        val limit = js.javaClass.getMethod("getMemoryLimit").invoke(js) as Long
        assertTrue(limit >= 400L * 1024 * 1024, "limit $limit")
        assertSame(js, InnerTubeXResolver.roomForSolver())
    }

    /** BitChord Audio: closed when unused, and whole again for the next song. */
    @Test
    fun letGoWhenUnusedAndMadeAgain() = runBlocking {
        val usual = InnerTubeXResolver.idleMs
        try {
            InnerTubeXResolver.idleMs = 50
            val js = assertNotNull(InnerTubeXResolver.roomForSolver())
            val before = scripts(js)
            InnerTubeXResolver.usedForTest()
            withTimeout(5_000) { while (js.javaClass.getMethod("isClosed").invoke(js) != true) delay(20) }
            val again = assertNotNull(InnerTubeXResolver.roomForSolver())
            assertNotSame(js, again)
            assertEquals(scripts(js = again), before)
        } finally {
            InnerTubeXResolver.idleMs = usual
        }
    }

    /** How many functions its scripts left in the engine. */
    private fun scripts(js: Any): Long {
        val usage = js.javaClass.getMethod("getMemoryUsage").invoke(js)
        return (usage.javaClass.getMethod("getJsFuncCount").invoke(usage) as Long).also { assertTrue(it > 100, "$it functions") }
    }
}
