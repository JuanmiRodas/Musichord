package com.music.bitchord.ui.components

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.Http
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.playback.AudioCache

/**
 * BitChord Audio: a song listened to before it is chosen, in a player of its own: nothing of it
 * goes in the queue, the history or the notification. [onStart] is told when it is about to sound,
 * to stop the app's own music. Main thread only, like ExoPlayer.
 */
@OptIn(UnstableApi::class)
class SongPreview(private val context: Context, private val onStart: () -> Unit) {

    /** The song loaded; null when none is. */
    var id by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set

    private var player: ExoPlayer? = null

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }

        override fun onPlaybackStateChanged(state: Int) {
            loading = state == Player.STATE_BUFFERING
            if (state == Player.STATE_READY) durationMs = player?.duration?.takeIf { it > 0 } ?: 0L
        }

        override fun onPlayerError(error: PlaybackException) {
            TrackLog.w("BitChord", "preview of $id failed: ${error.errorCodeName} ${error.cause?.message}")
            failed = true
            loading = false
        }
    }

    /** [song] played from its start; the one already loaded goes on or stops. */
    fun toggle(song: Song) {
        val exo = player ?: ExoPlayer.Builder(context).build().also {
            it.setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false,
            )
            it.addListener(listener)
            player = it
        }
        if (id == song.videoId && !failed) {
            when {
                exo.playWhenReady && exo.playbackState != Player.STATE_ENDED -> exo.pause()
                else -> {
                    if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
                    onStart()
                    exo.play()
                }
            }
            return
        }
        exo.stop()
        id = song.videoId
        failed = false
        positionMs = 0
        durationMs = 0
        val source = sourceOf(song)
        if (source == null) { failed = true; return }
        loading = true
        onStart()
        exo.setMediaSource(source)
        exo.prepare()
        exo.play()
    }

    private fun sourceOf(song: Song): MediaSource? {
        val id = song.videoId
        val file = WebDavConfig.fileUrlOf(id)
        return when {
            // The shared client signs in to pCloud on its own.
            file != null -> DefaultMediaSourceFactory(OkHttpDataSource.Factory(Http.client)).createMediaSource(MediaItem.fromUri(file))
            id.startsWith("content://") || id.startsWith("file://") ->
                DefaultMediaSourceFactory(context).createMediaSource(MediaItem.fromUri(Uri.parse(id)))
            LocalLikes.isYouTubeId(id) -> AudioCache.opusShareSource(id)?.let { (factory, uri) ->
                DefaultMediaSourceFactory(factory).createMediaSource(MediaItem.fromUri(uri))
            }
            else -> null
        }
    }

    fun seekTo(ms: Long) {
        player?.seekTo(ms)
        positionMs = ms
    }

    /** Read a few times a second while something plays. */
    fun tick() { player?.takeIf { it.isPlaying }?.let { positionMs = it.currentPosition } }

    fun stop() {
        player?.stop()
        id = null
        failed = false
        loading = false
    }

    fun release() {
        player?.release()
        player = null
        id = null
    }
}
