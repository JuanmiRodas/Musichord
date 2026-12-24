package com.music.bitchord.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl

internal const val VIDEO_BYTES = 32 * 1024 * 1024
internal const val CANVAS_BYTES = 12 * 1024 * 1024

/**
 * BitChord Audio: how far a picture without sound is read ahead: half a minute, and never more
 * than [bytes]. ExoPlayer's own rule reads 50 seconds and up to 125 MB for each video, held in
 * the app's 512 MB; a big video or two and the music's own data took most of it.
 */
@OptIn(UnstableApi::class)
internal fun pictureLoadControl(bytes: Int): DefaultLoadControl = DefaultLoadControl.Builder()
    .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
    .setTargetBufferBytes(bytes)
    .setPrioritizeTimeOverSizeThresholds(false)
    .build()
