package com.music.bitchord.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * BitChord Audio: the night's work, one job at a time. They all waited for the same hour and
 * started together (seven of them between 01:02 and 01:04), which took the memory to 510 of
 * its 512 MB. Now each waits for its turn, in the order they asked; a long one gives it up
 * every [sliceMs] when another is waiting, and whenever you use the app ([breathe]).
 *
 * Each turn says in the log how long it took and what it did to the memory.
 */
object NightShift {
    private const val TAG = "NightShift"

    private class Turn(val name: String) : AbstractCoroutineContextElement(Turn) {
        var held = false
        var since = 0L
        companion object Key : CoroutineContext.Key<Turn>
    }

    private val lock = Mutex() // Fair: first come, first served.
    private val inLine = AtomicInteger()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + JobCost("NightShift"))
    @Volatile private var peak = 0L

    // For the tests.
    internal var sliceMs = 15 * 60_000L
    internal var pollMs = 30_000L
    internal var now: () -> Boolean = { BackgroundHours.now() }
    internal var hours: () -> Boolean = { BackgroundHours.hours() }

    /**
     * Runs [block] when it is night, [ready] and nobody else's turn. [quiet]: only logged when
     * it took a while. Inside another job's turn it simply runs.
     */
    suspend fun work(name: String, quiet: Boolean = false, ready: () -> Boolean = { true }, block: suspend () -> Unit) {
        if (currentCoroutineContext()[Turn] != null) { block(); return }
        val turn = Turn(name)
        // By day there is nothing to look at every half minute.
        while (!take(turn, ready)) delay(if (hours()) pollMs else pollMs * 10)
        val before = MemoryWatch.usedMb()
        val start = System.currentTimeMillis()
        if (!quiet) TrackLog.d(TAG, "night: $name starts · memory $before MB")
        try {
            withContext(turn + JobCost("night: $name")) { block() }
        } finally {
            val took = (System.currentTimeMillis() - start) / 1000
            if (!quiet || took >= 60) {
                TrackLog.d(TAG, "night: $name ends after ${took / 60} min ${took % 60} s · memory $before → ${MemoryWatch.usedMb()} MB, at most $peak")
            }
            give(turn)
        }
    }

    /**
     * Between two items of a job's work: whether it may go on. Lets the others have their turn
     * when due, and waits while you use the app or it isn't [ready]. False when the night is
     * over: the job saves what it has and ends (nothing big is held through the day).
     */
    suspend fun breathe(ready: () -> Boolean = { true }): Boolean {
        val turn = currentCoroutineContext()[Turn] ?: return now()
        val over = System.currentTimeMillis() - turn.since > sliceMs && inLine.get() > 0
        if (turn.held && !over && now() && ready()) return true
        if (over) TrackLog.d(TAG, "night: ${turn.name} lets another go · memory ${MemoryWatch.usedMb()} MB")
        give(turn)
        while (hours()) {
            if (take(turn, ready)) return true
            delay(pollMs)
        }
        return false
    }

    /** The turn taken, unless it isn't the moment (any more, once it came). */
    private suspend fun take(turn: Turn, ready: () -> Boolean): Boolean {
        if (!now() || !ready()) return false
        inLine.incrementAndGet()
        try { lock.lock() } finally { inLine.decrementAndGet() }
        turn.held = true
        if (!now() || !ready()) { give(turn); return false }
        turn.since = System.currentTimeMillis()
        MemoryWatch.makeRoom()
        peak = MemoryWatch.usedMb()
        scope.launch {
            val mine = turn.since
            while (isActive && turn.held && turn.since == mine) {
                peak = maxOf(peak, MemoryWatch.usedMb())
                delay(5_000)
            }
        }
        return true
    }

    private fun give(turn: Turn) {
        if (!turn.held) return
        turn.held = false
        lock.unlock()
    }
}
