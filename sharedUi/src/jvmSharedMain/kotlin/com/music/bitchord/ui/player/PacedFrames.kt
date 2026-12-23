package com.music.bitchord.ui.player

import androidx.compose.runtime.withFrameNanos

/** A little under 1/60 s, so a 60 Hz screen never misses a frame by a rounding. */
private const val SLOT_NANOS = 16_000_000L

/** BitChord Audio: whether what only decorates should move less: the phone is hot, or saving battery. */
object MotionBudget {
    @Volatile var light: Boolean = false
}

/**
 * BitChord Audio: [block] for ever, on the screen's frames but at most some 60 times a second.
 * For what moves the whole time music plays (the waves, the sung words): on a 120 Hz screen it
 * drew the player twice as often as the eye needs. Everything paced this way moves on the same
 * frames, so the ones in between are not drawn at all.
 *
 * [every]: only one in so many of those frames (4: some 15 a second); half as many while
 * [MotionBudget.light].
 */
internal suspend fun pacedFrames(every: Int = 1, block: (Long) -> Unit): Nothing {
    var slot = Long.MIN_VALUE
    while (true) withFrameNanos { now ->
        val at = pacedSlot(now, every, MotionBudget.light)
        if (at != slot) {
            slot = at
            block(now)
        }
    }
}

/** Which turn [now] falls in: a frame is drawn when it changes. */
internal fun pacedSlot(now: Long, every: Int, light: Boolean): Long =
    now / SLOT_NANOS / (if (light) every * 2 else every)
