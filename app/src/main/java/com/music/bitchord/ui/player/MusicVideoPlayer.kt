package com.music.bitchord.ui.player

import android.content.Context
import android.view.TextureView
import android.view.ViewGroup
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.metrolist.innertubex.extraction.StreamResolveException
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.InnerTubeXResolver
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.ChunkedDataSource
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.playback.toSong
import com.music.bitchord.ui.rememberIsForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A music video's picture, the way the web player's videoDeck plays one: a
 * second ExoPlayer, video only and silent, held to the main player's clock.
 *
 * The audio is untouched — it stays in [com.music.bitchord.playback.PlaybackService]
 * with everything that runs on it (the cache, the EQ, crossfade, Listen
 * Together) — and stays the clock. The picture follows it: its rate nudged a
 * few percent for small drift, a seek for a large one. It streams only while a
 * surface wants it, so a music video playing with the screen off or the player
 * shut costs no more data than the song.
 *
 * Surfaces take turns holding the one decoder, the last one mounted in front —
 * the full player over the mini player, the landscape player over either — as
 * only one of them is ever on screen at a time.
 */
@OptIn(UnstableApi::class)
object MusicVideoEngine {

    private const val TAG = "MusicVideo"

    /** Past this the picture jumps to the audio; under it, its rate is nudged. */
    private const val SEEK_DRIFT_MS = 450L
    private const val IGNORE_DRIFT_MS = 25L
    private const val SYNC_EVERY_MS = 250L

    /** No second seek inside this, while the first is still landing. */
    private const val SEEK_COOLDOWN_MS = 1_500L
    private const val MAPPED_SEEK_DRIFT_MS = 1_200L
    private const val MAPPED_SEEK_COOLDOWN_MS = 5_000L

    /** How long the picture outlives its last surface: a rotation, a sheet reopened. */
    private const val RELEASE_GRACE_MS = 4_000L
    private const val PLAYER_KEPT_MS = 60_000L

    /** Bounded ranges, for the same reason as the audio — see [ChunkedDataSource]. */
    private const val CHUNK_BYTES = 1L * 1024 * 1024
    private val fileRetries = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** A googlevideo URL lives about six hours; a resolved stream is reused well inside that. */
    private const val STREAM_TTL_MS = 60 * 60 * 1000L

    private val scope = MainScope()

    private var controller: Player? = null
    private var player: ExoPlayer? = null
    private class Surface(val view: TextureView, val priority: Int)

    private val surfaces = ArrayList<Surface>()

    /** The surface in front: the highest priority, the latest of equals. */
    private fun top(): TextureView? = surfaces.lastOrNull { s -> surfaces.none { it.priority > s.priority } }?.view

    /** The video loaded (or loading) into [player]. */
    private var loadedId: String? = null

    /** BitChord Audio: the video [loadedId] names, and the track it is shown for. */
    private var loadedRef: com.music.bitchord.data.video.VideoRef? = null
    private var loadedFor: String? = null

    /** BitChord Audio: what to show for the playing track — its own video, or video mode's. */
    private data class Want(val mediaId: String, val ref: com.music.bitchord.data.video.VideoRef)
    private var loadJob: Job? = null
    private var syncJob: Job? = null
    private var releaseJob: Job? = null
    private var lastSeekAt = 0L
    private var seekStartedAt = 0L

    /** How far ahead of the audio a seek is aimed: what the last one took to land. */
    private var seekLeadMs = 250L

    /** Resolved streams by video: the stream, the height it was asked at, and when. */
    private val streams = LinkedHashMap<String, Triple<InnerTubeXResolver.VideoStream, Int, Long>>()

    /**
     * Tracks with no picture to show, so a track change back to one doesn't ask
     * again — until the session changes, which can open an age gate.
     */
    private val noPicture = HashSet<String>()

    /** Videos the age gate stopped, asked as age-restricted from the start. */
    private val ageGated = HashSet<String>()

    /** Clients whose picture googlevideo refused mid-playback, by video. */
    private val refused = HashMap<String, MutableSet<String>>()

    /** The client that minted the loaded picture, for [refused]. */
    private var loadedProfile: String? = null

    init {
        // Signing in is what opens an age gate, so every "no picture" verdict
        // and every URL minted for the old session is owed a fresh ask.
        scope.launch {
            InnerTubeXResolver.sessionGeneration.drop(1).collect {
                noPicture.clear()
                streams.clear()
                refused.clear()
                refresh()
            }
        }
        // Turning audio only on drops a picture already showing; turning it
        // off lets the current video's picture load.
        scope.launch {
            AppSettings.audioOnly.drop(1).collect { refresh() }
        }
        scope.launch {
            AppSettings.preferMusicOnly.drop(1).collect { refresh() }
        }
        // BitChord Audio: video mode turned on or off, or a video found for a track.
        scope.launch {
            com.music.bitchord.data.video.VideoMode.on.drop(1).collect {
                askVideoMode()
                refresh()
            }
        }
        scope.launch {
            com.music.bitchord.data.video.VideoMode.ready.drop(1).collect { refresh() }
        }
        scope.launch {
            // The video's sound is loaded with its picture in video mode
            // (silent), so switching to it is a change of volumes, not a
            // reload — a reload had to ask YouTube again, and lost the
            // picture whenever YouTube refused the second time.
            com.music.bitchord.data.video.VideoMode.originalAudio.drop(1).collect {
                // The sound rides along only while asked for (a second stream
                // to open made every video slower to start). Switching it on
                // rebuilds the picture from the stream already found — not
                // asking YouTube again, which is what lost it before.
                // A file (pCloud, AnimeThemes, VK) carries its sound with its picture: only its
                // track is turned on. It was left off, and the switch gave silence.
                when (loadedRef?.site) {
                    com.music.bitchord.data.video.VideoRef.Site.YOUTUBE -> reloadKeepingFrame()
                    com.music.bitchord.data.video.VideoRef.Site.BILIBILI, null -> Unit
                    else -> player?.let { hearFile(it) }
                }
                applySound()
            }
        }
    }

    private val _shownVideoId = MutableStateFlow<String?>(null)

    /** The video whose frames are on screen now, once its first one has landed. */
    val shownVideoId: StateFlow<String?> = _shownVideoId.asStateFlow()

    private val _frameOn = MutableStateFlow<TextureView?>(null)

    /** The surface the last frame was drawn to. */
    internal val frameOn: StateFlow<TextureView?> = _frameOn.asStateFlow()

    private val _quality = MutableStateFlow(MusicVideoQualityUi())

    /** The heights the loaded video offers, the held one, and the one on screen. */
    val quality: StateFlow<MusicVideoQualityUi> = _quality.asStateFlow()

    private var prefs: android.content.SharedPreferences? = null
    private var appContext: Context? = null

    /** What the loaded stream was asked for, so a failed high one can step down once. */
    private var loadedCap = 0

    /** Videos whose held height wouldn't decode here, played at [AUTO_HEIGHT] instead. */
    private val stepDown = HashSet<String>()

    private val _playing = MutableStateFlow(false)

    /** Whether the audio the picture follows is playing — what keeps the screen awake. */
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _aspect = MutableStateFlow(16f / 9f)

    /** The picture's width over its height. */
    val aspect: StateFlow<Float> = _aspect.asStateFlow()

