package com.music.bitchord.data.innertube

import com.music.bitchord.data.MonotonicClock
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.InnerTubeLogLevel
import com.metrolist.innertubex.InnerTubeLogger
import com.metrolist.innertubex.cipher.PlayerConfigRepository
import com.metrolist.innertubex.cipher.RemotePlayerConfigStore
import com.metrolist.innertubex.cipher.YouTubeCipherService
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.InnerTubeExtractor
import com.metrolist.innertubex.extraction.PoTokenResult
import com.metrolist.innertubex.extraction.TokenProvider
import com.metrolist.innertubex.extraction.TokenProviderCapabilities

import com.metrolist.innertubex.extraction.strategy.PoTokenProviderKind
import com.metrolist.innertubex.extraction.YtConfigParserImpl
import com.metrolist.innertubex.extraction.generateClientPlaybackNonce
import com.metrolist.innertubex.models.YouTubeLocale
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** YouTube stream extraction through InnerTubeX's live-benchmarked client catalog and cipher tiers. */
object InnerTubeXResolver {

    private const val TAG = "BitChord"

    /** A stream InnerTubeX found, and the identity its media fetch has to wear. */
    class Extracted(
        val videoId: String,
        val url: String,
        val kbps: Int,
        val mimeType: String,
        val loudnessDb: Double?,
        val clientName: String,
        /** InnerTubeX's catalog id for the exact client variant; what exclusions key on. */
        val profileId: String,
        val headers: Map<String, String>,
    )

    /**
     * Where the remote player config is remembered between runs — the phone's
     * SharedPreferences, a properties file on the desktop.
     */
    interface ConfigStore {
        fun getString(key: String): String?
        fun getLong(key: String): Long?
        fun putString(key: String, value: String)
        fun putLong(key: String, value: Long)
    }

    /** Whether InnerTubeX's DEBUG lines reach the track log — the phone's debug builds. */
    @Volatile
    var debugLogging: Boolean = false

    private var prefs: ConfigStore? = null
    private var poTokens: TokenProvider? = null
    private var playerDir: File? = null
    private var warmup: Job? = null

    /**
     * @param filesDir where the preprocessed EJS players are kept.
     * @param poTokenProvider the platform's BotGuard minter — the phone's
     *   WebView one. Null where there is none, which leaves the clients that
     *   need a PoToken out of the catalog.
     */
    fun init(
        filesDir: File,
        store: ConfigStore,
        poTokenProvider: TokenProvider?,
        /** BitChord Audio: what the first [warm] waits for; a song that needs YouTube before then prepares it itself. */
        warmWhen: suspend () -> Unit = { delay(WARM_DELAY_MS) },
    ) {
        prefs = store
        poTokens = poTokenProvider
        playerDir = File(filesDir, "innertubex_players").apply { mkdirs() }
        scope.launch {
            cipherService.setPreprocessedPlayerCache(::readPlayer, ::writePlayer)
            warm(warmWhen)
        }
    }

    /**
     * Pays the cold costs before a track needs them: the player config, the EJS
     * solver (8.7s in QuickJS when zemer-cipher lacks the player's hash), and the
     * BotGuard WebView behind WEB_REMIX's PoToken. Measured cold, those put an
     * age-restricted track 15-20s from first audio when paid on the play path.
     */
    private fun warm(wait: suspend () -> Unit = {}) {
        warmup?.cancel()
        warmup = scope.launch(WarmingUp) {
            wait()
            val start = MonotonicClock.nowMs()
            runCatching {
                innerTube.cookie = Innertube.cookie
                innerTube.visitorData = Innertube.ensureVisitorData()
                innerTube.locale = YouTubeLocale(gl = Innertube.currentRegion, hl = Innertube.currentLanguage)
                inUse {
                    roomForSolver()
                    extractor.prewarm()
                }
            }.onFailure { if (it is CancellationException) throw it }
                .onFailure { TrackLog.w(TAG, "InnerTubeX warm-up failed: ${it.message}") }
                .onSuccess { TrackLog.d(TAG, "InnerTubeX warmed in ${MonotonicClock.nowMs() - start}ms") }
        }
    }

