package com.music.bitchord

import android.app.Application
import androidx.annotation.OptIn
import androidx.compose.ui.ComposeUiFlags
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.media3.common.util.UnstableApi
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import okhttp3.OkHttpClient
import com.music.bitchord.auth.AuthStore
import com.music.bitchord.data.DebugLog
import com.music.bitchord.data.YouTubeThumbnailFallback
import com.music.bitchord.data.lyrics.LyricsTranslation
import androidx.appcompat.app.AppCompatDelegate
import com.music.bitchord.ui.player.AndroidPlayerHost
import com.music.bitchord.ui.player.PlayerPlatform
import com.music.bitchord.data.canvas.CanvasCache
import com.music.bitchord.data.smb.SmbCoverFetcher
import com.music.bitchord.data.webdav.WebDavCoilAuth
import com.music.bitchord.data.canvas.SpotifyToken
import com.music.bitchord.data.spotify.SpotifyLibrary
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.LastPlayed
import com.music.bitchord.playback.BoundedContextPersistence
import com.music.bitchord.playback.OriginalVersion
import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.innertube.AndroidStreamHooks
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.scrobbling.LastFM
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.SearchHistory
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.stats.ArtistFacts
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.download.Downloads
import com.music.bitchord.download.PlaylistSync
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

class BitChordApplication : Application(), SingletonImageLoader.Factory, Configuration.Provider {

    init {
        // SLF4J (through Ktor) has no provider here and says so on System.err, which
        // R8's Log stripping cannot reach. Only errors from its own setup in a release
        // build. In the constructor, ahead of the content providers that can reach it first.
        if (!BuildConfig.DEBUG) System.setProperty("slf4j.internal.verbosity", "ERROR")
    }

