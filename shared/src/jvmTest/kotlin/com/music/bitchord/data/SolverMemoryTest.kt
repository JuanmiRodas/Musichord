package com.music.bitchord.data

import com.music.bitchord.data.innertube.InnerTubeXResolver
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertNotNull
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
}
