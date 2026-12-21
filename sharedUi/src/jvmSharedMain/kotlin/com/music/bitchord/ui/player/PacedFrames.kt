package com.music.bitchord.ui.player

import androidx.compose.runtime.withFrameNanos

/** A little under 1/60 s, so a 60 Hz screen never misses a frame by a rounding. */
private const val SLOT_NANOS = 16_000_000L

/**
 * BitChord Audio: [block] for ever, on the screen's frames but at most some 60 times a second.
 * For what moves the whole time music plays (the waves, the sung words): on a 120 Hz screen it
 * drew the player twice as often as the eye needs. Everything paced this way moves on the same
 * frames, so the ones in between are not drawn at all.
 */
internal suspend fun pacedFrames(block: (Long) -> Unit): Nothing {
    var slot = Long.MIN_VALUE
    while (true) withFrameNanos { now ->
        val at = now / SLOT_NANOS
        if (at != slot) {
            slot = at
            block(now)
        }
    }
}
