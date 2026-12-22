package com.music.bitchord.data.webdav

import java.io.IOException

/**
 * BitChord Audio: whether pCloud is answering, for every request the app makes to it.
 *
 * Each part of the app (songs, covers, lyrics, the catalog, uploads) used to find out on its own
 * that pCloud was down, waiting twenty or thirty seconds each time and asking again soon after.
 * Now, after [FAILURES] failures in a row, requests fail at once for a while (longer each time,
 * up to five minutes) and each part goes on with the copy it has. When the while is over one
 * request is let through to see; the first answer opens the way again.
 */
object PcloudHealth {

    /** Failed without asking: pCloud hasn't been answering. */
    class Paused(val waitMs: Long) : IOException("pCloud isn't answering; asked again in ${(waitMs + 999) / 1000} s")

    private const val FAILURES = 3
    private const val PROBE_MS = 25_000L
    private val PAUSES_MS = longArrayOf(15_000, 30_000, 60_000, 120_000, 300_000)

    internal var now: () -> Long = System::currentTimeMillis

    private var failures = 0
    private var pauses = 0
    private var until = 0L
    private var probing = false

    /** Throws [Paused] while requests are held back; otherwise the caller may ask. */
    @Synchronized
    fun check() {
        if (until == 0L) return
        val left = until - now()
        if (left > 0) throw Paused(left)
        // This one goes to see; the rest wait for what it finds.
        until = now() + PROBE_MS
        probing = true
    }

    @Synchronized
    fun answered() {
        if (until != 0L) com.music.bitchord.data.DebugLog.d("BitChord", "pCloud answers again")
        failures = 0
        pauses = 0
        until = 0L
        probing = false
    }

    @Synchronized
    fun failed(why: String?) {
        failures++
        if (failures < FAILURES) return
        // Already paused: requests sent before it and failing now don't make it longer.
        if (until > now() && !probing) return
        val pause = PAUSES_MS[minOf(pauses, PAUSES_MS.size - 1)]
        pauses++
        probing = false
        until = now() + pause
        com.music.bitchord.data.DebugLog.d("BitChord", "pCloud isn't answering ($why): left alone for ${pause / 1000} s, the copies here are used")
    }

    /** The network changed, or you asked by hand: the next request is sent whatever happened before. */
    @Synchronized
    fun reset() {
        failures = 0
        pauses = 0
        until = 0L
        probing = false
    }
}
