package com.music.bitchord.data

import kotlinx.coroutines.ThreadContextElement
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder
import kotlin.coroutines.CoroutineContext

/**
 * BitChord Audio: what each background job costs in CPU. Put in a scope
 * (`CoroutineScope(SupervisorJob() + Dispatchers.IO + JobCost("Lyrics"))`), everything launched
 * there is counted under [name]: the time its threads really work, not the time it waits. The
 * threads are shared by all the jobs, so their names alone never said whose work it was.
 */
class JobCost(val name: String) : ThreadContextElement<JobCost?> {

    override val key: CoroutineContext.Key<*> get() = Key

    private val worked: LongAdder = totals.getOrPut(name) { LongAdder() }

    override fun updateThreadContext(context: CoroutineContext): JobCost? = turn(this)

    override fun restoreThreadContext(context: CoroutineContext, oldState: JobCost?) {
        turn(oldState)
    }

    private class Shift {
        var job: JobCost? = null
        var since = 0L
    }

    companion object Key : CoroutineContext.Key<JobCost> {
        /** The CPU time of the current thread, in nanoseconds. Not counted where nobody gives it (the Mac). */
        @Volatile var clock: (() -> Long)? = null

        private val totals = ConcurrentHashMap<String, LongAdder>()
        private val shift = object : ThreadLocal<Shift>() {
            override fun initialValue() = Shift()
        }

        /** From now on this thread works for [job]; what it did until now goes to the one before, returned. */
        private fun turn(job: JobCost?): JobCost? {
            val clock = clock ?: return null
            val s = shift.get()!!
            val now = clock()
            val before = s.job
            if (before != null && now > s.since) before.worked.add(now - s.since)
            s.job = job
            s.since = now
            return before
        }

        /** Milliseconds worked by each job since the last call, the busiest first. */
        fun take(): List<Pair<String, Long>> = totals.mapNotNull { (name, worked) ->
            val ms = worked.sumThenReset() / 1_000_000
            if (ms > 0) name to ms else null
        }.sortedByDescending { it.second }
    }
}
