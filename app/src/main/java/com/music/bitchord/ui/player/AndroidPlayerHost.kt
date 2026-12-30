package com.music.bitchord.ui.player

import com.music.bitchord.wear.WearBridge
import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.canvas.CanvasArtwork
import com.music.bitchord.data.canvas.CanvasRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsTranslation
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.LastPlayerScreen
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.AudioRouting
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput
import com.music.bitchord.playback.audio.bitperfect.DacVolume
import com.music.bitchord.playback.cast.CastController
import com.music.bitchord.ui.components.backdrop.backdrops.SnapshotBackdrop
import com.music.bitchord.ui.components.backdrop.backdrops.rememberSnapshotBackdrop
import com.music.bitchord.ui.components.backdrop.backdrops.snapshotBackdropSource
import com.music.bitchord.ui.components.isGlassSupported
import com.music.bitchord.ui.components.menuBackdropFrost
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The phone's answers to [PlayerHost]: AppSettings, the Media3 Canvas decoder,
 * AudioRouting and the music stream's volume, the party, and the lyric
 * translation endpoint — each exactly what the player read directly before it
 * moved into the shared module.
 */
class AndroidPlayerHost(context: Context) : PlayerHost {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + com.music.bitchord.data.JobCost("AndroidPlayerHost"))
    private val main = Handler(Looper.getMainLooper())

    override val autoMixVisualState get() = AutoMixVisualFeed.state

    override fun onAutoMixScrubIntent() = AutoMixVisualFeed.cancel()

    @Composable
    override fun autoMixIncomingReveal(
        eased: () -> Float,
        reducedMotion: () -> Boolean,
        generation: Long,
        blur: Boolean,
    ): Modifier = androidAutoMixIncomingReveal(eased, reducedMotion, generation, blur)

    override val supportsAutoMixCanvas: Boolean get() = true


    override val settings: PlayerSettingsSource = object : PlayerSettingsSource {
        // BitChord Audio: animated covers also off while the battery button says so.
        override val animatedCanvas get() = AppSettings.canvasShown
        override val audioQualityCellular get() = AppSettings.audioQualityCellular
        override val audioQualityWifi get() = AppSettings.audioQualityWifi
        override val canvasOverCellular get() = AppSettings.canvasOverCellular
        override val fullBleedArtwork get() = AppSettings.fullBleedArtwork
        override val showTotalDuration get() = AppSettings.showTotalDuration
        override val hideSongStatus get() = AppSettings.hideSongStatus
        override val hideLyricsPreview get() = AppSettings.hideLyricsPreview
        override val showQueueHistory get() = AppSettings.showQueueHistory
        override val hideVolumeBar get() = AppSettings.hideVolumeBar
        override val hideStatusBar get() = AppSettings.hideStatusBarInPlayer
        override val lastPlayerScreen get() = AppSettings.lastPlayerScreen
        override val playerTheme get() = AppSettings.playerTheme
        override val lyricsBlur get() = AppSettings.lyricsBlur
        override val romajiFirstLyrics get() = AppSettings.romajiFirstLyrics
        override val romajiShowOriginal get() = AppSettings.romajiShowOriginal
        override val lyricsOffsetMs get() = AppSettings.lyricsOffsetMs
        override val lyricsSourceOrder get() = AppSettings.lyricsSourceOrder
        override val meteredConnection get() = AppSettings.meteredConnection
        override val streamCeilingOverride get() = AppSettings.streamCeilingOverride
        override val preferUsbDac get() = AppSettings.preferUsbDac
        override val disableSpotifyCanvas get() = AppSettings.disableSpotifyCanvas
        override val prioritizeSpotifyCanvas get() = AppSettings.effectivePrioritizeSpotifyCanvas
        override val reduceAnimation get() = AppSettings.reduceAnimation
        override val reduceDynamicBlur get() = AppSettings.reduceDynamicBlur
        override val disableBlendEffects get() = AppSettings.disableBlendEffects
        override val showNerdStats get() = AppSettings.showNerdStats
        // BitChord Audio: the "Best part" button is gone (it got in the way of the lyrics).
        override val showBestPart: kotlinx.coroutines.flow.StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)
        override val showListenTogetherButton get() = AppSettings.showListenTogetherButton
        override val lastWavePlayer get() = AppSettings.lastWavePlayer
        override val playerQuickActions get() = AppSettings.playerQuickActions
        override val smartAnalysis get() = AppSettings.smartAnalysis
        override val automixDetail get() = AppSettings.automixDetail
        override val smartFadeEnabled get() = AppSettings.smartFadeEnabled
        override val autoMixArtwork get() = AppSettings.autoMixArtwork
        override val smartMixInProgress get() = AppSettings.smartMixInProgress
        override val smartMixBlend get() = AppSettings.smartMixBlend
        override val smartMixView get() = AppSettings.smartMixView
        override val smartMixProgress get() = AppSettings.smartMixProgress
        override val smartMixPreview get() = AppSettings.smartMixPreview
        override val smartTransitionWindow get() = AppSettings.smartTransitionWindow
        override val spotifyCanvasAutoHide get() = AppSettings.effectiveSpotifyCanvasAutoHide
        override val syncedLyrics get() = AppSettings.syncedLyrics
        override val translationLanguage get() = AppSettings.translationLanguage
        override val versionAlignmentInProgress get() = AppSettings.versionAlignmentInProgress

        override fun setLastPlayerScreen(value: LastPlayerScreen) = AppSettings.setLastPlayerScreen(value)
        override fun setLyricsOffsetMs(value: Int) = AppSettings.setLyricsOffsetMs(value)
        override fun setMixViewOpen(open: Boolean) {
            AppSettings.mixViewOpen.value = open
        }
    }

    override fun cachedCanvas(song: Song): CanvasArtwork? = CanvasRepository.cached(song)

    override suspend fun canvasFor(song: Song): CanvasArtwork? = CanvasRepository.canvasFor(song)

    override suspend fun bestPartMs(song: Song): Long? =
        com.music.bitchord.ui.replay.year.BestParts.startFor(app, song)
            .takeIf { it.source != com.music.bitchord.ui.replay.year.BestPartStart.Source.FALLBACK }
            ?.startMs

    @Composable
    override fun CanvasVideo(spec: CanvasVideoSpec, modifier: Modifier) = AndroidCanvasVideo(spec, modifier)

    // BitChord Audio: with audio only on, no track gets the video box —
    // the player shows the cover art, as for any song.
    override val musicVideoSupported: Boolean
        get() = !com.music.bitchord.data.settings.AppSettings.audioOnly.value

    @Composable
    override fun MusicVideo(videoId: String, fit: Boolean, onRenderedChanged: (Boolean) -> Unit, modifier: Modifier) =
        AndroidMusicVideo(videoId, fit, onRenderedChanged, modifier)

    override fun showsMusicVideoPicture(videoId: String): Boolean = MusicOnlyPlayback.showsPicture(videoId)

    override val videoModeSupported: Boolean get() = true

    override val videoModeOn: StateFlow<Boolean> get() = com.music.bitchord.data.video.VideoMode.on

    private val videoReadyIds: StateFlow<Set<String>> by lazy {
        com.music.bitchord.data.video.VideoMode.ready
            .map { it.keys }
            .stateIn(kotlinx.coroutines.MainScope(), kotlinx.coroutines.flow.SharingStarted.Eagerly, emptySet())
    }

    override val videoModeReady: StateFlow<Set<String>> get() = videoReadyIds

    override val videoModeLooking: StateFlow<String?> get() = com.music.bitchord.data.video.VideoMode.looking

    override fun toggleVideoMode(song: Song) {
        val vm = com.music.bitchord.data.video.VideoMode
        if (vm.on.value) {
            vm.setOn(false)
        } else {
            vm.setOn(true)
            vm.request(song, sayIfMissing = true)
        }
    }

    override fun openVideoSearch(song: Song) = com.music.bitchord.data.video.VideoMode.openSearch(song)

    override val videoModeLyrics: StateFlow<Boolean> get() = com.music.bitchord.data.video.VideoMode.lyrics
    override fun setVideoModeLyrics(on: Boolean) = com.music.bitchord.data.video.VideoMode.setLyrics(on)
    override val videoModeTranslation: StateFlow<Boolean> get() = com.music.bitchord.data.video.VideoMode.translation
    override fun setVideoModeTranslation(on: Boolean) = com.music.bitchord.data.video.VideoMode.setTranslation(on)
    override val videoModeFrame: StateFlow<Int> get() = com.music.bitchord.data.video.VideoMode.frame
    override fun setVideoModeFrame(value: Int) = com.music.bitchord.data.video.VideoMode.setFrame(value)
    private val looksUi: StateFlow<com.music.bitchord.ui.player.VideoLooksUi?> by lazy {
        com.music.bitchord.data.video.VideoMode.currentLooks
            .map { l -> l?.let { com.music.bitchord.ui.player.VideoLooksUi(it.barTop, it.barBottom, it.busyBottom, it.textLevel) } }
            .stateIn(kotlinx.coroutines.MainScope(), kotlinx.coroutines.flow.SharingStarted.Eagerly, null)
    }
    override val videoModeLooks: StateFlow<com.music.bitchord.ui.player.VideoLooksUi?> get() = looksUi
    override val videoModeOver: StateFlow<Boolean> get() = MusicVideoEngine.over
    override val videoModeShownVideoId: StateFlow<String?> get() = MusicVideoEngine.shownVideoId
    // BitChord Audio: an album YouTube Music doesn't have (a live release, one only in your
    // pCloud) opens as your pCloud album's page.
    override fun goToArtist(song: com.music.bitchord.data.model.Song): Boolean {
        com.music.bitchord.ui.components.ArtistPicker.goTo(song)
        return true
    }

    // BitChord Audio: the series the song belongs to (the player's top-right button).
    override suspend fun seriesOf(song: com.music.bitchord.data.model.Song): Pair<String, String>? =
        runCatching { com.music.bitchord.data.catalog.SongSeries.of(song) }.getOrNull()?.let { it.page to it.title }
    override fun seriesPhoto(page: String): kotlinx.coroutines.flow.Flow<String?> =
        com.music.bitchord.data.catalog.SeriesDisplay.photoOf(page)
    override fun openSeries(page: String, title: String) {
        com.music.bitchord.data.catalog.SongSeries.open?.invoke(com.music.bitchord.data.catalog.SongSeries.Tag(page, title))
    }

    // BitChord Audio: the song's DNA page under the player.
    override val songDnaSupported: Boolean get() = true
    override val songDnaOpenRequests: StateFlow<Int> get() = com.music.bitchord.ui.components.SongDnaActions.openRequests

    @androidx.compose.runtime.Composable
    override fun SongDnaPanel(
        song: Song,
        listState: androidx.compose.foundation.lazy.LazyListState,
        onClose: () -> Unit,
        modifier: androidx.compose.ui.Modifier,
    ) {
        com.music.bitchord.ui.components.SongDnaPage(song = song, modifier = modifier, listState = listState, onClose = onClose)
    }

    // BitChord Audio: YouTube Music's whole album first (your copies show in it); your own
    // album page only when YouTube Music has none.
    override fun albumPageOf(song: com.music.bitchord.data.model.Song): String? =
        com.music.bitchord.data.webdav.PcloudAlbums.knownYouTubeAlbum(song) ?: com.music.bitchord.data.AlbumAppearances.pageOf(song)
    override suspend fun albumPageResolved(song: com.music.bitchord.data.model.Song): String? =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching { com.music.bitchord.data.webdav.PcloudAlbums.resolveYouTubeAlbum(song) }.getOrNull()
                ?: com.music.bitchord.data.AlbumAppearances.pageOf(song)
        }
    override val videoModeLyricsScale: StateFlow<Float> get() = com.music.bitchord.data.video.VideoMode.lyricsScale
    override val songLyricsScale: StateFlow<Float> get() = com.music.bitchord.data.video.VideoMode.songLyricsScale
    override fun setSongLyricsScale(value: Float) = com.music.bitchord.data.video.VideoMode.setSongLyricsScale(value)
    override val songLyricsTranslation: StateFlow<Boolean> get() = com.music.bitchord.data.video.VideoMode.songTranslation
    override fun setSongLyricsTranslation(on: Boolean) = com.music.bitchord.data.video.VideoMode.setSongTranslation(on)
    override val videoModeOriginalAudio: StateFlow<Boolean> get() = com.music.bitchord.data.video.VideoMode.originalAudio
    override val videoShadeLevel: StateFlow<Int> get() = com.music.bitchord.data.video.VideoMode.shadeLevel
    override fun cycleVideoShade() = com.music.bitchord.data.video.VideoMode.cycleShade()
    override val smartShuffle: StateFlow<Boolean> get() = com.music.bitchord.playback.SmartShuffle.enabled
    override val smartSuggestions: StateFlow<Set<String>> get() = com.music.bitchord.playback.SmartShuffle.suggested
    override fun resyncVideo() {
        MusicVideoEngine.resync()
        showMessage(app.getString(com.music.bitchord.R.string.video_resync))
    }
    override val canvasMode: StateFlow<Int> by lazy {
        kotlinx.coroutines.flow.combine(
            com.music.bitchord.data.settings.AppSettings.animatedCanvas,
            com.music.bitchord.data.settings.AppSettings.disableSpotifyCanvas,
        ) { on, spotifyOff -> if (!on) 0 else if (spotifyOff) 2 else 1 }
            .stateIn(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default + com.music.bitchord.data.JobCost("AndroidPlayerHost")), kotlinx.coroutines.flow.SharingStarted.Eagerly, 1)
    }
    override val roundedEdgeVideo: StateFlow<Boolean> get() = com.music.bitchord.data.settings.AppSettings.roundedEdgeVideo
    override fun videoThumbFor(mediaId: String): String? {
        val ref = com.music.bitchord.data.video.VideoMode.cached(mediaId)
        val id = when {
            ref?.site == com.music.bitchord.data.video.VideoRef.Site.YOUTUBE -> ref!!.id
            ref == null && com.music.bitchord.data.LocalLikes.isYouTubeId(mediaId) -> mediaId
            else -> return null
        }
        return "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    }
    override fun autoVideoShade() = com.music.bitchord.data.video.VideoMode.setShadeLevel(0)
    override fun setVideoModeOriginalAudio(on: Boolean) = com.music.bitchord.data.video.VideoMode.setOriginalAudio(on)

    override val musicVideoAspect: StateFlow<Float> get() = MusicVideoEngine.aspect

    override val musicVideoQuality: StateFlow<MusicVideoQualityUi> get() = MusicVideoEngine.quality

    override fun setMusicVideoQuality(height: Int?) = MusicVideoEngine.setQuality(height)

    @Composable
    override fun rememberRemoteArtworkUrl(song: Song?): String? =
        com.music.bitchord.ui.components.rememberRemoteArtworkUrl(song)

    @Composable
    override fun rememberShownAlbum(song: Song): String? {
        val turns by com.music.bitchord.data.covers.SongCovers.version.collectAsStateWithLifecycle()
        val picks by com.music.bitchord.data.covers.CoverOverrides.version.collectAsStateWithLifecycle()
        return androidx.compose.runtime.remember(song, turns, picks) {
            // An album you corrected by hand stays.
            if (com.music.bitchord.data.model.ArtworkOverrides.edited?.invoke(song) != null) song.albumName
            else com.music.bitchord.data.covers.SongCovers.of(song)?.album ?: song.albumName
        }
    }

    @Composable
    override fun rememberCardCover(videoId: String?, thumbnailUrl: String?): String? {
        val turns by com.music.bitchord.data.covers.SongCovers.version.collectAsStateWithLifecycle()
        return androidx.compose.runtime.remember(videoId, thumbnailUrl, turns) {
            videoId?.let { com.music.bitchord.data.covers.SongCovers.ofId(it)?.url } ?: thumbnailUrl
        }
    }

    override fun chooseRelease(song: Song, open: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            val known = runCatching { com.music.bitchord.data.AlbumAppearances.ofRecording(song) }.getOrDefault(emptyList()).filter { it.browseId != null }
            // A song of the catalog: its releases there, read from the phone once the series was opened.
            val all = if (known.size > 1 || !com.music.bitchord.data.catalog.CatalogAlbums.known(song)) known
                else kotlinx.coroutines.withTimeoutOrNull(4_000) { runCatching { com.music.bitchord.data.AlbumAppearances.destinations(song) }.getOrNull() } ?: known
            main.post { if (all.size > 1) com.music.bitchord.ui.components.ReleaseChoice.show(song, all) else open() }
        }
    }

    // Lazy, all three: the player is not the first thing the process does, and
    // none of these objects should be woken for a launch that never opens it.
    override val volume: SystemVolume by lazy { CastAwareVolume(MusicStreamVolume(app), scope) }

    @Composable
    override fun rememberAudioOutputs(): List<AudioOutputDevice> {
        val outputs = rememberAndroidAudioOutputs()
        val cast by CastController.state.collectAsStateWithLifecycle()
        val watch by WearBridge.watchOutput.collectAsStateWithLifecycle()
        // While a receiver is the speaker no output of this phone is the one
        // playing, so none of them is lit; the Cast or watch row is.
        return if (cast.casting || watch.active) outputs.map { it.copy(isActive = false) } else outputs
    }

    @Composable
    override fun rememberOutputPicker(onOpen: () -> Unit): () -> Unit = rememberAndroidOutputPicker(onOpen)

    override fun selectAudioOutput(id: Int?) {
        // Picking an output of this phone is picking this phone: the receiver
        // is let go of, and the music carries on here if it was playing.
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = true)
        AudioRouting.select(id)
        WearBridge.leaveWatchOutput()
    }

    override val watchOutput: StateFlow<WatchOutputUi> by lazy {
        WearBridge.watchOutput
            .map { WatchOutputUi(available = it.available, name = it.name, active = it.active) }
            .stateIn(scope, SharingStarted.Eagerly, WatchOutputUi())
    }

    override fun refreshWatchOutput() = WearBridge.refreshWatchOutput(app)

    override fun selectWatchOutput() {
        // One speaker at a time: a receiver lets go first, quietly, and the
        // watch picks the queue up from where the phone's player is.
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = false)
        WearBridge.selectWatchOutput()
    }

    override val outputFormat: StateFlow<OutputFormatUi> by lazy {
        combine(AudioOutputStatus.current, BitPerfectOutput.status) { status, bitPerfect ->
            status.toOutputFormat(bitPerfect)
        }.stateIn(
            scope,
            SharingStarted.Eagerly,
            AudioOutputStatus.current.value.toOutputFormat(BitPerfectOutput.status.value),
        )
    }

    override val party: StateFlow<PartyUi> by lazy {
        ListenTogether.state
            .map { it.toPartyUi() }
            .stateIn(scope, SharingStarted.Eagerly, ListenTogether.state.value.toPartyUi())
    }

    override suspend fun translateLyrics(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
    ): LyricsTranslationResult =
        when (val result = LyricsTranslation.translate(trackId, lines, targetLanguageTag)) {
            is LyricsTranslation.Result.Translated -> LyricsTranslationResult.Translated(result.lines)
            is LyricsTranslation.Result.SameLanguage -> LyricsTranslationResult.SameLanguage(result.language)
            LyricsTranslation.Result.Unavailable -> LyricsTranslationResult.Unavailable
        }

    override suspend fun romanizeLyrics(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
    ): LyricsRomanizationResult {
        // BitChord Audio: Japanese read as words on the device; the rest goes
        // to the web romanizer as before.
        LyricsTranslation.localTimedRomanizer = { line -> com.music.bitchord.data.lyrics.JapaneseRomanizer.timedWords(line) }
        LyricsTranslation.localRomanizer = { texts ->
            if (com.music.bitchord.data.lyrics.JapaneseRomanizer.isJapanese(texts)) {
                texts.map { com.music.bitchord.data.lyrics.JapaneseRomanizer.romanize(it) ?: return@map null }
                    .takeIf { all -> all.none { it == null } }?.map { it!! }
            } else {
                null
            }
        }
        return when (val result = LyricsTranslation.romanize(trackId, lines, targetLanguageTag)) {
            is LyricsTranslation.RomanizationResult.Romanized -> LyricsRomanizationResult.Romanized(result.lines)
            LyricsTranslation.RomanizationResult.AlreadyRomanized -> LyricsRomanizationResult.AlreadyRomanized
            LyricsTranslation.RomanizationResult.Unavailable -> LyricsRomanizationResult.Unavailable
        }
    }

    override fun showMessage(message: String) {
        main.post { Toast.makeText(app, message, Toast.LENGTH_SHORT).show() }
    }

    override fun lyricsOffset(trackId: String) = com.music.bitchord.data.lyrics.LyricOffsets.flow(trackId)

    override fun nudgeLyrics(trackId: String, lines: List<com.music.bitchord.data.lyrics.LyricLine>, deltaMs: Long) =
        com.music.bitchord.data.lyrics.LyricOffsets.nudge(trackId, lines, deltaMs)

    override fun chooseSource(song: com.music.bitchord.data.model.Song) {
        com.music.bitchord.ui.components.NowPlayingSource.open(song)
    }

    override val notificationIcons get() = com.music.bitchord.playback.NotificationIcons.icons

    override fun askNotificationAccess() {
        main.post { com.music.bitchord.playback.NotificationIcons.ask(app) }
    }

    override fun runQuickAction(id: String, song: com.music.bitchord.data.model.Song) {
        QuickActionBridge.handler?.invoke(id, song)
    }

    override fun albumPageIdOf(song: com.music.bitchord.data.model.Song): String? {
        // BitChord Audio: played from a series page's album: that album.
        song.albumId?.takeIf { it.startsWith(com.music.bitchord.data.catalog.SeriesCatalog.PREFIX) }?.let { return it }
        // BitChord Audio: played from a release of a laid-out artist page: that release.
        song.albumId?.takeIf(com.music.bitchord.data.library.ArtistPages::isRelease)?.let { return it }
        // A song of the catalog: where it first came out, found in [openAlbumOf].
        if (com.music.bitchord.data.catalog.CatalogAlbums.known(song)) return null
        return com.music.bitchord.data.webdav.PcloudAlbums.knownYouTubeAlbum(song) ?: com.music.bitchord.data.webdav.PcloudAlbums.pageIdOf(song)
    }

    override fun openAlbumOf(song: com.music.bitchord.data.model.Song) {
        // BitChord Audio: a song of the catalog opens the release it first came out on
        // (a single before the album that has it too), as the series page lists it.
        if (com.music.bitchord.data.catalog.CatalogAlbums.known(song)) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val first = runCatching { com.music.bitchord.data.catalog.CatalogAlbums.originalOf(song) }.getOrNull()
                if (first != null) {
                    com.music.bitchord.data.webdav.PcloudAlbums.open(first.browseId, song.copy(albumName = first.title, thumbnailUrl = first.cover ?: song.thumbnailUrl))
                } else {
                    main.post { openOwnAlbumOf(song) }
                }
            }
            return
        }
        openOwnAlbumOf(song)
    }

    private fun openOwnAlbumOf(song: com.music.bitchord.data.model.Song) {
        if (com.music.bitchord.data.webdav.WebDavConfig.isWebDavId(song.videoId) &&
            com.music.bitchord.ui.components.PcloudBrowser.openFolderOf(song)
        ) return
        // BitChord Audio: an album name with no page of ours — YouTube Music's album of it.
        if (song.albumName.isNullOrBlank()) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val id = runCatching { com.music.bitchord.data.webdav.PcloudAlbums.resolveYouTubeAlbum(song) }.getOrNull()
                when {
                    id != null -> com.music.bitchord.data.webdav.PcloudAlbums.open(id, song)
                    com.music.bitchord.ui.components.PcloudBrowser.openFolderOf(song) -> Unit
                    else -> showMessage(app.getString(com.music.bitchord.R.string.no_album_metadata))
                }
            }
            return
        }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val id = runCatching { com.music.bitchord.data.webdav.PcloudAlbums.youTubeAlbumId(song) }.getOrNull()
            when {
                id != null -> com.music.bitchord.data.webdav.PcloudAlbums.open(id, song)
                com.music.bitchord.ui.components.PcloudBrowser.openFolderOf(song) -> Unit
                else -> showMessage(app.getString(com.music.bitchord.R.string.no_album_metadata))
            }
        }
    }

    override fun chooseCover(song: com.music.bitchord.data.model.Song) {
        com.music.bitchord.ui.components.CoverPicker.open(song)
    }

    override fun cycleCover(song: com.music.bitchord.data.model.Song) = QuickActionBridge.cycleCover(app, song)

    override fun openQuickActionsEditor() { QuickActionBridge.editorOpen.value = true }

    override fun flagWrongLyrics(song: com.music.bitchord.data.model.Song, source: com.music.bitchord.data.lyrics.LyricsSource?) {
        val lyrics = com.music.bitchord.data.lyrics.EditedLyrics
        // Lyrics you picked or timed: back to the automatic ones.
        if (source == null && lyrics.has(song.videoId)) {
            lyrics.clear(song.videoId)
        } else {
            com.music.bitchord.data.lyrics.BadLyrics.flag(app, song.videoId, source?.name ?: com.music.bitchord.data.lyrics.BadLyrics.OWN)
        }
    }

    override fun saveTimedLyrics(song: com.music.bitchord.data.model.Song, lines: List<com.music.bitchord.data.lyrics.LyricLine>) {
        com.music.bitchord.data.lyrics.EditedLyrics.save(song, lines)
    }

    override fun editLyricAliases(song: com.music.bitchord.data.model.Song) {
        com.music.bitchord.ui.components.LyricAliasEditor.open(song)
    }

    override fun castToRecent() {
        CastController.ensureStarted(app)
        CastController.castToRecent()
    }

    override val castState: StateFlow<CastUi> by lazy {
        CastController.ensureStarted(app)
        CastController.state
            .map { CastUi(supported = it.supported, connectedName = it.connectedName, connecting = it.connecting, recentName = it.recentName) }
            .stateIn(scope, SharingStarted.Eagerly, CastUi())
    }

    @Composable
    override fun CastDialog(hazeState: HazeState, onDismiss: () -> Unit) =
        com.music.bitchord.ui.components.CastDialog(hazeState = hazeState, onDismiss = onDismiss)

    @Composable
    override fun AudioPipelineDialog(hazeState: HazeState, isPlaying: Boolean, onDismiss: () -> Unit) =
        com.music.bitchord.ui.components.AudioPipelineDialog(
            hazeState = hazeState,
            onDismiss = onDismiss,
            isPlaying = isPlaying,
        )

    // The ⋯ menu's own material: a still of the player, blurred under each
    // panel exactly as [menuBackdropFrost] blurs it under the menu. Below
    // Android 12 there is no RenderEffect to blur it with.
    @Composable
    override fun rememberPlayerFrost(): PlayerFrost? {
        if (!isGlassSupported()) return null
        val backdrop = rememberSnapshotBackdrop()
        return remember(backdrop) { BackdropPlayerFrost(backdrop) }
    }

    // The phone is the platform that can turn picked lyrics into a picture: a
    // bitmap, a canvas, the gallery and the chooser are all Android's here. The
    // desktop has no answer to it, so it never sees the pick mode at all.
    override val lyricsShareAvailable: Boolean get() = true

    @Composable
    override fun LyricsShareSheet(
        hazeState: HazeState,
        request: LyricsShareRequest,
        onDismiss: () -> Unit,
    ) = AndroidLyricsShareSheet(hazeState = hazeState, request = request, onDismiss = onDismiss)
}