    /** Asked for on first use rather than at launch; see [PlaylistSync.init]. */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    @OptIn(UnstableApi::class)
    @kotlin.OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate() {
        super.onCreate()
        // BitChord Audio: the running log and crash reports, first of all.
        com.music.bitchord.data.webdav.CloudFolder.init(this)
        com.music.bitchord.data.CrashLog.init(this)
        com.music.bitchord.data.LogUpload.init(this)
        // BitChord Audio: one rule of "the same song" for the stars and for what is playing.
        com.music.bitchord.data.model.PlayingRow.isSame = com.music.bitchord.data.AlbumAppearances::isPlaying
        com.music.bitchord.playback.tv.TvLink.init(this)
        com.music.bitchord.data.MemoryWatch.start(this)
        com.music.bitchord.data.MotionWatch.start(this)
        com.music.bitchord.data.JobCost.clock = android.os.Debug::threadCpuTimeNanos
        com.music.bitchord.data.CrashLog.context = {
            val cast = com.music.bitchord.playback.cast.CastController.state.value
            listOf("Cast: $cast")
        }
        // BitChord Audio: the Cast framework up at start, so a session the app
        // lost (a crash mid-cast) is found and taken up again straight away.
        com.music.bitchord.playback.cast.CastController.ensureStarted(this)
        // …and each time the app comes to the front without one.
        runCatching {
            androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                    com.music.bitchord.playback.cast.CastController.rejoinIfLost()
                }
            })
        }
        // BitChord Audio: night work steps aside while the app is in use.
        com.music.bitchord.data.BackgroundHours.init(this)
        // BitChord Audio: the app's biggest stores, by size, in the log — what each costs in
        // memory to read whole shows here (downloads and caches left out).
        Thread {
            runCatching {
                val big = filesDir.listFiles().orEmpty()
                    .filter { it.isFile && it.length() > 512 * 1024 }
                    .sortedByDescending { it.length() }
                    .take(12)
                if (big.isNotEmpty()) {
                    com.music.bitchord.data.TrackLog.d(
                        "BitChord",
                        "stores: " + big.joinToString(" · ") { "${it.name} ${it.length() / 1024} KB" },
                    )
                }
            }
        }.start()
        // BitChord Audio: settings synced from pCloud last session go in
        // before anything reads them.
        com.music.bitchord.data.sync.SettingsSync.applyPending(this)
        com.music.bitchord.data.library.PrefsDocs.applyPending(this)
        // The player is drawn by the shared UI module; this is what it reads
        // underneath — settings, the Canvas decoder, outputs, the party.
        AndroidStreamHooks.installEarly()
        PlayerPlatform.install(AndroidPlayerHost(this))
        com.music.bitchord.ui.AppUi.install(com.music.bitchord.ui.AndroidAppUiHost)
        // The shared data layer (lyrics, the YouTube Music client) logs to
        // logcat on debug builds only, as the app's own DebugLog always has.
        if (BuildConfig.DEBUG) {
            DebugLog.sink = DebugLog.Sink { level, tag, message, error ->
                when (level) {
                    'D' -> android.util.Log.d(tag, message, error)
                    'I' -> android.util.Log.i(tag, message, error)
                    'W' -> android.util.Log.w(tag, message, error)
                    else -> android.util.Log.e(tag, message, error)
                }
            }
        } else {
            // BitChord Audio: the shared layer's lines go to the running log
            // (CrashLog), so a crash report says what led up to it.
            DebugLog.sink = DebugLog.Sink { level, tag, message, error ->
                when (level) {
                    'D' -> com.music.bitchord.data.TrackLog.d(tag, message)
                    'I' -> com.music.bitchord.data.TrackLog.i(tag, message)
                    'W' -> if (error != null) com.music.bitchord.data.TrackLog.w(tag, message, error) else com.music.bitchord.data.TrackLog.w(tag, message)
                    else -> if (error != null) com.music.bitchord.data.TrackLog.e(tag, message, error) else com.music.bitchord.data.TrackLog.e(tag, message)
                }
            }
            // R8 strips android.util.Log from a release build (proguard-rules.pro);
            // this stops Media3 composing the lines it would have handed it.
            androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
            // java.util.logging reaches logcat without android.util.Log, through
            // the handler Android installs on its root logger — the Discord
            // gateway's connection chatter went out that way.
            java.util.logging.LogManager.getLogManager().reset()
            java.util.logging.Logger.getLogger("").level = java.util.logging.Level.OFF
        }
        // Compose re-votes the window's frame rate from dispatchDraw on every
        // frame (API 35+), and Samsung's View logs each vote together with a
        // stack walk of its caller: measured on an S22, 8,000 lines in two
        // minutes, two stack traces built on the main thread per frame. The app
        // asks for its refresh rate itself (MainActivity.applyPerformanceMode),
        // so those votes buy nothing — and they kept resetting that request.
        ComposeUiFlags.isAdaptiveRefreshRateEnabled = false
        // The Spotify library and import live in the shared module; the tokens are the WebView's.
        SpotifyLibrary.auth = SpotifyLibrary.Auth {
            SpotifyToken.accessToken()?.let { SpotifyLibrary.Tokens(it, SpotifyToken.clientToken()) }
        }
        // The per-app language picker, which YouTube Music's `hl` follows.
        // Full tag (zh-Hant / zh-Hans preserved); Innertube maps to hl/gl.
        Innertube.appLanguage = { AppCompatDelegate.getApplicationLocales().get(0)?.toLanguageTag() }
        migrateScriptOnlyAppLocale()
        // BitChord Audio: translations kept for good, on the phone and in pCloud.
        com.music.bitchord.data.lyrics.TranslationMirror.init(this)
        // PlaybackService shares this process, so seeding the cookie here means
        // stream resolution is authenticated from the first play onwards.
        authStore = AuthStore(this)
        // Opened off the main thread, alongside everything below: none of these
        // reads a setting or the session, and between them they are the slowest
        // opens at startup — SourceRegistry's encrypted store most of all.
        // Started only once [AuthStore] exists, because both encrypted stores
        // share one keystore master key and a first launch must not have two
        // threads racing to create it. BitChord Audio: consumers wait on their
        // own latches instead of blocking Application.onCreate().
        SourceRegistry.beginAsyncInit()
        CanvasCache.beginAsyncInit()
        thread(name = "startup-init") {
            try {
                SourceRegistry.init(this)
            } finally {
                SourceRegistry.finishAsyncInit()
            }
            AndroidStreamHooks.initInnerTubeX(this)
            // Its own directory: canvas clips are looping video, not audio, and
            // belong in a cache AudioCache's own limit and eviction policy were
            // never sized for. See CanvasCache's doc for why this one exists at
            // all — it is the fix for canvas clips re-fetching the same few
            // seconds of video from the network on every loop.
            try {
                CanvasCache.init(this)
            } finally {
                CanvasCache.finishAsyncInit()
            }
        }
        // Migration-safe: an old single cookie becomes the first encrypted
        // session, while newer installs restore the profile the listener chose.
        val restoredSession = authStore.activeSession
        if (restoredSession != null && authStore.activeAccountId == null) {
            authStore.select(restoredSession.accountId, restoredSession.activeProfileId)
        }
        authStore.cookie = restoredSession?.cookie
        Innertube.cookie = restoredSession?.cookie
        // Which account that cookie actually acts as. Read here rather than on
        // demand so the answer is usually in hand before the first request needs
        // it: a play registered under the wrong account is indistinguishable, to
        // the listener, from one that was never registered at all. Fire and
        // forget — every caller works without it, just less precisely.
        if (restoredSession != null) {
            // After the cookie, never before: setting the cookie clears any
            // channel the last session was acting as, so restoring the choice
            // first would restore it into the value about to be wiped.
            restoredSession.profiles.firstOrNull { it.profileId == restoredSession.activeProfileId }
                ?.let { Innertube.selectChannel(it.pageId, it.dataSyncId, it.authUser) }
            CoroutineScope(Dispatchers.IO + com.music.bitchord.data.JobCost("BitChordApplication")).launch { Innertube.ensureSessionScope() }
        }
        AppSettings.init(this, authStore)
        com.music.bitchord.data.LikedMusicCache.init(this)
        com.music.bitchord.data.LikedMusicCache.activeProfile = { authStore.activeProfileId }
        com.music.bitchord.data.library.LikeBook.init(this)
        com.music.bitchord.data.PlaylistPageCache.init(this)
        com.music.bitchord.data.covers.OfflineCovers.init(this)
        com.music.bitchord.data.SongVersions.init(this)
        // BitChord Audio: official Latin names beside names in other scripts.
        com.music.bitchord.data.names.OfficialNames.init(this)
        val namesRedraw = Runnable { com.music.bitchord.ui.components.ShownSongs.bump() }
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val redraw: () -> Unit = { mainHandler.removeCallbacks(namesRedraw); mainHandler.postDelayed(namesRedraw, 400) }
        com.music.bitchord.data.names.OfficialNames.onChanged = redraw
        com.music.bitchord.data.names.AutoLatin.onReady = redraw
        com.music.bitchord.data.NoRecommend.init(filesDir)
        com.music.bitchord.data.sources.SongOrigins.init(this)
        com.music.bitchord.data.video.VideoMode.init(this)
        com.music.bitchord.data.video.PcloudVideos.init(this)
        com.music.bitchord.playback.smart.VideoAligner.init(this)
        com.music.bitchord.data.CloudBackup.init(this)
        // Lets the lyrics sources match a romaji name against a Japanese one.
        com.music.bitchord.data.sources.JapaneseReading.init(this)
        com.music.bitchord.data.lyrics.CrossScript.romanize = { com.music.bitchord.data.sources.JapaneseReading.romaji(it) }
        com.music.bitchord.data.autoeq.AutoEq.init(this)
        com.music.bitchord.data.scrobbling.OtherAppsScrobble.init(this)
        com.music.bitchord.data.HomeSections.init(this)
        com.music.bitchord.data.webdav.WebDavRepository.init(this)
        com.music.bitchord.data.MergedLibrary.init(this)
        com.music.bitchord.data.lyrics.LyricAliases.init(this)
        // After AppSettings: fetches Automix's models as soon as Automix is on,
        // rather than waiting for the first song it would mix.
        com.music.bitchord.playback.smart.AutomixModels.install(this)
        // Restores the addon token, so the first search after a process restart
        // doesn't have to attest the device again.
        com.music.bitchord.data.sources.addon.AddonAuth.init(this)
        // Before anything resolves a track: an addon with `checkValidLossless`
        // is gated on this, and the gate reads "no" until it has looked.
        com.music.bitchord.playback.audio.LosslessOutput.init(this)
        // Restores a party this device is still a member of, so a process death
        // mid-session is something the rest of the party never sees. The socket
        // and the clock offset are not restored — both are re-established on
        // the next connect, which is the only way to be sure they are current.
        ListenTogether.init(this)
        SearchHistory.init(this)
        LastPlayed.init(this)
        BoundedContextPersistence.init(this)
        com.music.bitchord.playback.PartyPersonalQueueStash.init(this)
        // Which tracks the listener has reverted to YouTube's own upload. Read
        // by [Song.toMediaItem], so it has to be open before the restart
        // snapshot below is turned back into queue items.
        OriginalVersion.init(this)
        com.music.bitchord.playback.YouTubeRefusals.init(this)
        com.music.bitchord.data.video.SongVideos.init(this)
        // BitChord Audio: a song YouTube Music blocks here is never asked of it, whoever asks.
        com.music.bitchord.data.innertube.StreamResolver.blockedHere = { id ->
            if (com.music.bitchord.data.library.LibraryLinks.isBlocked(id)) getString(R.string.youtube_blocked_here) else null
        }
        com.music.bitchord.playback.VerifiedCopies.init(this)
        com.music.bitchord.data.sync.SettingsSync.start(this)
        com.music.bitchord.data.library.PrefsDocs.start(this)
        // What's already saved to Downloads, so the song menu can say so
        // without a media-store query per row.
        Downloads.init(this)
        com.music.bitchord.download.DownloadedCopies.start()
        com.music.bitchord.download.KeptPlaylists.init(this)
        com.music.bitchord.data.OwnLibrary.init(this)
        com.music.bitchord.data.ArtistReleases.init(this)
        com.music.bitchord.playback.SmartShuffle.init(this)
        com.music.bitchord.data.SongFamily.init(this)
        // BitChord Audio: the songs' DNA (credits, story, connections), kept on the phone.
        com.music.bitchord.data.dna.SongDna.init(this)
        com.music.bitchord.data.catalog.SeriesCatalog.init(this)
        com.music.bitchord.data.catalog.SeriesShelf.init(this)
        com.music.bitchord.data.catalog.ListedNames.init(this)
        // BitChord Audio: the catalog v3's manifest asked for as the app opens (then every 30 min on Wi-Fi).
        CoroutineScope(Dispatchers.IO + com.music.bitchord.data.JobCost("BitChordApplication")).launch {
            kotlinx.coroutines.delay(20_000)
            runCatching { com.music.bitchord.data.catalog.SeriesCatalog.refresh() }
        }
        com.music.bitchord.playback.smart.AudioCheck.init(this)
        com.music.bitchord.data.cleanup.Gemini.init(this)
        com.music.bitchord.data.cleanup.CleanNow.init(this)
        com.music.bitchord.data.cleanup.UploadNames.init(this)
        com.music.bitchord.data.webdav.CloudCopies.init(this)
        com.music.bitchord.data.library.StarredToLibrary.init(this)
        com.music.bitchord.data.library.NewReleasesFilter.init(this)
        com.music.bitchord.data.library.ReplacedFiles.init(this)
        Downloads.exportExisting(this) // BitChord Audio: finishes moving downloads out to Music/BitChord
        Downloads.backfillArtwork(this) // BitChord Audio: covers for downloads saved without one
        com.music.bitchord.data.covers.OfflineCovers.sweep(this, afterMs = 40_000) // and in every list, offline
        // After both of the things a check reads: the setting and the record.
        PlaylistSync.init(this)
        // Before anything could run a scheduled backup: its worker reads the
        // account and the schedule this loads.
        com.music.bitchord.data.backup.DriveBackup.init(this)
        // The device's own listening record. Opened here rather than in
        // PlaybackService because the Replay page reads it from the UI side and
        // both live in this process — one owner, one directory.
        ListeningStats.init(this)
        // After AppSettings, whose switch decides whether half of it runs.
        ArtistFacts.init(this)
        // One cache directory can only be opened once per process, and
        // PlaybackService shares this one — so it's opened here, not there.
        AudioCache.init(this)
        // The offscreen WebView that mints a Spotify access token from the
        // listener's own session cookie needs a Context, and nothing in the
        // suspend call chain that reaches it (a track's canvas lookup) has
        // one to hand — see SpotifyToken's doc for why.
        SpotifyToken.init(this)
        com.music.bitchord.data.canvas.ArtistImages.init(this)
        com.music.bitchord.data.AlbumReference.init(this)
        com.music.bitchord.data.ArtistTopTracks.init(this)
        com.music.bitchord.data.video.VkVideo.init(this)
        // A sideloaded update is just a new APK over the old one, so app data —
        // including whatever the old build left in the image cache — survives
        // it untouched. Wipe that on the first launch of a higher versionCode so
        // a format change between builds can't serve stale bytes.
        //
        // The song cache is deliberately *not* wiped here any more. It is the
        // Cached songs folder and what plays offline, and clearing it on every
        // update is what made the whole folder disappear overnight whenever a
        // new build was installed. A build that really does change its keys or
        // its bytes says so through AudioCache's own cache format instead.
        // BitChord Audio: keep the 250 MB Coil disk cache across APK updates unless the explicit
        // image cache schema version is bumped.
        AppSettings.consumeVersionUpdate(BuildConfig.VERSION_CODE)
        if (AppSettings.consumeImageCacheSchemaUpdate(IMAGE_CACHE_SCHEMA_VERSION)) {
            SingletonImageLoader.get(this).let { loader ->
                loader.memoryCache?.clear()
                loader.diskCache?.clear()
            }
        }
        // Initialize LastFM with saved settings if available
        initLastfm()
        // The public "apps open right now" count; see Presence.
        com.music.bitchord.data.presence.AndroidPresence.install(this)
    }

    /**
     * Coil's own transport, separate from [Http][com.music.bitchord.data.Http]'s
     * playback-tuned client.
     *
     * Wikimedia (which serves signature art) answers generic clients with
     * HTTP 403 under its User-Agent policy, so every image request carries an
     * identifying agent. Anything else falls through to Coil's own fetchers.
     */
    private val coilHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header(
                            "User-Agent",
                            "BitChord/${BuildConfig.VERSION_NAME} (Android; +https://github.com/kushagrasinghx/BitChord)",
                        )
                        .build(),
                )
            }
            .addNetworkInterceptor(com.music.bitchord.data.DataUse.interceptor)
            .build()
    }

    /**
     * Artwork loading, which was previously left entirely on Coil's defaults.
     *
     * The defaults aren't unreasonable, but the disk cache is sized at 2% of
     * free space — which on a full phone is the 10MB floor, a few screens of
     * covers, and covers are exactly the thing worth still having tomorrow.
     * Naming a directory alongside it keeps that cache somewhere identifiable
     * rather than in the process's temp dir.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            // Covers on the WebDAV server need the credential or every one
            // of them 401s — which reads as "this track has no artwork".
            // Coil's own transport never sees Http.client's interceptor, so
            // the header is attached per request instead. See WebDavCoilAuth.
            .components {
                // BitChord Audio: a cover a song has for this play, else the song's own.
                add(com.music.bitchord.data.covers.SongCovers.CoilInterceptor())
                // BitChord Audio: first of all, while the address is still YouTube's: its black bands off.
                add(com.music.bitchord.data.ThumbnailBands())
                // BitChord Audio: the picture inside a pCloud file, for cards with no picture file.
                add(com.music.bitchord.data.remote.RemoteArtworkStore.CoilInterceptor())
                // BitChord Audio: the library's covers, small ones for rows and cards. Before the kept
                // copies: a cover that can't be had falls back on an address that may have one.
                add(com.music.bitchord.data.covers.LibraryCoverLoad())
                // BitChord Audio: a downloaded song's cover from the copy kept on the phone,
                // so lists show it offline. See OfflineCovers.
                add(com.music.bitchord.data.covers.OfflineCovers.CoilInterceptor())
                add(WebDavCoilAuth())
                // A larger YouTube cover than the video has 404s; this
                // falls back to the size every video has. See the class.
                add(YouTubeThumbnailFallback())
                // Covers filed on the SMB share; anything else falls
                // through to Coil's own fetchers. See SmbCoverFetcher.
                add(SmbCoverFetcher.Factory())
                // Artist signatures are usually SVG, which Coil can't
                // decode without this. See ArtistSignatureRepository.
                add(SvgDecoder.Factory())
                // Wikimedia 403s Coil's default client; see [coilHttpClient].
                // BitChord Audio: covers on the WebDAV server go through Http.client, whose
                // interceptor answers through pCloud's API when its WebDAV fails — on Coil's
                // own client a series page's covers and header failed until opened again.
                add(OkHttpNetworkFetcherFactory(callFactory = {
                    okhttp3.Call.Factory { request ->
                        val host = request.url.host
                        if (com.music.bitchord.data.webdav.WebDavAuth.shouldAuthorize(host) ||
                            com.music.bitchord.data.webdav.PcloudApiBridge.isPcloudHost(host)
                        ) com.music.bitchord.data.Http.client.newCall(request) else coilHttpClient.newCall(request)
                    }
                }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    // BitChord Audio: 36 MB RAM (the preserved 250 MB disk cache holds the rest),
                    // trimming ~28 MB PSS against OnePlus o-kill(40).
                    .maxSizeBytes(36L * 1024 * 1024)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    // BitChord Audio: the series' cards alone (a wallpaper and a logo each) take some 70 MB.
                    .maxSizeBytes(250L * 1024 * 1024)
                    .build()
            }
            // Covers arriving with a hard cut read as the list flickering as
            // it scrolls; a short fade reads as them developing.
            .crossfade(200)
            .allowHardware(!emulatedGpu)
            .build()

    /**
     * Whether graphics here go through an emulator's GL translator rather than
     * a real GPU driver — see [newImageLoader].
     *
     * On BlueStacks (Android 9) uploading a hardware bitmap aborts the whole
     * process: the renderer turns a cover into a texture, the translator
     * answers GL_INVALID_ENUM, and hwui's own error check kills the app —
     * `glGenTextures error! GL_INVALID_ENUM`, from RenderThread, each time the
     * app came back to the foreground with a 640px cover to decode. Covers in
     * ordinary bitmaps never take that path.
     *
     * Asked of the driver on disk rather than of build properties, because
     * emulators spoof those — BlueStacks reports itself as a Qualcomm Galaxy
     * S22. `libEGL_emulation` is the AOSP emulator's translator, which no
     * phone ships.
     */
    private val emulatedGpu: Boolean by lazy {
        listOf("/vendor/lib64", "/vendor/lib", "/system/lib64", "/system/lib")
            .any { java.io.File("$it/egl/libEGL_emulation.so").exists() }
    }

    private fun initLastfm() {
        val sessionKey = AppSettings.lastfmSessionKey.value
        if (sessionKey.isBlank()) return
        val endpoint = AppSettings.lastfmEndpoint.value.ifBlank { LastFM.DEFAULT_API_ENDPOINT }
        val apiKey = AppSettings.lastfmApiKey.value.trim()
        val secret = AppSettings.lastfmSecret.value.trim()
        if (apiKey.isBlank() || secret.isBlank()) return
        LastFM.configure(
            endpoint = endpoint,
            apiKey = apiKey,
            secret = secret,
            sessionKey = sessionKey,
        )
    }

    companion object {
        lateinit var authStore: AuthStore
            private set

        /**
         * One-time move from region-less script tags to regional ones.
         *
         * Early builds of the Simplified/Traditional picker stored `zh-Hant` /
         * `zh-Hans`. Android Views resolve those (script qualifiers), but the
         * shared Compose resources only match language + region — so Settings
         * read Traditional while the player read Simplified. Regional tags
         * match on both systems. Bare `zh` is left alone: it historically
         * meant Simplified.
         */
        private fun migrateScriptOnlyAppLocale() {
            val current = AppCompatDelegate.getApplicationLocales().get(0)?.toLanguageTag()
            val replacement = when (current) {
                "zh-Hant" -> "zh-TW"
                "zh-Hans" -> "zh-CN"
                else -> return
            }
            AppCompatDelegate.setApplicationLocales(
                androidx.core.os.LocaleListCompat.forLanguageTags(replacement),
            )
        }

        /** BitChord Audio: bump only when cached image formats/keys change incompatibly. */
        private const val IMAGE_CACHE_SCHEMA_VERSION = 1
    }
}