    /**
     * EJS preprocessed players, kept across processes. Solving a player from
     * scratch is the 8.7s step; a preprocessed one is reused per player version,
     * so only the first launch after YouTube rotates its player pays it.
     */
    private fun readPlayer(key: String): String? =
        playerDir?.let { File(it, key) }?.takeIf { it.isFile }?.readText()

    private fun writePlayer(key: String, value: String?) {
        val dir = playerDir ?: return
        val file = File(dir, key)
        if (value == null) {
            file.delete()
            return
        }
        val tmp = File(dir, "$key.tmp")
        tmp.writeText(value)
        tmp.renameTo(file)
        // Players rotate every few days; only the newest are worth their megabytes.
        dir.listFiles()?.filter { !it.name.endsWith(".tmp") }?.sortedByDescending { it.lastModified() }
            ?.drop(KEPT_PLAYERS)?.forEach { it.delete() }
    }

    /** Marks the warm-up's coroutine: no PoToken is minted for it. */
    private object WarmingUp : kotlin.coroutines.AbstractCoroutineContextElement(WarmingUpKey)
    private object WarmingUpKey : kotlin.coroutines.CoroutineContext.Key<WarmingUp>

    /** The installed PoToken provider, or one that can mint nothing when there is not one. */
    private val tokenProvider = object : TokenProvider {
        override val capabilities: TokenProviderCapabilities
            get() = poTokens?.capabilities ?: TokenProviderCapabilities(providers = emptySet(), usesWebView = false)

        override suspend fun getPoToken(videoId: String, visitorData: String, cookie: String?): PoTokenResult? {
            // BitChord Audio: the warm-up doesn't open the hidden BotGuard WebView (up to ~290 MB
            // of native memory at start-up); it is made the first time a track needs a token.
            if (kotlinx.coroutines.currentCoroutineContext()[WarmingUpKey] != null) return null
            return poTokens?.getPoToken(videoId, visitorData, cookie)
        }

        override suspend fun close() {
            poTokens?.close()
        }
    }

