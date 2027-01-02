package com.music.bitchord.playback

import com.music.bitchord.data.covers.CoverOverrides
import com.music.bitchord.data.sources.SongOrigins

/**
 * BitChord Audio: keeps the decoded duration (in seconds) of recently played tracks
 * in a small bounded LRU so cover overrides, album resolution and canvas matching
 * can distinguish versions (e.g. a 4:02 demo vs a 3:52 studio cut) even when the
 * queue row arrived without `durationText`.
 */
object LiveTrackDuration {

    private const val MAX = 64
    private const val MAX_DURATION_MS = 24L * 3600L * 1000L

    private val durations = object : LinkedHashMap<String, Int>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean =
            size > MAX
    }

    fun record(videoId: String?, durationMs: Long) {
        if (videoId.isNullOrBlank() || durationMs <= 0L || durationMs > MAX_DURATION_MS) return
        val sec = (durationMs / 1000L).toInt().takeIf { it > 0 } ?: return
        val updated = ArrayList<String>(2)
        if (put(videoId, sec)) updated += videoId
        val originId = runCatching { SongOrigins.originOf(videoId)?.videoId }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != videoId }
        if (originId != null && put(originId, sec)) updated += originId
        for (id in updated) {
            runCatching { CoverOverrides.onDurationKnown(id) }
        }
    }

    private fun put(id: String, sec: Int): Boolean = synchronized(durations) {
        val prev = durations.put(id, sec)
        prev != sec
    }

    fun secondsOf(videoId: String?): Int? {
        if (videoId.isNullOrBlank()) return null
        return synchronized(durations) { durations[videoId] }
    }

    internal fun clear() {
        synchronized(durations) { durations.clear() }
    }
}