    private val controllerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            askVideoMode()
            refresh()
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _playing.value = isPlaying
            sync()
        }
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) = sync()
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            // A seek on the audio: follow it at once rather than on the next tick.
            lastSeekAt = 0L
            sync()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            frameWatch?.cancel()
            if (preparedAt > 0L) TrackLog.d(TAG, "video: first frame ${System.currentTimeMillis() - preparedAt}ms after it was found", about = loadedId)
            preparedAt = 0L
            holdFrame = false
            holdJob?.cancel()
            _frameOn.value = top()
            _shownVideoId.value = loadedFor
            applySound()
            startAlign()
            startLooks()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val width = videoSize.width * videoSize.pixelWidthHeightRatio
            if (width > 0f && videoSize.height > 0) {
                _aspect.value = width / videoSize.height
                _quality.value = _quality.value.copy(activeHeight = videoSize.height)
            }
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) = applySound()

        override fun onPlaybackStateChanged(playbackState: Int) {
            applySound()
            if (playbackState == Player.STATE_READY && _dip.value) {
                scope.launch {
                    delay(120)
                    _dip.value = false
                }
            }
            if (playbackState == Player.STATE_READY && seekStartedAt > 0L) {
                val took = System.currentTimeMillis() - seekStartedAt
                seekLeadMs = ((seekLeadMs + took) / 2).coerceIn(0L, 1_500L)
                seekStartedAt = 0L
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val id = loadedId ?: return
            val status = (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
            TrackLog.w(TAG, "video: playback failed at ${loadedCap}p (${error.errorCodeName}${status?.let { ", HTTP $it" } ?: ""})", about = id)
            streams.remove(id)
            val ref = loadedRef
            val forId = loadedFor
            // BitChord Audio: AnimeThemes' videos play from the phone: this is a copy that can't
            // be read or decoded. Tried once more, then the song's next video.
            if (ref?.site == com.music.bitchord.data.video.VideoRef.Site.ANIMETHEMES && forId != null) {
                // Still arriving: its load job is waiting for the whole of it, or for its failure.
                if (arriving) return
                if ((midRetries.merge(id, 1, Int::plus) ?: 1) <= 1) {
                    reload()
                    return
                }
                appContext?.let { com.music.bitchord.data.video.ThemeFiles.drop(it, com.music.bitchord.data.video.AnimeThemes.videoOf(ref.id)) }
                noPicture += id
                unload()
                com.music.bitchord.data.video.VideoMode.failed(forId, ref)
                return
            }
            // BitChord Audio: a file elsewhere (pCloud) turned away for now (too
            // many requests, a busy server): asked again, twice, after a pause.
            if (!com.music.bitchord.data.LocalLikes.isYouTubeId(id) && (status == null || status == 429 || status >= 500)) {
                val tries = fileRetries.merge(id, 1, Int::plus) ?: 1
                if (tries <= 2) {
                    scope.launch {
                        delay(if (tries == 1) 3_000L else 10_000L)
                        if (loadedId == id) reload()
                    }
                    return
                }
            }
            // googlevideo turned this client's URL away: the next client in
            // InnerTubeX's catalog gets a turn, as the audio's probe does.
            val profile = loadedProfile
            if (profile != null && isRefusal(error)) {
                val skip = refused.getOrPut(id) { HashSet() }
                if (skip.add(profile) && skip.size <= MAX_REFUSED_CLIENTS) {
                    TrackLog.w(TAG, "video: $profile refused; asking the next client", about = id)
                    InnerTubeXResolver.onVideoRefused()
                    reload()
                    return
                }
            }
            // Above 1080p YouTube serves VP9 and AV1, which not every phone
            // decodes: one more try on the H.264 ladder before giving up.
            if (loadedCap > AUTO_HEIGHT && stepDown.add(id)) {
                reload()
                return
            }
            // BitChord Audio: a stream cut off mid-video (the connection dropped, a read timed
            // out, the address expired): found again and picked up where the song is, a few
            // times, instead of the picture stopping there for the rest of the song.
            val network = error.errorCode in PlaybackException.ERROR_CODE_IO_UNSPECIFIED..PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
                error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
            if (network) {
                val tries = midRetries.merge(id, 1, Int::plus) ?: 1
                if (tries <= 3) {
                    TrackLog.w(TAG, "video: stream dropped (${error.errorCodeName}); finding it again (try $tries)", about = id)
                    scope.launch {
                        delay(1_000L * tries)
                        if (loadedId == id) reload()
                    }
                    return
                }
            }
            noPicture += id
            unload()
        }
    }

    /** Streams found again after dropping mid-video, per video. */
    private val midRetries = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** The app's MediaController, whose position the picture follows. Main thread. */
    fun attach(controller: Player?) {
        if (this.controller === controller) return
        this.controller?.removeListener(controllerListener)
        this.controller = controller
        controller?.addListener(controllerListener)
        _playing.value = controller?.isPlaying == true
        askVideoMode()
        refresh()
    }

    /**
     * Puts the picture on [view] until the returned release is called, unless
     * a surface of higher [priority] holds it — the full player's outranks the
     * mini player's, whichever was mounted last. Main thread.
     */
    internal fun claim(view: TextureView, priority: Int): () -> Unit {
        releaseJob?.cancel()
        surfaces.removeAll { it.view === view }
        surfaces += Surface(view, priority)
        val app = view.context.applicationContext
        appContext = app
        com.music.bitchord.data.video.VideoMode.onAheadReady = { ref -> scope.launch { prewarm(ref) } }
        if (prefs == null) {
            prefs = app.getSharedPreferences("music_video", Context.MODE_PRIVATE).also { stored ->
                val held = stored.getInt(KEY_QUALITY, 0).takeIf { it > 0 }
                _quality.value = _quality.value.copy(held = held)
            }
        }
        val exo = ensurePlayer(app)
        if (top() === view) {
            _frameOn.value = null
            exo.setVideoTextureView(view)
            repaint()
        }
        refresh()
        return release@{
            val wasTop = top() === view
            surfaces.removeAll { it.view === view }
            if (!wasTop) return@release
            if (_frameOn.value === view) _frameOn.value = null
            val next = top()
            if (next != null) {
                exo.setVideoTextureView(next)
                repaint()
            } else {
                exo.clearVideoTextureView(view)
                releaseJob = scope.launch {
                    delay(RELEASE_GRACE_MS)
                    if (surfaces.isEmpty()) unload()
                    // BitChord Audio: nobody watching for a while: the whole player goes, not
                    // only its video. The next picture makes another.
                    delay(PLAYER_KEPT_MS)
                    if (surfaces.isEmpty()) {
                        player?.release()
                        player = null
                    }
                }
            }
        }
    }

    private fun ensurePlayer(context: Context): ExoPlayer = player ?: ExoPlayer.Builder(context)
        .setLoadControl(pictureLoadControl(VIDEO_BYTES))
        .build()
        .apply {
            volume = 0f
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            addListener(playerListener)
        }
        .also { player = it }

    /** A paused decoder handed a new surface draws nothing until asked to. */
    private fun repaint() {
        val exo = player ?: return
        if (!exo.playWhenReady && exo.playbackState != Player.STATE_IDLE) {
            exo.seekTo(exo.currentPosition)
        }
    }

    /** The track the picture should be of: the controller's, when it is a music video. */
    private fun wanted(): Want? {
        val song = controller?.currentMediaItem?.toSong() ?: return null
        // BitChord Audio: video mode — your choice, so neither audio only nor
        // music-only playback keeps the picture away.
        if (com.music.bitchord.data.video.VideoMode.on.value) {
            com.music.bitchord.data.video.VideoMode.cached(song.videoId)
                ?.takeIf { it.key !in noPicture }
                ?.let { return Want(song.videoId, it) }
        }
        // BitChord Audio: with audio only on, no picture is ever fetched or
        // decoded — not for a video still waiting to be swapped for its
        // release, and not for one the listener switched to by hand.
        if (AppSettings.audioOnly.value) return null
        return song.takeIf {
            it.isVideo && it.videoId !in noPicture && MusicOnlyPlayback.showsPicture(it.videoId)
        }?.let { Want(it.videoId, com.music.bitchord.data.video.VideoRef(com.music.bitchord.data.video.VideoRef.Site.YOUTUBE, it.videoId)) }
    }

    /** BitChord Audio: in video mode, the playing track's video is looked up as it starts. */
    private fun askVideoMode() {
        if (!com.music.bitchord.data.video.VideoMode.on.value) return
        val audio = controller ?: return
        val song = audio.currentMediaItem?.toSong() ?: return
        com.music.bitchord.data.video.VideoMode.request(song)
        audio.nextMediaItemIndex.takeIf { it != androidx.media3.common.C.INDEX_UNSET }
            ?.let { runCatching { audio.getMediaItemAt(it) }.getOrNull()?.toSong() }
            ?.let { com.music.bitchord.data.video.VideoMode.request(it, ahead = true) }
    }

    private fun refresh() {
        val want = if (surfaces.isEmpty()) null else wanted()
        if (want == null) {
            // The picture is kept through the grace period after its last
            // surface goes; a track change to one with none drops it now.
            if (surfaces.isNotEmpty() || wanted()?.ref?.key != loadedId) unload()
            return
        }
        if (want.ref.key == loadedId) {
            if (loadedFor != want.mediaId) {
                loadedFor = want.mediaId
                if (_shownVideoId.value != null) _shownVideoId.value = want.mediaId
            }
            startSync()
            return
        }
        load(want.ref, want.mediaId)
    }

    /** BitChord Audio: the picture shown matched to the song again, from scratch. */
    fun resync() {
        val ref = loadedRef ?: return
        val forId = loadedFor ?: return
        com.music.bitchord.playback.smart.VideoAligner.forget(forId, ref.key)
        loadedId?.let { com.music.bitchord.playback.smart.VideoAligner.forget(forId, it) }
        com.music.bitchord.playback.smart.VideoAligner.forget(forId, ref.key + BEYOND)
        reload()
    }

    /**
     * BitChord Audio: while the picture is rebuilt only for its sound, the last frame stays
     * on screen (no fade to the cover) until the rebuilt one's first frame lands — or 8 s.
     */
    @Volatile private var holdFrame = false
    private var holdJob: Job? = null

    private fun reloadKeepingFrame() {
        if (_shownVideoId.value == null) { reload(); return }
        holdFrame = true
        holdJob?.cancel()
        holdJob = scope.launch {
            delay(8_000)
            if (holdFrame) {
                holdFrame = false
                _shownVideoId.value = null
                _frameOn.value = null
            }
        }
        reload()
    }

    private fun reload() {
        val ref = loadedRef ?: return
        val forId = loadedFor ?: return
        load(ref, forId)
    }

    /**
     * BitChord Audio: where the picture should be for the audio at [audioMs]:
     * through YouTube's own song→video time map when video mode has one.
     */
    /** BitChord Audio: the measured (or rebuilt) timeline of the video shown, if any. */
    private fun currentTimeline(): com.music.bitchord.playback.smart.VideoAligner.Timeline? {
        val ref = loadedRef ?: return null
        val forId = loadedFor ?: return null
        if (ref.key == forId) return null
        val official = com.music.bitchord.data.video.VideoMode.timeMap(forId, ref)
            ?: return com.music.bitchord.playback.smart.VideoAligner.timeline(forId, ref.key)
        if (official.coverage(songLength()) >= COVERED) return null
        return com.music.bitchord.playback.smart.VideoAligner.timeline(forId, ref.key + BEYOND)
    }

    /**
     * YouTube Music's map of a video that is a short cut of the song may cover less than half of
     * it. Under this much, the rest is measured too, and kept (as the video's key + [BEYOND]) if
     * that finds more of the song in the video.
     */
    private const val COVERED = 0.75f
    private const val BEYOND = "~whole"

    /** The playing song's length in ms; 0 when it isn't known. */
    private fun songLength(): Long = controller?.duration?.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L

    private fun videoPosition(audioMs: Long): Long {
        val ref = loadedRef ?: return audioMs
        val forId = loadedFor ?: return audioMs
        if (ref.key == forId) return audioMs
        val vm = com.music.bitchord.data.video.VideoMode
        val measured = currentTimeline()
        if (measured == null) vm.timeMap(forId, ref)?.let { return it.follow(audioMs, player?.duration?.takeIf { l -> l != C.TIME_UNSET && l > 0L }) }
        // Measured: the song's notes found in the video's own sound — a live
        // take, another cut (see [VideoAligner]).
        measured?.let { return it.map(audioMs) }
        // No pairing from YouTube: the song runs through the video minus the
        // parts SponsorBlock marks as not music (intros, skits, dialogue).
        val plain = if (ref.site == com.music.bitchord.data.video.VideoRef.Site.YOUTUBE) vm.skipNonMusic(ref.id, audioMs) else audioMs
        // BitChord Audio: a TV-size opening under the whole song starts again when it ends, also
        // before (or without) the measured timeline, which syncs each part when it arrives.
        return player?.duration?.takeIf { it != C.TIME_UNSET && it > 0L && startsAgain(ref, it) }?.let { plain % it } ?: plain
    }

    /** Whether a video [lengthMs] long is a short cut of the song, to be looped under it. */
    private fun startsAgain(ref: com.music.bitchord.data.video.VideoRef, lengthMs: Long): Boolean {
        if (ref.site == com.music.bitchord.data.video.VideoRef.Site.ANIMETHEMES) return true
        val song = controller?.duration?.takeIf { it != C.TIME_UNSET && it > 0L } ?: return false
        return lengthMs < song * 0.6
    }

    /** Whether the video shown goes round under the song instead of running out before it. */
    private fun loops(lengthMs: Long): Boolean {
        val ref = loadedRef ?: return false
        val forId = loadedFor ?: return false
        if (ref.key == forId) return false
        currentTimeline()?.let { return it.loopMs > 0 }
        com.music.bitchord.data.video.VideoMode.timeMap(forId, ref)?.let { map ->
            // Its last seconds shown on the way round to its start are not its end.
            return map.comesRound(controller?.currentPosition ?: 0L)
        }
        return startsAgain(ref, lengthMs)
    }

    /**
     * BitChord Audio: how the video on screen looks — black bars above and
     * below the picture (the album-square view zooms past them) and text
     * burnt into its bottom (subtitles, credits: the lyrics' shade deepens).
     * Read off small copies of the frames on screen, a sample every 1.5 s
     * while it plays; settled after enough samples, and kept per video.
     */
    private var looksJob: Job? = null

    private fun startLooks() {
        val key = loadedId ?: return
        looksJob?.cancel()
        val known = com.music.bitchord.data.video.VideoMode.looksOf(key)
        com.music.bitchord.data.video.VideoMode.showLooks(known)
        com.music.bitchord.data.video.VideoMode.showingVideo(key)
        // BitChord Audio: read all through the video, not only its first seconds — subtitles
        // and credits come and go, and a reading taken in an intro without any (the log: most
        // videos "level 0.00", kept for good) left the lyrics without their shade. The bars
        // settle from the first samples; the text is followed over the last ~12 seconds, the
        // shade deepening while there is text and easing when it's gone.
        looksJob = scope.launch {
            val tops = ArrayList<Float>()
            val bottoms = ArrayList<Float>()
            val recent = ArrayDeque<FrameRead>()
            var seen = 0
            var savedLevel = known?.textLevel ?: -1f
            while (loadedId == key) {
                delay(2_000)
                if (player?.isPlaying != true) continue
                val bitmap = runCatching { top()?.getBitmap(192, 108) }.getOrNull() ?: continue
                val sample = withContext(Dispatchers.Default) { runCatching { readFrame(bitmap) }.getOrNull() }
                bitmap.recycle()
                sample ?: continue
                seen++
                if (tops.size < 14) { tops += sample.barTop; bottoms += sample.barBottom }
                recent.addLast(sample)
                if (recent.size > 6) recent.removeFirst()
                if (seen < 3) continue
                val busy = recent.count { it.text }
                val dense = recent.sumOf { it.density.toDouble() }.toFloat() / recent.size
                val looks = com.music.bitchord.data.video.VideoMode.Looks(
                    // Bars: what is black in every frame (the least seen), not the usual — a dark
                    // scene read as bars zoomed into pictures that have none. Kept once known.
                    barTop = known?.barTop ?: if (tops.size < 6) 0f else tops.minOrNull() ?: 0f,
                    barBottom = known?.barBottom ?: if (bottoms.size < 6) 0f else bottoms.minOrNull() ?: 0f,
                    busyBottom = busy * 3 >= recent.size,
                    textLevel = ((busy.toFloat() / recent.size) * (dense / 0.04f)).coerceIn(0f, 1f),
                )
                com.music.bitchord.data.video.VideoMode.showLooks(looks)
                // Kept: the bars once settled, and the most text the video has shown, so it
                // starts shaded next time.
                if ((seen == 14 && savedLevel < 0f) || looks.textLevel > savedLevel + 0.1f) {
                    savedLevel = maxOf(savedLevel, looks.textLevel)
                    com.music.bitchord.data.video.VideoMode.saveLooks(key, looks.copy(textLevel = savedLevel, busyBottom = looks.busyBottom || savedLevel >= 0.3f))
                }
            }
        }
    }

    private class FrameRead(val barTop: Float, val barBottom: Float, val text: Boolean, val density: Float)

    /** One frame: its black rows at the top and bottom, and white-on-dark edges in its bottom third. */
    private fun readFrame(b: android.graphics.Bitmap): FrameRead? {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        fun lum(c: Int): Int = (((c shr 16) and 0xff) * 299 + ((c shr 8) and 0xff) * 587 + (c and 0xff) * 114) / 1000
        var total = 0L
        for (c in px) total += lum(c)
        if (total / px.size < 14) return null // a fade to black says nothing
        // A letterbox row: almost all of it black — titles or credits written
        // on the bar (white letters) don't stop it counting as the bar.
        fun rowBlack(y: Int): Boolean {
            var sum = 0
            var dark = 0
            for (x in 0 until w) {
                val l = lum(px[y * w + x])
                sum += l
                if (l < 30) dark++
            }
            return sum / w < 45 && dark * 100 >= w * 85
        }
        var top = 0
        while (top < h / 3 && rowBlack(top)) top++
        var bottom = 0
        while (bottom < h / 3 && rowBlack(h - 1 - bottom)) bottom++
        // Text: bright pixels with a dark neighbour, in the bottom third of the picture itself.
        val from = (h - bottom) - (h - top - bottom) / 3
        var edges = 0
        var count = 0
        for (y in from until h - bottom - 1) for (x in 0 until w - 1) {
            val l = lum(px[y * w + x])
            count++
            if (l > 200 && (lum(px[y * w + x + 1]) < 90 || lum(px[(y + 1) * w + x]) < 90)) edges++
        }
        val density = if (count > 0) edges.toFloat() / count else 0f
        return FrameRead(top.toFloat() / h, bottom.toFloat() / h, density > 0.012f, density)
    }

    /** BitChord Audio: the sync measurement waiting for the picture to be up — see [VideoAligner]. */
    private var pendingAlign: (() -> Unit)? = null
    private var alignJob: Job? = null

    private fun startAlign() {
        val go = pendingAlign ?: return
        pendingAlign = null
        alignJob?.cancel()
        go()
    }

    private val _dip = MutableStateFlow(false)

    /**
     * BitChord Audio: a jump of the picture blended rather than cut — the frame on screen
     * held over the video while it seeks, then faded out over the new place.
     */
    class Blend(val frame: android.graphics.Bitmap, val fading: Boolean, val id: Long)
    private val _blend = MutableStateFlow<Blend?>(null)
    val blend: StateFlow<Blend?> = _blend.asStateFlow()
    private var blendIds = 0L

    /** Seeks [exo] to [targetMs] behind a snapshot of the frame showing; false when there is none. */
    private fun blendTo(exo: ExoPlayer, targetMs: Long): Boolean {
        val view = top() ?: return false
        if (_shownVideoId.value == null || view.width <= 0) return false
        val frame = runCatching { view.getBitmap((view.width / 2).coerceAtLeast(1), (view.height / 2).coerceAtLeast(1)) }.getOrNull()
            ?: return false
        val id = ++blendIds
        _blend.value = Blend(frame, fading = false, id = id)
        seek(exo, targetMs)
        scope.launch {
            // Faded out once the new place is showing (or after a moment regardless).
            val until = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < until && exo.playbackState != Player.STATE_READY) delay(30)
            delay(120)
            if (_blend.value?.id != id) return@launch
            _blend.value = Blend(frame, fading = true, id = id)
            delay(700)
            if (_blend.value?.id == id) _blend.value = null
        }
        return true
    }

    /** Where the audio was at the last sync: a rebuilt video's jumps are taken as they're crossed. */
    private var lastAudioAt = -1L

    /**
     * BitChord Audio: the video ran out before the song — a shorter cut. The
     * song's id and where in it (audio ms) the picture ended; the player goes
     * back to its cover or visualizer from there, and the video comes back if
     * the song is taken back before that point. Kept past an unload, so a
     * player that let go of the picture doesn't reload it just to end again.
     */
    private var endsAt: Pair<String, Long>? = null
    private val _over = MutableStateFlow(false)
    val over: StateFlow<Boolean> = _over.asStateFlow()
    private var overJob: Job? = null

    private fun markEnded(forId: String, audioMs: Long) {
        val known = endsAt
        if (known != null && known.first == forId && known.second <= audioMs) return
        endsAt = forId to audioMs
        TrackLog.i(TAG, "video: ended before the song, at ${audioMs / 1000}s — back to the cover", about = forId)
        _over.value = true
        if (overJob?.isActive == true) return
        overJob = scope.launch {
            while (isActive) {
                val end = endsAt ?: run { _over.value = false; null } ?: break
                val audio = controller
                val playingId = audio?.currentMediaItem?.toSong()?.videoId
                if (audio == null || playingId != end.first) {
                    endsAt = null
                    _over.value = false
                    break
                }
                _over.value = audio.currentPosition >= end.second - 150L
                delay(300)
            }
        }
    }

    /**
     * BitChord Audio: true for the moment the picture jumps to a new place
     * (a sync found later, a large drift) — the surface fades through it.
     */
    val dip: StateFlow<Boolean> = _dip.asStateFlow()

    /** BitChord Audio: the video's own sound in place of the song's — see [VideoMode.originalAudio]. */
    private var videoSound = false

    /** A file's own sound decoded only while it is asked for. */
    private fun hearFile(exo: ExoPlayer) {
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !com.music.bitchord.data.video.VideoMode.originalAudio.value)
            .build()
    }

    private fun applySound() {
        // The song is silenced only once the video has sound to give: one still loading, or
        // with no sound of its own, leaves the song playing. After that a rebuffer doesn't
        // bring the song back for an instant.
        val exo = player
        val want = com.music.bitchord.data.video.VideoMode.originalAudio.value &&
            com.music.bitchord.data.video.VideoMode.on.value && loadedRef != null && loadedFor != null &&
            exo != null && exo.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO) &&
            (videoSound || exo.playbackState == Player.STATE_READY)
        if (want == videoSound) return
        videoSound = want
        player?.volume = if (want) 1f else 0f
        controller?.volume = if (want) 0f else 1f
        TrackLog.d(TAG, "video: ${if (want) "the video's own sound" else "the song's sound"}")
    }

    /**
     * Holds the picture at [height] from now on, or lets it choose with null —
     * the web player's quality box. The playing video reloads at once, at the
     * moment the audio is at.
     */
    fun setQuality(height: Int?) {
        prefs?.edit()?.apply {
            if (height == null) remove(KEY_QUALITY) else putInt(KEY_QUALITY, height)
        }?.apply()
        _quality.value = _quality.value.copy(held = height)
        val id = loadedId ?: return
        streams.remove(id)
        stepDown.remove(id)
        reload()
    }

    /** The height asked for: the held one, else what Auto opens at for this connection. */
    private fun capFor(videoId: String): Int {
        val metered = AppSettings.meteredConnection.value == true
        // BitChord Audio: 720p by default — the picture behind a song on a phone; it starts
        // in a fraction of the time 1080p takes. Held qualities are kept as chosen.
        val auto = if (metered) METERED_HEIGHT else OPEN_HEIGHT
        if (videoId in smallOnce) return 360
        val held = _quality.value.held ?: return auto
        return if (videoId in stepDown) minOf(held, AUTO_HEIGHT) else held
    }

    /** A refusal from googlevideo itself, as opposed to a decoder or network failure. */
    private fun isRefusal(error: PlaybackException): Boolean =
        generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .any { it.responseCode in REFUSAL_CODES }

    /**
     * [videoId]'s picture, asked plainly and then — when that found nothing —
     * as age-restricted, which InnerTubeX needs told: see
     * [InnerTubeXResolver.extractVideo]. A video that needed it is asked that
     * way from the start next time.
     */
    private val RESOLVE_TIMEOUT_MS = 25_000L
    private val resolving = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<InnerTubeXResolver.VideoStream?>>()
    @Volatile private var frameWatch: kotlinx.coroutines.Job? = null
    @Volatile private var preparedAt = 0L
    private val smallOnce: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private suspend fun resolve(videoId: String, cap: Int): InnerTubeXResolver.VideoStream? {
        val skip = refused[videoId].orEmpty().toSet()
        if (videoId !in ageGated) {
            val plain = try {
                withContext(Dispatchers.IO) { InnerTubeXResolver.extractVideo(videoId, cap, skip) }
            } catch (e: StreamResolveException) {
                if (e.reason !in ESCALATED_REASONS) throw e
                null
            }
            if (plain != null) return plain
            TrackLog.d(TAG, "video: nothing asked plainly; asking as age-restricted", about = videoId)
        }
        return withContext(Dispatchers.IO) {
            InnerTubeXResolver.extractVideo(videoId, cap, skip, ageRestricted = true)
        }?.also { ageGated += videoId }
    }

    /**
     * BitChord Audio: AnimeThemes didn't give its file. Turned away outright (a 403, a 404): the
     * song's next video plays and that file isn't asked again. Busy, or no connection: another
     * video for now, AnimeThemes left alone for a while, and its video comes back later.
     */
    private fun themeRefused(ref: com.music.bitchord.data.video.VideoRef, forId: String, status: Int?) {
        val refusedIt = status != null && status != 429 && status < 500
        TrackLog.w(TAG, "video: AnimeThemes ${if (refusedIt) "refused its file" else "busy"} (${status ?: "no answer"}) — another video", about = ref.key)
        if (status != 404) com.music.bitchord.data.video.AnimeThemes.busy()
        if (status == 403) com.music.bitchord.data.video.VideoMode.notice(com.music.bitchord.R.string.video_animethemes_refused)
        noPicture += ref.key
        if (!refusedIt) scope.launch {
            delay(20 * 60_000L)
            noPicture -= ref.key
        }
        unload()
        com.music.bitchord.data.video.VideoMode.failed(forId, ref, transient = !refusedIt)
    }

    /** BitChord Audio: the picture is of a file still downloading: it runs from its start, not placed by the song. */
    private var arriving = false

    /**
     * BitChord Audio: AnimeThemes' [url] shown as it downloads, from its first seconds. It can't be
     * placed at the song's moment yet (the end may not be here), so it simply runs; whole, it is
     * loaded again in its place. Coming slower than it plays, the song's other video shows instead.
     */
    private suspend fun watchArriving(
        url: String, ref: com.music.bitchord.data.video.VideoRef, forId: String,
        whole: kotlinx.coroutines.Deferred<com.music.bitchord.data.video.ThemeFiles.Got>,
    ) {
        var stalledMs = 0L
        val asked = System.currentTimeMillis()
        while (!whole.isCompleted && loadedId == ref.key) {
            val file = com.music.bitchord.data.video.ThemeFiles.progress(url)
            // Not even answered in a while counts as slow.
            val pace = file?.pace() ?: if (System.currentTimeMillis() - asked > NO_ANSWER_MS) {
                com.music.bitchord.data.video.ThemeFiles.Pace.TOO_SLOW
            } else com.music.bitchord.data.video.ThemeFiles.Pace.UNKNOWN
            if (!arriving && file != null && pace == com.music.bitchord.data.video.ThemeFiles.Pace.KEEPS_UP) {
                TrackLog.d(TAG, "video: playing as it downloads (${file.got shr 10} of ${file.total shr 10} KB)", about = ref.key)
                playArriving(file)
            }
            val exo = player
            if (arriving && exo != null && exo.playbackState != Player.STATE_READY && controller?.isPlaying == true) stalledMs += ARRIVING_LOOK_MS else stalledMs = 0L
            if ((!arriving && pace == com.music.bitchord.data.video.ThemeFiles.Pace.TOO_SLOW) || stalledMs >= STALLED_MS) {
                com.music.bitchord.data.video.VideoMode.meanwhile(forId, ref)
                return
            }
            delay(ARRIVING_LOOK_MS)
        }
    }

    private const val ARRIVING_LOOK_MS = 200L
    private const val NO_ANSWER_MS = 6_000L
    private const val STALLED_MS = 6_000L

    private fun playArriving(file: com.music.bitchord.data.video.ThemeFiles.Growing) {
        val exo = player ?: return
        arriving = true
        // Its index is usually at the end, which isn't here: played without it.
        val extractors = androidx.media3.extractor.DefaultExtractorsFactory()
            .setMatroskaExtractorFlags(androidx.media3.extractor.mkv.MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES)
        val source = ProgressiveMediaSource.Factory(com.music.bitchord.data.video.GrowingFileSource.Factory(file), extractors)
            .createMediaSource(MediaItem.fromUri("arriving:theme"))
        hearFile(exo)
        _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = null)
        exo.setMediaSource(source, 0L)
        exo.playWhenReady = controller?.isPlaying == true
        exo.prepare()
        preparedAt = System.currentTimeMillis()
        startSync()
    }

    private fun load(ref: com.music.bitchord.data.video.VideoRef, forId: String) {
        unload()
        val videoId = ref.key
        loadedId = videoId
        loadedRef = ref
        loadedFor = forId
        val cap = capFor(videoId)
        loadedCap = cap
        if (ref.site == com.music.bitchord.data.video.VideoRef.Site.BILIBILI) {
            loadJob = scope.launch { loadBilibili(ref.id, videoId) }
            return
        }
        // BitChord Audio: VK Video's MP4 through your VK session; its own sound read for the sync.
        if (ref.site == com.music.bitchord.data.video.VideoRef.Site.VK) {
            loadJob = scope.launch {
                val stream = runCatching { com.music.bitchord.data.video.VkVideo.stream(ref.id, cap) }.getOrNull()
                if (loadedId != videoId) return@launch
                if (stream == null) {
                    TrackLog.w(TAG, "video: no VK stream", about = videoId)
                    loadedId = null
                    loadedFor?.let { com.music.bitchord.data.video.VideoMode.failed(it, ref) }
                    return@launch
                }
                if (stream.height > 0) _aspect.value = stream.width.toFloat() / stream.height
                loadFile(stream.url, videoId, stream.headers, stream.url, stream.headers, ranged = true, hls = stream.hls)
            }
            return
        }
        if (ref.site == com.music.bitchord.data.video.VideoRef.Site.PCLOUD) {
            loadJob = scope.launch {
                val headers = com.music.bitchord.data.video.PcloudVideos.headers()
                loadFile(ref.id, videoId, headers, ref.id, headers, ranged = true)
            }
            return
        }
        if (ref.site == com.music.bitchord.data.video.VideoRef.Site.ANIMETHEMES) {
            val ctx = appContext ?: return
            loadJob = scope.launch {
                val url = com.music.bitchord.data.video.AnimeThemes.videoOf(ref.id)
                val files = com.music.bitchord.data.video.ThemeFiles
                files.hurry(url)
                val whole = async { files.get(ctx, url) }
                if (!files.has(ctx, url)) watchArriving(url, ref, forId, whole)
                val got = whole.await()
                if (loadedId != videoId) return@launch
                arriving = false
                val file = got.file
                if (file == null) {
                    themeRefused(ref, forId, got.status)
                    return@launch
                }
                val at = android.net.Uri.fromFile(file).toString()
                loadFile(at, videoId, emptyMap(), at, emptyMap(), ranged = false, chunked = false)
            }
            return
        }
        loadJob = scope.launch {
            // BitChord Audio: the song first. The picture's resolve and its first megabytes
            // used to race the song's own start for the connection; it now waits until the
            // song is playing (at most [AUDIO_FIRST_WAIT_MS]), then catches up to it.
            if (cachedStream(videoId, cap) == null) {
                kotlinx.coroutines.withTimeoutOrNull(AUDIO_FIRST_WAIT_MS) {
                    while (true) {
                        val c = controller
                        if (c == null || c.isPlaying || !c.playWhenReady) break
                        kotlinx.coroutines.delay(100)
                    }
                }
                if (loadedId != videoId) return@launch
            }
            TrackLog.d(TAG, "video: finding the picture", about = videoId)
            val stream = try {
                cachedStream(videoId, cap)
                    // BitChord Audio: never waits forever — a resolve that hangs (YouTube's
                    // player page not answering) left the picture loading for good. And one
                    // resolve per video: a reload or a surface coming back while it is still
                    // being asked joins it instead of starting over (each restart began the
                    // wait again, so a slow answer never arrived).
                    ?: (resolving.getOrPut("$videoId@$cap") {
                        scope.async {
                            try {
                                kotlinx.coroutines.withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolve(videoId, cap) }
                            } finally {
                                resolving.remove("$videoId@$cap")
                            }
                        }
                    }.await() ?: run {
                        TrackLog.w(TAG, "video: no answer in ${RESOLVE_TIMEOUT_MS / 1000}s — trying the next video", about = videoId)
                        if (loadedId == videoId) loadedId = null
                        loadedFor?.let { forId -> com.music.bitchord.data.video.VideoMode.failed(forId, ref, transient = true) }
                        return@launch
                    })?.also { streams[videoId] = Triple(it, cap, System.currentTimeMillis()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StreamResolveException) {
                TrackLog.w(TAG, "video: no picture (${e.reason}): ${e.message}", about = videoId)
                if (loadedId != videoId) return@launch
                loadedId = null
                // Settled until something changes it: the age gate by a sign-in
                // (which clears [noPicture]), the rest not at all. A network
                // failure is asked again on the next surface or track change.
                if (e.reason != StreamResolveException.Reason.NETWORK) {
                    noPicture += videoId
                    // BitChord Audio: video mode moves on to the song's next video.
                    loadedFor?.let { forId -> if (forId != videoId || com.music.bitchord.data.video.VideoMode.on.value) com.music.bitchord.data.video.VideoMode.failed(forId, ref) }
                } else {
                    // BitChord Audio: asked again in a moment rather than left without a picture.
                    loadedFor?.let { forId -> com.music.bitchord.data.video.VideoMode.failed(forId, ref, transient = true) }
                }
                return@launch
            } catch (e: Exception) {
                // Not remembered as pictureless: the next surface or track
                // change asks again.
                TrackLog.w(TAG, "video: couldn't resolve the picture: ${e.message}", about = videoId)
                if (loadedId == videoId) loadedId = null
                return@launch
            }
            if (loadedId != videoId) return@launch
            // A catalogue track's "video" is its cover held still; nothing to show.
            if (stream == null || stream.aspect < MIN_VIDEO_ASPECT) {
                noPicture += videoId
                loadedFor?.let { forId -> if (com.music.bitchord.data.video.VideoMode.on.value) com.music.bitchord.data.video.VideoMode.failed(forId, ref) }
                loadedId = null
                return@launch
            }
            val exo = player ?: return@launch
            TrackLog.d(TAG, "video: found at ${stream.height}p", about = videoId)
            val upstream = OkHttpDataSource.Factory(Http.client)
                .setDefaultRequestProperties(stream.headers)
            val factory = ProgressiveMediaSource.Factory(ChunkedDataSource.Factory(upstream, CHUNK_BYTES))
            val picture = factory.createMediaSource(MediaItem.fromUri(stream.url))
            // BitChord Audio: the video's own sound rides along only while asked for.
            val sound = stream.audioUrl?.takeIf { com.music.bitchord.data.video.VideoMode.originalAudio.value }
            val source = if (sound != null) {
                androidx.media3.exoplayer.source.MergingMediaSource(picture, factory.createMediaSource(MediaItem.fromUri(sound)))
            } else picture
            // The picture player was built deaf (audio tracks off): its sound
            // is decoded — silently, until asked for — only when it has one.
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, sound == null)
                .build()
            if (stream.aspect > 0f) _aspect.value = stream.aspect
            _quality.value = _quality.value.copy(heights = stream.heights, activeHeight = stream.height)
            // BitChord Audio: video mode's picture for another recording than
            // the one playing, with no pairing from YouTube: measure the sync.
            val forId = loadedFor
            val itsSound = stream.audioUrl
            val ctx = appContext
            val covered = forId?.let { com.music.bitchord.data.video.VideoMode.timeMap(it, ref) }?.coverage(songLength())
            if (forId != null && forId != videoId && itsSound != null && ctx != null && (covered == null || covered < COVERED)) {
                controller?.currentMediaItem?.toSong()?.takeIf { it.videoId == forId }?.let { song ->
                    pendingAlign = {
                    com.music.bitchord.playback.smart.VideoAligner.request(ctx, song, if (covered == null) videoId else videoId + BEYOND, itsSound, stream.headers, above = covered ?: -1f) {
                        val yt = com.music.bitchord.data.video.VideoMode.youTubeSongOf(song) ?: return@request null
                        val got = withContext(Dispatchers.IO) { InnerTubeXResolver.extract(yt, 64) } ?: return@request null
                        got.url to got.headers
                    }
                    }
                    // Started once the picture is up (or after 5 s regardless):
                    // the measuring mustn't hold the video back.
                    alignJob?.cancel()
                    alignJob = scope.launch {
                        delay(5_000)
                        startAlign()
                    }
                }
            }
            loadedProfile = stream.profileId
            val start = videoPosition(controller?.currentPosition?.coerceAtLeast(0L) ?: 0L)
            exo.setMediaSource(source, start + seekLeadMs)
            exo.playWhenReady = controller?.isPlaying == true
            exo.prepare()
            // BitChord Audio: a picture that never shows (a stream that stalls) is not waited on
            // for ever — once more at 360p, then the song's next video.
            preparedAt = System.currentTimeMillis()
            frameWatch?.cancel()
            frameWatch = scope.launch {
                // Counted only while the song plays: a paused song keeps its picture waiting.
                var waited = 0L
                while (waited < FIRST_FRAME_MS) {
                    delay(500)
                    if (loadedId != videoId) return@launch
                    if (controller?.isPlaying == true) waited += 500
                }
                if (loadedId != videoId || preparedAt == 0L) return@launch
                if (stepDown.add(videoId) || loadedCap > 360) {
                    TrackLog.w(TAG, "video: no picture after ${FIRST_FRAME_MS / 1000}s at ${loadedCap}p — trying 360p", about = videoId)
                    streams.remove(videoId)
                    smallOnce += videoId
                    reload()
                } else {
                    TrackLog.w(TAG, "video: no picture at 360p either — the next video", about = videoId)
                    noPicture += videoId
                    loadedFor?.let { com.music.bitchord.data.video.VideoMode.failed(it, ref) }
                    unload()
                }
            }
            lastSeekAt = System.currentTimeMillis()
            seekStartedAt = lastSeekAt
            startSync()
        }
    }

    /**
     * BitChord Audio: a video file of yours in pCloud, streamed by ranges with your login,
     * and rebuilt to the song from its own sound (see [VideoAligner.rebuild]).
     */
    private fun loadFile(
        url: String, key: String, headers: Map<String, String>, soundUrl: String, soundHeaders: Map<String, String>,
        ranged: Boolean, chunked: Boolean = true, hls: Boolean = false,
    ) {
        val exo = player ?: return
        val upstream = OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(
            headers + ("User-Agent" to "BitChordAudio/1.0 (Android music player)"),
        )
        // BitChord Audio: an HLS playlist (VK's, when it gives no MP4) through its own source.
        val source = if (hls) {
            androidx.media3.exoplayer.hls.HlsMediaSource.Factory(upstream).createMediaSource(MediaItem.fromUri(url))
        } else if (url.startsWith("file:")) {
            ProgressiveMediaSource.Factory(androidx.media3.datasource.FileDataSource.Factory()).createMediaSource(MediaItem.fromUri(url))
        } else ProgressiveMediaSource.Factory(if (chunked) ChunkedDataSource.Factory(upstream, CHUNK_BYTES) else upstream)
            .createMediaSource(MediaItem.fromUri(url))
        // Its own sound is decoded only when asked for (the "original audio" switch).
        hearFile(exo)
        _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = null)
        loadedProfile = null
        val forId = loadedFor
        val ctx = appContext
        if (forId != null && ctx != null && !hls) {
            controller?.currentMediaItem?.toSong()?.takeIf { it.videoId == forId }?.let { song ->
                pendingAlign = {
                    com.music.bitchord.playback.smart.VideoAligner.request(ctx, song, key, soundUrl, soundHeaders, ranged = ranged, songSound = {
                        val yt = com.music.bitchord.data.video.VideoMode.youTubeSongOf(song) ?: return@request null
                        val got = withContext(Dispatchers.IO) { InnerTubeXResolver.extract(yt, 64) } ?: return@request null
                        got.url to got.headers
                    })
                }
                alignJob?.cancel()
                alignJob = scope.launch {
                    delay(5_000)
                    startAlign()
                }
            }
        }
        val start = videoPosition(controller?.currentPosition?.coerceAtLeast(0L) ?: 0L)
        exo.setMediaSource(source, start + seekLeadMs)
        exo.playWhenReady = controller?.isPlaying == true
        exo.prepare()
        preparedAt = System.currentTimeMillis()
        lastSeekAt = System.currentTimeMillis()
        seekStartedAt = lastSeekAt
        startSync()
    }

    /** BitChord Audio: a bilibili video's MP4, the same way. */
    private suspend fun loadBilibili(bvid: String, key: String) {
        val stream = runCatching { com.music.bitchord.data.video.Bilibili.stream(bvid) }.getOrNull()
        if (loadedId != key) return
        if (stream == null) {
            TrackLog.w(TAG, "video: no bilibili stream", about = key)
            noPicture += key
            loadedId = null
            return
        }
        val exo = player ?: return
        val upstream = OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(stream.headers)
        val factory = ProgressiveMediaSource.Factory(ChunkedDataSource.Factory(upstream, CHUNK_BYTES))
        val picture = factory.createMediaSource(MediaItem.fromUri(stream.url))
        // BitChord Audio: a DASH picture comes with its sound as a second file.
        val source = stream.audioUrl?.let {
            androidx.media3.exoplayer.source.MergingMediaSource(picture, factory.createMediaSource(MediaItem.fromUri(it)))
        } ?: picture
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .build()
        if (stream.height > 0) _aspect.value = stream.width.toFloat() / stream.height
        _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = stream.height)
        loadedProfile = null
        val start = videoPosition(controller?.currentPosition?.coerceAtLeast(0L) ?: 0L)
        exo.setMediaSource(source, start + seekLeadMs)
        exo.playWhenReady = controller?.isPlaying == true
        exo.prepare()
        lastSeekAt = System.currentTimeMillis()
        seekStartedAt = lastSeekAt
        startSync()
    }

    /**
     * BitChord Audio: the next song's YouTube video resolved while this one plays (one small
     * request, not on a metered connection or in battery saver), so its picture starts at once.
     */
    fun prewarm(ref: com.music.bitchord.data.video.VideoRef) {
        val theme = ref.site == com.music.bitchord.data.video.VideoRef.Site.ANIMETHEMES
        if (ref.site != com.music.bitchord.data.video.VideoRef.Site.YOUTUBE && !theme) return
        if (AppSettings.meteredConnection.value == true) return
        // BitChord Audio: battery saving — nothing made ready ahead.
        if (!com.music.bitchord.ui.player.PowerSaving.videoAhead) return
        val ctx = appContext ?: return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (pm?.isPowerSaveMode == true) return
        val id = ref.key
        // BitChord Audio: AnimeThemes' is fetched whole while this song plays.
        if (theme) {
            if (id !in noPicture && !com.music.bitchord.data.video.AnimeThemes.resting()) scope.launch {
                com.music.bitchord.data.video.ThemeFiles.get(ctx, com.music.bitchord.data.video.AnimeThemes.videoOf(ref.id))
            }
            return
        }
        val cap = capFor(id)
        if (cachedStream(id, cap) != null || id in noPicture) return
        scope.launch {
            val stream = runCatching { kotlinx.coroutines.withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolve(id, cap) } }.getOrNull() ?: return@launch
            if (cachedStream(id, cap) == null) {
                streams[id] = Triple(stream, cap, System.currentTimeMillis())
                TrackLog.d(TAG, "video: next song's picture ready (${stream.height}p)", about = id)
            }
        }
    }

    private fun cachedStream(videoId: String, cap: Int): InnerTubeXResolver.VideoStream? {
        val (stream, askedFor, at) = streams[videoId] ?: return null
        if (askedFor != cap || System.currentTimeMillis() - at > STREAM_TTL_MS) {
            streams.remove(videoId)
            return null
        }
        return stream
    }

    private fun unload() {
        preparedAt = 0L
        loadJob?.cancel()
        loadJob = null
        syncJob?.cancel()
        syncJob = null
        loadedId = null
        loadedRef = null
        loadedFor = null
        loadedProfile = null
        arriving = false
        if (!holdFrame) _shownVideoId.value = null
        pendingAlign = null
        alignJob?.cancel()
        looksJob?.cancel()
        if (!holdFrame) com.music.bitchord.data.video.VideoMode.showLooks(null)
        _dip.value = false
        _blend.value = null
        lastAudioAt = -1L
        applySound()
        if (!holdFrame) _frameOn.value = null
        _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = null)
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
        while (streams.size > 8) streams.remove(streams.keys.first())
    }

    private fun startSync() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            while (isActive) {
                sync()
                delay(SYNC_EVERY_MS)
            }
        }
    }

    /** Holds the picture to the audio: same play state, same rate, the same moment. */
    private fun sync() {
        val audio = controller ?: return
        val exo = player ?: return
        if (loadedId == null || exo.playbackState == Player.STATE_IDLE) return
        val speed = audio.playbackParameters.speed
        // BitChord Audio: still downloading: it plays along, and is placed when it is whole.
        if (arriving) {
            exo.playWhenReady = audio.isPlaying
            setSpeed(exo, speed)
            return
        }
        // BitChord Audio: the picture at (or past) its own end while the song goes on.
        val length = exo.duration.takeIf { it != C.TIME_UNSET && it > 0L }
        val forId = loadedFor
        // BitChord Audio: one that loops never "ends": its last moment was taken for the end, and
        // the cover came back for the rest of the song.
        val round = length != null && loops(length)
        val audioPos = videoPosition(audio.currentPosition).let { if (round) it.coerceAtMost((length!! - 300L).coerceAtLeast(0L)) else it }
        if (round && forId != null && endsAt?.first == forId) endsAt = null
        if (!round && forId != null && length != null && (exo.playbackState == Player.STATE_ENDED || audioPos >= length - 250L)) {
            markEnded(forId, audio.currentPosition)
            exo.playWhenReady = false
            return
        }
        if (exo.playbackState == Player.STATE_ENDED) {
            // Taken back before the end: play on from there.
            seek(exo, audioPos)
            return
        }
        val now = System.currentTimeMillis()
        if (!audio.isPlaying) {
            exo.playWhenReady = false
            setSpeed(exo, speed)
            // Paused: the exact frame, so a scrub shows where it lands.
            if (abs(exo.currentPosition - audioPos) > 40L && now - lastSeekAt > 120L) seek(exo, audioPos)
            return
        }
        exo.playWhenReady = true
        // BitChord Audio: a rebuilt video jumps here (a chorus found again, a loop back):
        // taken on time, blended, rather than waited for as drift.
        val nowAudio = audio.currentPosition
        val crossed = lastAudioAt >= 0 && lastAudioAt < nowAudio && nowAudio - lastAudioAt < 3_000L &&
            currentTimeline()?.cutBetween(lastAudioAt, nowAudio + seekLeadMs) == true
        lastAudioAt = nowAudio
        if (crossed && now - lastSeekAt > 400L) {
            val target = videoPosition(nowAudio + seekLeadMs)
            if (!blendTo(exo, target)) seek(exo, target)
            return
        }
        if (exo.playbackState == Player.STATE_BUFFERING) return
        val drift = exo.currentPosition - audioPos
        // BitChord Audio: a video that isn't the playing recording is held
        // more loosely — re-placed only when it's more than a second out, and
        // at most every 5 s; the rest is caught up by playing a touch faster
        // or slower. Its timeline is approximate, and a picture re-placed
        // every time it wobbled is the stutter.
        val mapped = loadedFor != null && loadedFor != loadedId
        val seekAt = if (mapped) MAPPED_SEEK_DRIFT_MS else SEEK_DRIFT_MS
        val cooldown = if (mapped) MAPPED_SEEK_COOLDOWN_MS else SEEK_COOLDOWN_MS
        if (abs(drift) > seekAt) {
            if (now - lastSeekAt > cooldown) {
                // A jump of seconds (the sync arriving, a scrub): faded through.
                if (abs(drift) > 2_000L && _shownVideoId.value != null &&
                    blendTo(exo, videoPosition(audio.currentPosition) + seekLeadMs)
                ) {
                    // Blended through.
                } else if (abs(drift) > 2_000L && _shownVideoId.value != null) {
                    _dip.value = true
                    val target = audioPos + seekLeadMs
                    lastSeekAt = now
                    scope.launch {
                        delay(180)
                        seek(exo, videoPosition(audio.currentPosition) + seekLeadMs)
                        delay(2_000)
                        _dip.value = false
                    }
                    if (target < 0) return
                } else {
                    seek(exo, audioPos + seekLeadMs)
                }
            }
            return
        }
        // Catch up (or wait) over about a second, rather than jumping —
        // gently while its own sound is heard, where a rate change is a pitch change.
        val most = if (videoSound) 0.02f else 0.1f
        val nudge = if (abs(drift) > IGNORE_DRIFT_MS) (-drift / 1000f).coerceIn(-most, most) else 0f
        setSpeed(exo, speed * (1f + nudge))
    }

    private fun seek(exo: ExoPlayer, positionMs: Long) {
        lastSeekAt = System.currentTimeMillis()
        seekStartedAt = lastSeekAt
        exo.seekTo(positionMs.coerceAtLeast(0L))
    }

    private fun setSpeed(exo: ExoPlayer, speed: Float) {
        if (abs(exo.playbackParameters.speed - speed) > 0.005f) {
            exo.playbackParameters = PlaybackParameters(speed)
        }
    }

    /** Narrower than this is a cover held still, not a picture worth showing. */
    private const val MIN_VIDEO_ASPECT = 1.2f

    /** Where Auto opens, as on the web player: the top of YouTube's H.264 ladder. */
    private const val AUTO_HEIGHT = 1080

    /** BitChord Audio: where Auto opens. */
    private const val OPEN_HEIGHT = 720

    /** BitChord Audio: a picture with no first frame this long after it was found is retried smaller, then given up. */
    private const val FIRST_FRAME_MS = 12_000L

    /** BitChord Audio: how long a picture waits for its song to start. */
    private const val AUDIO_FIRST_WAIT_MS = 4_000L
    private const val METERED_HEIGHT = 480
    private const val KEY_QUALITY = "quality"

    /** The same as the audio's: googlevideo's ways of refusing a URL. */
    private val REFUSAL_CODES = setOf(403, 404, 410)

    /** How many refused clients a picture is worth before it's given up — the audio's three. */
    private const val MAX_REFUSED_CLIENTS = 3

    /**
     * What the plain ask fails with when the age gate is why: InnerTubeX names
     * the gate only when no client answered at all, and otherwise reports the
     * clients that answered without a picture as no playable stream.
     */
    private val ESCALATED_REASONS = setOf(
        StreamResolveException.Reason.AGE_RESTRICTED,
        StreamResolveException.Reason.NO_PLAYABLE_STREAM,
    )
}

