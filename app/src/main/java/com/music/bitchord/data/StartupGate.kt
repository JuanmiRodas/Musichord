package com.music.bitchord.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * BitChord Audio: work that can wait for the music. Set the first time sound comes out of
 * the speaker in this process; start-up work that isn't needed to play (YouTube Music's
 * home page) waits for it, or for [MAX_WAIT_MS] when nothing is going to play.
 */
object StartupGate {
    private const val MAX_WAIT_MS = 4_000L
    private val played = MutableStateFlow(false)

    fun playing() {
        played.value = true
    }

    suspend fun awaitMusic(atMostMs: Long = MAX_WAIT_MS) {
        withTimeoutOrNull(atMostMs) { played.first { it } }
    }
}
