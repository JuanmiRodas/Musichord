package com.music.bitchord.data

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.FrameMetrics
import android.view.Window
import kotlin.math.roundToInt

/**
 * BitChord Audio: what each screen costs while it is open: its frames, how many came late (the
 * stutter you see), the CPU, the memory and the data. One line in the log as each is left.
 * Android measures every frame anyway; this only adds them up, on a thread of its own.
 */
object FrameWatch {
    private const val FROZEN_MS = 700
    /** A screen passed through has nothing to say. */
    private const val SHORT_MS = 1_500L

    /** The frames of one visit to a screen. */
    internal class Frames {
        var drawn = 0
        var late = 0
        var frozen = 0
        var worstMs = 0

        fun add(tookNanos: Long, allowedNanos: Long) {
            val ms = (tookNanos / 1_000_000).toInt()
            drawn++
            if (tookNanos > allowedNanos) late++
            if (ms >= FROZEN_MS) frozen++
            if (ms > worstMs) worstMs = ms
        }

        override fun toString(): String =
            if (drawn == 0) "nothing drawn"
            else "$drawn frames, $late late (${"%.1f".format(java.util.Locale.ROOT, late * 100.0 / drawn)}%), worst $worstMs ms" +
                if (frozen > 0) ", $frozen frozen" else ""
    }

    private class Visit(val name: String) {
        val at = System.currentTimeMillis()
        val cpu = Process.getElapsedCpuTime()
        val memory = MemoryWatch.usedMb()
        val data = DataUse.total()
        val frames = Frames()
    }

    private val thread by lazy { Handler(HandlerThread("frame-watch", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }.looper) }
    @Volatile private var visit: Visit? = null

    fun name(): String? = visit?.name

    /** [name] is on screen from now; null: the app isn't. */
    fun screen(name: String?) {
        thread.post {
            if (visit?.name == name) return@post
            visit?.let(::say)
            visit = name?.let(::Visit)
        }
    }

    private fun say(v: Visit) {
        val ms = System.currentTimeMillis() - v.at
        if (ms < SHORT_MS && v.frames.frozen == 0) return
        val cpu = Process.getElapsedCpuTime() - v.cpu
        TrackLog.d(
            "BitChord",
            "screen ${v.name}: ${ms / 1000} s · ${v.frames} · cpu ${(cpu * 100.0 / ms.coerceAtLeast(1)).roundToInt()}% of a core · " +
                "memory ${v.memory} → ${MemoryWatch.usedMb()} MB · data ${UseWatch.size(DataUse.total() - v.data)}",
        )
    }

    /** The frames of [activity]'s window, for as long as it lives. */
    fun follow(activity: Activity) {
        val refresh = runCatching { @Suppress("DEPRECATION") activity.windowManager.defaultDisplay.refreshRate }.getOrDefault(60f).coerceAtLeast(30f)
        // Before Android 12 nobody says how long a frame had: two of the screen's turns.
        val usual = (2_000_000_000L / refresh).toLong()
        val listener = Window.OnFrameMetricsAvailableListener { _, m, _ ->
            if (m.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L) return@OnFrameMetricsAvailableListener
            val allowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) m.getMetric(FrameMetrics.DEADLINE).takeIf { it > 0 } ?: usual else usual
            visit?.frames?.add(m.getMetric(FrameMetrics.TOTAL_DURATION), allowed)
        }
        runCatching { activity.window.addOnFrameMetricsAvailableListener(listener, thread) }
        counting = listener
    }

    @Volatile private var counting: Window.OnFrameMetricsAvailableListener? = null

    /** The player's [window] too: it is one of its own, and its frames were in no count. Returns how to stop. */
    fun also(window: Window): () -> Unit {
        val listener = counting ?: return {}
        runCatching { window.addOnFrameMetricsAvailableListener(listener, thread) }
        return { runCatching { window.removeOnFrameMetricsAvailableListener(listener) } }
    }
}
