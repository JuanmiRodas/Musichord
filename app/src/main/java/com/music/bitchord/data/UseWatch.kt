package com.music.bitchord.data

import android.net.TrafficStats
import android.os.Process

/**
 * BitChord Audio: every ten minutes, who used the phone: the CPU by kind of work (drawing,
 * playback, collecting memory…), the CPU of each background job, and the data from each service.
 */
object UseWatch {
    private const val EVERY_MS = 10 * 60_000L
    /** Less than this in ten minutes isn't worth a line. */
    private const val QUIET_CPU_MS = 3_000L
    private const val QUIET_BYTES = 256 * 1024L

    private val kinds = HashMap<String, Long>()
    private var since = System.currentTimeMillis()
    private var cpuAt = Process.getElapsedCpuTime()
    private var dataAt = received()

    private fun received(): Long = TrafficStats.getUidRxBytes(Process.myUid()).coerceAtLeast(0)

    /** The CPU each thread used in the last minute, in ms, by name. Called by [MemoryWatch] only. */
    fun minute(threads: List<Pair<String, Long>>) {
        for ((name, ms) in threads) kinds.merge(kindOf(name), ms, Long::plus)
        val now = System.currentTimeMillis()
        if (now - since < EVERY_MS) return
        val took = now - since
        since = now
        val cpu = Process.getElapsedCpuTime() - cpuAt
        cpuAt += cpu
        val received = received() - dataAt
        dataAt += received
        val jobs = JobCost.take()
        val data = DataUse.take()
        if (cpu >= QUIET_CPU_MS) {
            val known = kinds.toList().sortedByDescending { it.second }
            TrackLog.d(
                "BitChord",
                "use, last ${took / 60_000} min: cpu ${cpu / 1000} s (${cpu * 100 / took}% of a core) — " +
                    list(known, cpu, "ended threads"),
            )
            // What the pool's threads did and no job answers for: the screens' own look-ups.
            val pool = known.firstOrNull { it.first == JOBS }?.second ?: 0L
            if (jobs.isNotEmpty()) TrackLog.d("BitChord", "use, by job: " + list(jobs.take(15), maxOf(pool, jobs.sumOf { it.second }), "the rest"))
        }
        kinds.clear()
        val counted = data.sumOf { it.bytes }
        if (maxOf(received, counted) >= QUIET_BYTES) {
            TrackLog.d(
                "BitChord",
                "use, data received: ${size(received)} — " + data.filter { it.bytes > 0 }.take(12).joinToString(" · ") { "${it.service} ${size(it.bytes)} (${it.requests})" } +
                    // Web pages, Cast, the phone's own copies.
                    if (received - counted > QUIET_BYTES) " · not counted above ${size(received - counted)}" else "",
            )
        }
    }

    private fun list(parts: List<Pair<String, Long>>, total: Long, rest: String): String {
        val left = total - parts.sumOf { it.second }
        return (parts.filter { it.second >= 100 } + if (left >= 1_000) listOf(rest to left) else emptyList())
            .joinToString(" · ") { (name, ms) -> "$name ${"%.1f".format(java.util.Locale.ROOT, ms / 1000.0)} s" }
    }

    fun size(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(java.util.Locale.ROOT, bytes / 1024.0 / 1024.0)
        else -> "${bytes / 1024} KB"
    }

    private const val JOBS = "background jobs"
    internal const val MAIN = "main"

    /** Which kind of work a thread does, by its name (Android keeps 15 letters of it). */
    internal fun kindOf(thread: String): String = when {
        thread == MAIN -> "screens"
        thread.startsWith("RenderThread") || thread.startsWith("hwuiTask") || thread.startsWith("mali") -> "drawing"
        thread.startsWith("HeapTaskDaemon") || thread.startsWith("FinalizerD") || thread.startsWith("ReferenceQueue") || thread.startsWith("FinalizerW") -> "collecting memory"
        thread.startsWith("Jit thread") || thread.startsWith("Profile Saver") -> "Android compiling the app"
        thread.startsWith("DefaultDispatch") -> JOBS
        thread.startsWith("OkHttp") || thread.startsWith("Okio") || thread.startsWith("ktor") -> "network"
        listOf("ExoPlayer", "AudioTrack", "MediaCodec", "CodecLooper", "NDK Media", "MediaPlayer", "Loader:", "AAudio").any(thread::startsWith) -> "playback"
        thread.startsWith("binder:") || thread.startsWith("Binder:") || thread.startsWith("HwBinder") -> "talking to Android"
        thread.startsWith("chromium") || thread.startsWith("Chrome") || thread.startsWith("ThreadPool") || thread.startsWith("CrRenderer") -> "web pages"
        else -> thread.trimEnd { it.isDigit() || it == '-' || it == '#' || it == ' ' || it == '_' }.ifEmpty { "threads without a name" }
    }
}