/**
 * The output's format line, and whether the track is reaching the DAC
 * bit-perfect. On the exclusive output the format is the one written to
 * the DAC, not the ordinary AudioTrack's, which is idle meanwhile.
 */
private fun AudioOutputStatus.Snapshot.toOutputFormat(bitPerfect: BitPerfectOutput.Status): OutputFormatUi {
    val encoding = if (bitPerfect.active) "${bitPerfect.outputBits}-bit PCM" else AudioOutputStatus.encodingLabel(this)
    val rate = (if (bitPerfect.active) bitPerfect.sampleRateHz else actualSampleRateHz)?.takeIf { it > 0 }
    val format = if (rate == null) {
        encoding
    } else {
        "$encoding · ${"%.1f".format(Locale.ROOT, rate / 1000f).removeSuffix(".0")} kHz"
    }
    val dacLimited = bitPerfect.active && bitPerfect.dacLimited
    return OutputFormatUi(
        summary = if (dacLimited) "$format · DAC max" else format,
        bitPerfect = bitPerfect.active && bitPerfect.exact,
        dacLimited = dacLimited,
    )
}

private fun ListenTogether.State.toPartyUi() = PartyUi(
    inParty = inParty,
    controlsLocked = controlsLocked,
    members = members,
    you = you,
    code = code,
)