/**
 * Where the playing music video shows: [videoId]'s picture, fitted into or
 * cropped to these bounds. Shows nothing until a frame of that video has
 * landed here, so a caller keeps its still artwork underneath and the picture
 * fades in over it. Holds the picture only while the app is on screen.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun AndroidMusicVideo(
    videoId: String,
    fit: Boolean,
    onRenderedChanged: (Boolean) -> Unit,
    modifier: Modifier,
    /** Which surface wins when two are mounted: the full player's, over the mini player's. */
    priority: Int = 1,
) {
    val foreground = rememberIsForeground()
    var view by remember { mutableStateOf<TextureView?>(null) }
    DisposableEffect(view, foreground, priority) {
        val target = view
        val release = if (target != null && foreground) MusicVideoEngine.claim(target, priority) else null
        onDispose { release?.invoke() }
    }

    val shown by MusicVideoEngine.shownVideoId.collectAsStateWithLifecycle()
    val frameOn by MusicVideoEngine.frameOn.collectAsStateWithLifecycle()
    val aspect by MusicVideoEngine.aspect.collectAsStateWithLifecycle()
    val rendered = view != null && frameOn === view && shown == videoId
    val playing by MusicVideoEngine.playing.collectAsStateWithLifecycle()

    // A video being watched keeps the screen awake, as any video player does —
    // only while it plays, and only on the surface its frames are reaching.
    val awake = rendered && playing
    LaunchedEffect(view, awake) { view?.keepScreenOn = awake }

    val report by rememberUpdatedState(onRenderedChanged)
    LaunchedEffect(rendered) { report(rendered) }
    DisposableEffect(Unit) { onDispose { report(false) } }

    val dip by MusicVideoEngine.dip.collectAsStateWithLifecycle()
    val alpha by animateFloatAsState(
        targetValue = if (rendered && !dip) 1f else 0f,
        animationSpec = tween(durationMillis = if (dip) 160 else 320),
        label = "musicVideoAlpha",
    )

    // The picture at its own shape: letterboxed into the bounds, or
    // overflowing them and cropped by the clip below.
    val placed = Modifier.layout { measurable, constraints ->
        val width = constraints.maxWidth
        val height = if (constraints.hasBoundedHeight) {
            constraints.maxHeight
        } else {
            (width / aspect).roundToInt()
        }
        val boundsAspect = width.toFloat() / height.coerceAtLeast(1)
        val wider = boundsAspect > aspect
        val (w, h) = if (wider == fit) {
            (height * aspect).roundToInt() to height
        } else {
            width to (width / aspect).roundToInt()
        }
        val placeable = measurable.measure(Constraints.fixed(w.coerceAtLeast(1), h.coerceAtLeast(1)))
        layout(width, height) {
            placeable.place((width - w) / 2, (height - h) / 2)
        }
    }
    val blend by MusicVideoEngine.blend.collectAsStateWithLifecycle()

    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context ->
                TextureView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    // Blend rather than punch a hole: the still art stays
                    // visible underneath for the length of the fade.
                    isOpaque = false
                    this.alpha = 0f
                    view = this
                }
            },
            update = { it.alpha = alpha },
            onRelease = { if (view === it) view = null },
            modifier = placed,
        )
        // BitChord Audio: a jump in the picture, blended: the last frame held over it, fading out.
        val b = blend
        if (b != null && rendered) {
            androidx.compose.runtime.key(b.id) {
                val fade = remember { androidx.compose.animation.core.Animatable(1f) }
                LaunchedEffect(b.fading) {
                    if (b.fading) fade.animateTo(0f, tween(durationMillis = 550))
                }
                val image = remember(b.frame) { b.frame.asImageBitmap() }
                androidx.compose.foundation.Image(
                    bitmap = image,
                    contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.FillBounds,
                    alpha = fade.value * alpha,
                    modifier = placed,
                )
            }
        }
    }
}