    private val http = HttpClient(OkHttp) {
        engine { preconfigured = Http.client }
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true })
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 20_000
        }
        expectSuccess = false
    }

    private val logger = InnerTubeLogger { event ->
        if (event.level == InnerTubeLogLevel.DEBUG && !debugLogging) return@InnerTubeLogger
        val details = if (event.details.isEmpty()) "" else event.details.entries.joinToString(prefix = " [", postfix = "]") { "${it.key}=${it.value}" }
        val line = "ITX ${event.tag}: ${event.message}$details"
        if (event.level == InnerTubeLogLevel.INFO || event.level == InnerTubeLogLevel.DEBUG) TrackLog.d(TAG, line) else TrackLog.w(TAG, line)
    }

    private val repository = object : PlayerConfigRepository {
        override val enabled: Boolean get() = prefs != null
        override val sourceUrl: String = PLAYER_CONFIG_URL
        override val defaultSourceUrl: String = PLAYER_CONFIG_URL
        override var cachedJson: String
            get() = prefs?.getString("json").orEmpty()
            set(value) { prefs?.putString("json", value) }
        override var cachedAtMs: Long
            get() = prefs?.getLong("cached_at_ms") ?: 0L
            set(value) { prefs?.putLong("cached_at_ms", value) }
        override var cachedSourceUrl: String
            get() = prefs?.getString("source_url").orEmpty()
            set(value) { prefs?.putString("source_url", value) }
        override var cachedEtag: String
            get() = prefs?.getString("etag").orEmpty()
            set(value) { prefs?.putString("etag", value) }
    }

    private val innerTube = InnerTube(http, logger = logger)
    private val remoteStore = RemotePlayerConfigStore(http, repository, logger)
    private val cipherService = YouTubeCipherService(http, remoteStore, logger)
    private val extractor = InnerTubeExtractor(
        configParser = YtConfigParserImpl(http, innerTube, remoteStore, logger),
        cipherService = cipherService,
        innerTube = innerTube,
        tokenProvider = tokenProvider,
        logger = logger,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("InnerTubeXResolver"))

    /** How much works with the link decoder now, and when the last one ended. */
    private var users = 0
    private var release: Job? = null
    private val useLock = Mutex()

    /** For the tests. */
    internal var idleMs = 15 * 60_000L

    /**
     * BitChord Audio: [block] with the link decoder: the solver's engine, the players it has read
     * and the hidden web page that mints tokens (up to some 290 MB outside the app's own memory).
     * They stayed for good after one YouTube song, though most of what plays is your own files.
     * Now they go once nothing has asked for a link in a while; the next song that needs them
     * makes them again (the player it had read is kept on disk).
     */
    private suspend fun <T> inUse(block: suspend () -> T): T {
        useLock.withLock {
            users++
            release?.cancel()
            release = null
        }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                useLock.withLock {
                    if (--users == 0) release = scope.launch {
                        delay(idleMs)
                        useLock.withLock { if (users == 0) letGo() }
                    }
                }
            }
        }
    }

    internal suspend fun usedForTest() = inUse { }

    /** Whoever needs the decoder waits meanwhile (some milliseconds). */
    private suspend fun letGo() = withContext(NonCancellable) {
        runCatching { poTokens?.close() }
        try {
            // Looked up first: closed without this, the solver would take itself for ready.
            val solver = cipherService.javaClass.getDeclaredField("ejs").apply { isAccessible = true }.get(cipherService)
            val ready = solver.javaClass.getDeclaredField("bootstrapped").apply { isAccessible = true }
            cipherService.dispose()
            ready.setBoolean(solver, false)
            roomy = null
            TrackLog.d(TAG, "YouTube link decoder let go of: no link asked for in ${idleMs / 60_000} min")
        } catch (e: Exception) {
            TrackLog.w(TAG, "YouTube link decoder kept: $e")
        }
    }

    /** The solver's engine [roomForSolver] already gave its room to. */
    @Volatile private var roomy: Any? = null

    /**
     * BitChord Audio: more memory for the engine that works out YouTube's links.
     *
     * InnerTubeX gives it 192 MB. Reading a whole YouTube player takes 150 to 170 on a computer
     * and seems to take more on the phone. When it runs out, QuickJS either gives an error, so
     * the player is read again for the next song (seconds of work each time, never kept), or
     * uses an object it had no memory for and takes the app down with it.
     * The memory is only taken while a player is read, once for each player YouTube puts out.
     *
     * The library has no setting for it, hence by name; without it, all goes on as before.
     */
    internal suspend fun roomForSolver(): Any? {
        try {
            val engine = cipherService.javaClass.getDeclaredField("engine").apply { isAccessible = true }.get(cipherService)
            val field = engine.javaClass.getDeclaredField("quickJs").apply { isAccessible = true }
            field.get(engine)?.let { if (it === roomy) return it }
            if (field.get(engine) == null) cipherService.prewarmEjs()
            val js = field.get(engine) ?: return null
            js.javaClass.getMethod("setMemoryLimit", Long::class.javaPrimitiveType).invoke(js, SOLVER_MEMORY)
            roomy = js
            return js
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "YouTube solver left with its own memory limit: $e")
            return null
        }
    }

    private const val SOLVER_MEMORY = 448L * 1024 * 1024

    /** What each minted URL was, so its fetch can be dressed and its refusal attributed. */
    private val minted = ConcurrentHashMap<String, Extracted>()

    /** Clients refused a track mid-playback, by videoId, and until when. */
    private val excluded = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()

    /**
     * InnerTubeX picks one format per ask and has no bitrate ceiling of its own:
     * [maxKbps] only chooses between its smallest and best rungs, and
     * [requireM4a] asks for its best AAC-in-MP4.
     *
     * [uploaded] says [videoId] is one of the signed-in user's own uploads. That
     * changes which clients InnerTubeX will use — authenticated ones only, login
     * cookies first, no embedded fallback — see [UploadedTracks].
     *
     * [premium] says the signed-in account has YouTube Premium. For an Opus ask
     * it sends InnerTubeX down the route age-restricted tracks already take:
     * the signed-in clients first, instead of the anonymous direct ask that
     * answers everything else. Only a signed-in client is offered Premium's
     * ~256kbps Opus (itag 774); the anonymous one tops out at itag 251. The
     * ask is then [AudioQuality.HIGH] — highest bitrate wins — since AUTO's
     * scoring would happily settle for 251. Signed out, InnerTubeX ignores it.
     *
     * @return a stream for [videoId], or null when every client InnerTubeX would
     *   try is refused or [skipClients] has ruled it out.
     * @throws com.metrolist.innertubex.extraction.StreamResolveException with a
     *   reason when InnerTubeX exhausted its catalog.
     */
    suspend fun extract(
        videoId: String,
        maxKbps: Int,
        skipClients: Set<String> = emptySet(),
        requireM4a: Boolean = false,
        uploaded: Boolean = false,
        premium: Boolean = false,
    ): Extracted? = inUse { extractNow(videoId, maxKbps, skipClients, requireM4a, uploaded, premium) }

    private suspend fun extractNow(
        videoId: String,
        maxKbps: Int,
        skipClients: Set<String>,
        requireM4a: Boolean,
        uploaded: Boolean,
        premium: Boolean,
    ): Extracted? {
        innerTube.cookie = Innertube.cookie
        innerTube.visitorData = Innertube.ensureVisitorData()
        innerTube.locale = YouTubeLocale(gl = Innertube.currentRegion, hl = Innertube.currentLanguage)
        roomForSolver()
        // Premium's rung is ~256kbps; a ceiling under that couldn't keep it.
        val premiumOpus = premium && !requireM4a && maxKbps >= PREMIUM_OPUS_KBPS
        val stream = extractor.extract(
            videoId = videoId,
            hints = ContentHints(isUploaded = true.takeIf { uploaded })
                .withPremium(premiumOpus)
                .withStreamCapabilities(allowHls = false, allowSabr = false, allowBoundedRange = true),
            excludedClients = excludedFor(videoId) + skipClients,
            audioQuality = when {
                requireM4a -> AudioQuality.MP4
                maxKbps <= LOW_KBPS -> AudioQuality.LOW
                premiumOpus -> AudioQuality.HIGH
                else -> AudioQuality.AUTO
            },
            clientPlaybackNonce = generateClientPlaybackNonce(),
        ) ?: return null
        check(stream.sabrBootstrap == null) { "SABR is not supported by this playback engine" }
        val mime = stream.mimeType.orEmpty()
        val extracted = Extracted(
            videoId = videoId,
            url = stream.audioUrl,
            kbps = (stream.bitrate ?: 0) / 1000,
            mimeType = if (stream.codecs.isNullOrBlank()) mime else "$mime; codecs=\"${stream.codecs}\"",
            loudnessDb = stream.loudnessDb,
            clientName = stream.clientName,
            profileId = stream.profileId,
            headers = stream.headers,
        )
        if (minted.size >= MAX_REMEMBERED) minted.clear()
        minted[extracted.url] = extracted
        return extracted
    }

    /** A music video's picture: a video-only stream, and the identity its fetch has to wear. */
    class VideoStream(
        val videoId: String,
        val url: String,
        val width: Int,
        val height: Int,
        val mimeType: String,
        val headers: Map<String, String>,
        /** Every height this video is offered at, largest first — what a quality picker lists. */
        val heights: List<Int>,
        /** InnerTubeX's catalog id for the client that minted [url]; what a refusal skips. */
        val profileId: String,
        /** BitChord Audio: the video's own sound, minted alongside — video mode's "original audio". */
        val audioUrl: String? = null,
    ) {
        val aspect: Float get() = if (height > 0) width.toFloat() / height else 0f
    }

    /**
     * The picture for [videoId], at most [maxHeight] tall, for the player to
     * show over its own audio — as the web player's videoDeck does. The audio
     * this resolves alongside is ignored: the main player already has its own.
     *
     * [ageRestricted] matters more for video than for audio: asked for video,
     * InnerTubeX ranks the TV, VR and iOS clients first and WEB_REMIX last, and
     * several of those front-runners can't serve an age-gated video at all, so
     * the request budget goes on `LOGIN_REQUIRED`s. Saying so drops them, puts
     * the signed-in clients first and retries a refused one with a fresh PoToken.
     *
     * @param skipClients profiles refused for this picture already.
     * @return null when InnerTubeX found no video-only stream, which for a
     *   catalogue track (a still image as its "video") is the normal answer.
     * @throws com.metrolist.innertubex.extraction.StreamResolveException with
     *   [AGE_RESTRICTED][com.metrolist.innertubex.extraction.StreamResolveException.Reason.AGE_RESTRICTED]
     *   when every client asked was turned away by the age gate.
     */
    suspend fun extractVideo(
        videoId: String,
        maxHeight: Int,
        skipClients: Set<String> = emptySet(),
        ageRestricted: Boolean = false,
        // BitChord Audio: blocked in this country, so there is no picture of it either.
    ): VideoStream? = if (StreamResolver.blockedHere?.invoke(videoId) != null) null else inUse { extractVideoNow(videoId, maxHeight, skipClients, ageRestricted) }

    private suspend fun extractVideoNow(
        videoId: String,
        maxHeight: Int,
        skipClients: Set<String>,
        ageRestricted: Boolean,
    ): VideoStream? {
        innerTube.cookie = Innertube.cookie
        innerTube.visitorData = Innertube.ensureVisitorData()
        innerTube.locale = YouTubeLocale(gl = Innertube.currentRegion, hl = Innertube.currentLanguage)
        roomForSolver()
        suspend fun ask(extra: Set<String>) = extractor.extract(
            videoId = videoId,
            hints = ContentHints(
                isAgeRestricted = true.takeIf { ageRestricted },
                wantVideo = true,
                maxVideoHeight = maxHeight,
            ).withStreamCapabilities(allowHls = false, allowSabr = false, allowBoundedRange = true),
            excludedClients = excludedFor(videoId) + skipClients + extra,
            audioQuality = AudioQuality.LOW,
            clientPlaybackNonce = generateClientPlaybackNonce(),
        )
        // BitChord Audio: the embedded web player is asked first and, on this phone, fails
        // slowly every time (two 9 s timeouts in the log) before the visionOS client answers
        // — 20 s for a picture. Once a picture has come through another client, the embedded
        // one is left out of the first ask (and asked after, if nothing else answers).
        val skipSlow = !ageRestricted && lastVideoProfile != null && lastVideoProfile?.startsWith("WEB_EMBEDDED") != true
        val stream = (if (skipSlow) runCatching { ask(SLOW_VIDEO_CLIENTS) }.getOrNull() else null)
            ?: ask(emptySet())
            ?: return null
        stream.profileId?.let { lastVideoProfile = it }
        // A live broadcast's video-only URL is a window that ends in seconds,
        // like its audio one; no picture beats a frozen one.
        val url = stream.videoUrl?.takeUnless(StreamResolver::isLiveUrl) ?: return null
        val width = stream.videoWidth ?: 0
        val height = stream.videoHeight ?: 0
        val mime = stream.videoMimeType.orEmpty()
        TrackLog.d(
            TAG,
            "video: ${width}x$height $mime ${stream.videoCodecs.orEmpty()} via ${stream.profileId}" +
                if (ageRestricted) " (age-restricted)" else "",
            about = videoId,
        )
        return VideoStream(
            videoId = videoId,
            url = url,
            width = width,
            height = height,
            mimeType = mime,
            headers = stream.headers,
            heights = (stream.availableVideoHeights.orEmpty() + height)
                .filter { it > 0 }
                .distinct()
                .sortedDescending(),
            profileId = stream.profileId,
            audioUrl = runCatching { stream.audioUrl }.getOrNull()?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * A picture's URL was refused mid-playback: the same signal [onRefused]
     * acts on for audio, minus the exclusion — the picture keeps its own, so a
     * video-only refusal doesn't bench a client the audio is fine on.
     */
    /** The client the last picture came through. */
    @Volatile private var lastVideoProfile: String? = null

    /** The embedded web player's profiles, as InnerTubeX names its profiles (CLIENT[_n_n]__po|nopo). */
    private val SLOW_VIDEO_CLIENTS = setOf(
        "WEB_EMBEDDED_PLAYER__po", "WEB_EMBEDDED_PLAYER__nopo",
        "WEB_EMBEDDED_PLAYER_0_1__po", "WEB_EMBEDDED_PLAYER_0_1__nopo",
        "WEB_EMBEDDED_PLAYER_SABR__po", "WEB_EMBEDDED_PLAYER_SABR__nopo",
    )

    fun onVideoRefused() {
        scope.launch { runCatching { cipherService.refreshAfterStreamRejection() } }
    }

    private val _sessionGeneration = MutableStateFlow(0)

    /**
     * Bumped on every sign-in and sign-out, so what's remembered against the
     * old session elsewhere (the picture's "no video here" verdicts) can tell
     * it is stale.
     */
    val sessionGeneration: StateFlow<Int> = _sessionGeneration.asStateFlow()

    /** Headers the media fetch for [url] must carry, when InnerTubeX minted it. */
    fun headersFor(url: String): Map<String, String>? = minted[url]?.headers

    /**
     * Records that googlevideo refused [url] mid-playback.
     *
     * @return the videoId it was minted for, or null when InnerTubeX did not mint it.
     */
    fun onRefused(url: String): String? {
        val refused = minted.remove(url) ?: return null
        exclude(refused.videoId, refused.profileId)
        // A refused ciphered URL is the signal the remote cipher config may be stale; it has its own cooldown.
        scope.launch { runCatching { cipherService.refreshAfterStreamRejection() } }
        return refused.videoId
    }

    fun exclude(videoId: String, profileId: String) {
        TrackLog.w(TAG, "InnerTubeX: $profileId refused $videoId; skipping it for this track", about = videoId)
        excluded.getOrPut(videoId) { ConcurrentHashMap() }[profileId] = MonotonicClock.nowMs() + EXCLUDE_MS
    }

    fun onSessionChanged() {
        excluded.clear()
        minted.clear()
        // A new cookie or visitor means a new player config and PoToken binding.
        if (prefs != null) warm()
        _sessionGeneration.update { it + 1 }
    }

    private fun excludedFor(videoId: String): Set<String> {
        val entries = excluded[videoId] ?: return emptySet()
        val now = MonotonicClock.nowMs()
        entries.entries.removeAll { it.value <= now }
        return entries.keys.toSet()
    }

    private const val PLAYER_CONFIG_URL =
        "https://raw.githubusercontent.com/ZemerTeam/zemer-cipher/master/library/src/main/assets/player_configs.json"
    private const val LOW_KBPS = 64
    /** Itag 774, Premium's Opus rung. */
    private const val PREMIUM_OPUS_KBPS = 256
    private const val EXCLUDE_MS = 10 * 60 * 1000L
    private const val MAX_REMEMBERED = 64
    /** Off the cold-start path; the first tap on a track is rarely sooner. */
    private const val WARM_DELAY_MS = 2_000L
    private const val KEPT_PLAYERS = 3
}