/**
 * The volume bar's level: the receiver's while the music is on one, the DAC's
 * own while direct USB output drives it, the music stream's otherwise. The two are different numbers on different devices, and
 * the bar must never show one while moving the other.
 */
private class CastAwareVolume(
    private val system: SystemVolume,
    scope: CoroutineScope,
) : SystemVolume {
    override val level: StateFlow<Float> = combine(
        system.level,
        CastController.volume,
        CastController.state.map { it.casting },
        WearBridge.watchOutput,
        DacVolume.level,
    ) { phone, receiver, casting, watch, dac ->
        when {
            casting -> receiver
            watch.active -> watch.volume
            // Direct USB: the music stream no longer reaches the DAC, so its
            // own hardware volume is the only one that means anything.
            dac != null -> dac
            else -> phone
        }
    }
        .stateIn(scope, SharingStarted.Eagerly, system.level.value)

    override fun set(level: Float) {
        when {
            CastController.state.value.casting -> CastController.setVolume(level)
            WearBridge.watchOutput.value.active -> WearBridge.setWatchVolume(level)
            DacVolume.level.value != null -> DacVolume.set(level)
            else -> system.set(level)
        }
    }

    override fun refresh() = system.refresh()
}

/**
 * The music stream's volume. Hardware keys and the system panel change it
 * behind the app's back, so Settings is watched and the level follows.
 */
private class MusicStreamVolume(private val context: Context) : SystemVolume {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val _level = MutableStateFlow(read())
    override val level: StateFlow<Float> = _level.asStateFlow()

    init {
        context.contentResolver.registerContentObserver(
            Settings.System.CONTENT_URI,
            true,
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = refresh()
            },
        )
    }

    private fun max(): Int = manager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15

    private fun read(): Float =
        (manager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0).toFloat() / max()

    override fun set(level: Float) {
        manager?.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max()).roundToInt(), 0)
    }

    override fun refresh() {
        _level.value = read()
    }
}

private class BackdropPlayerFrost(private val backdrop: SnapshotBackdrop) : PlayerFrost {
    @Composable
    override fun Modifier.frostSource(): Modifier = snapshotBackdropSource(backdrop)

    override fun capture() = backdrop.capture()

    override fun release() = backdrop.release()

    override fun Modifier.frostPanel(shape: Shape, fill: Color): Modifier = menuBackdropFrost(backdrop, shape, fill)
}
