package com.music.bitchord.data.video

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import com.music.bitchord.R
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.byline
import com.music.bitchord.data.model.VersionTimeMap
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.sources.SongOrigins
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.text.NameText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** A video to show for a song: on YouTube, or on bilibili. */
data class VideoRef(val site: Site, val id: String) {
    enum class Site { YOUTUBE, BILIBILI, PCLOUD, ANIMETHEMES, VK }

    /** What the video engine files it under: a YouTube id as itself, so its caches carry over. */
    val key: String get() = when (site) {
        Site.YOUTUBE -> id
        Site.BILIBILI -> "bili:$id"
        // BitChord Audio: VK Video, by owner_video.
        Site.VK -> "vk:$id"
        // BitChord Audio: a video file of yours in pCloud, by its address.
        Site.PCLOUD -> "pcloud:${id.hashCode().toUInt()}:${PcloudVideos.nameOf(id).take(40)}"
        // BitChord Audio: an anime's opening or ending on AnimeThemes, by its file's name.
        Site.ANIMETHEMES -> "at:" + AnimeThemes.videoOf(id).substringAfterLast('/')
    }

    fun encode(): String = "${site.name}:$id"

    companion object {
        fun decode(s: String): VideoRef? {
            val site = runCatching { Site.valueOf(s.substringBefore(':')) }.getOrNull() ?: return null
            val id = s.substringAfter(':', "").ifBlank { return null }
            return VideoRef(site, id)
        }
    }
}

/**
 * BitChord Audio: video mode — the player's video button.
 *
 * While on, whatever plays shows a music video in place of its cover: the
 * one you linked to the song (long press on the button), else the video
 * YouTube Music pairs with the song, else the best match on YouTube. The
 * audio stays what it was — your file, its quality, the queue, crossfade —
 * and the picture follows its clock (through YouTube's own time map between
 * song and video, when it has one), so the lyrics stay in time underneath.
 */
object VideoMode {
    private const val TAG = "VideoMode"
    private const val KEY_ON = "on"
    private const val LINK = "link:"
    private const val WRONG = "wrong:"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("VideoMode"))
    private var prefs: SharedPreferences? = null
    private var app: Context? = null
    /** The videos found by themselves, for good — see [remember]. */
    private var foundPrefs: SharedPreferences? = null

    private val _on = MutableStateFlow(false)
    val on: StateFlow<Boolean> = _on.asStateFlow()

    /** Media ids with a video ready to show, and the video. */
    private val _ready = MutableStateFlow<Map<String, VideoRef>>(emptyMap())
    val ready: StateFlow<Map<String, VideoRef>> = _ready.asStateFlow()

    /** The media id being looked up now, for the button's spinner. */
    private val _looking = MutableStateFlow<String?>(null)
    val looking: StateFlow<String?> = _looking.asStateFlow()

    /** The song whose video search is open (long press). */
    private val _searchFor = MutableStateFlow<Song?>(null)
    val searchFor: StateFlow<Song?> = _searchFor.asStateFlow()

    /** The YouTube song each media id's video was paired against, for its time map. */
    private val pairedFrom = ConcurrentHashMap<String, String>()
    /** The official video the song links bring for a media id, with how the two line up. */
    private val linkedMaps = ConcurrentHashMap<String, Pair<String, VersionTimeMap>>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    /** Lookups YouTube refused, per song, to be asked again a few times. */
    private val lookupTries = ConcurrentHashMap<String, Int>()
    private const val RETRY_MS = 20_000L
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    fun init(context: Context) {
        val p = context.getSharedPreferences("bitchord_video_mode", Context.MODE_PRIVATE)
        prefs = p
        app = context.applicationContext
        foundPrefs = context.getSharedPreferences("bitchord_videos_found", Context.MODE_PRIVATE)
        _on.value = p.getBoolean(KEY_ON, false)
        _lyrics.value = p.getBoolean("lyrics", true)
        _frame.value = if (p.contains("frame")) p.getInt("frame", 2) else if (p.getBoolean("square", false)) 0 else 2
        _lyricsScale.value = p.getFloat("lyrics_scale", 1f)
        _songLyricsScale.value = p.getFloat("song_lyrics_scale", 1.35f)
        _songTranslation.value = p.getBoolean("song_translation", true)
        _translation.value = p.getBoolean("translation", false)
    }

    fun setOn(value: Boolean) {
        _on.value = value
        if (!value) _originalAudio.value = false
        prefs?.edit()?.putBoolean(KEY_ON, value)?.apply()
    }

    // ── What the video screen shows ───────────────────────────────────────

    private val _lyrics = MutableStateFlow(true)
    /** Lyrics over the video (the fullscreen and player buttons). */
    val lyrics: StateFlow<Boolean> = _lyrics.asStateFlow()
    fun setLyrics(on: Boolean) { _lyrics.value = on; prefs?.edit()?.putBoolean("lyrics", on)?.apply() }

    private val _translation = MutableStateFlow(false)
    /** Fullscreen: the sung line with its translation, rather than two lines. */
    val translation: StateFlow<Boolean> = _translation.asStateFlow()
    fun setTranslation(on: Boolean) { _translation.value = on; prefs?.edit()?.putBoolean("translation", on)?.apply() }

    /** How the player frames the video: 0 in the album square, 1 to the screen's edges, 2 at its own shape. */
    private val _frame = MutableStateFlow(2)
    val frame: StateFlow<Int> = _frame.asStateFlow()
    fun setFrame(value: Int) { _frame.value = value.mod(3); prefs?.edit()?.putInt("frame", _frame.value)?.apply() }

    /** The size of video mode's lyrics, as a scale of the default. */
    val LYRICS_SCALES = listOf(0.85f, 1f, 1.2f, 1.4f)
    private val _lyricsScale = MutableStateFlow(1f)
    val lyricsScale: StateFlow<Float> = _lyricsScale.asStateFlow()
    fun setLyricsScale(value: Float) { _lyricsScale.value = value; prefs?.edit()?.putFloat("lyrics_scale", value)?.apply() }

    /** BitChord Audio: the size of the sung line over the cover (pinch, or A−/A+), as a scale. */
    private val _songLyricsScale = MutableStateFlow(1.35f)
    val songLyricsScale: StateFlow<Float> = _songLyricsScale.asStateFlow()
    fun setSongLyricsScale(value: Float) {
        val v = value.coerceIn(0.7f, 2.6f)
        _songLyricsScale.value = v
        prefs?.edit()?.putFloat("song_lyrics_scale", v)?.apply()
    }

    /** BitChord Audio: the translation over the sung line on the cover — on unless turned off. */
    private val _songTranslation = MutableStateFlow(true)
    val songTranslation: StateFlow<Boolean> = _songTranslation.asStateFlow()
    fun setSongTranslation(on: Boolean) { _songTranslation.value = on; prefs?.edit()?.putBoolean("song_translation", on)?.apply() }

    private val _originalAudio = MutableStateFlow(false)
    /** The music video's own sound, in place of the song's (not remembered). */
    val originalAudio: StateFlow<Boolean> = _originalAudio.asStateFlow()
    fun setOriginalAudio(on: Boolean) { _originalAudio.value = on }

    // ── How a video looks: letterbox bars, text burnt into its bottom ─────

    /** Fractions of the picture's height that are black bars, and whether its bottom carries text. */
    /** [textLevel]: how much text the picture's lower part carries, 0 (none) to 1 (a lot). */
    data class Looks(val barTop: Float, val barBottom: Float, val busyBottom: Boolean, val textLevel: Float = 0f)

    private val _currentLooks = MutableStateFlow<Looks?>(null)
    /** The looks of the video on screen now, once known. */
    val currentLooks: StateFlow<Looks?> = _currentLooks.asStateFlow()

    /** Measured once per video, kept (and backed up with the rest of video mode). */
    // Kept with four fields; an older three-field reading is measured again (it has no text level).
    fun looksOf(key: String): Looks? = prefs?.getString("looks2:$key", null)?.split(',')?.takeIf { it.size == 4 }?.let {
        Looks(it[0].toFloatOrNull() ?: 0f, it[1].toFloatOrNull() ?: 0f, it[2] == "1", it[3].toFloatOrNull() ?: 0f)
    }

    fun saveLooks(key: String, looks: Looks) {
        prefs?.edit()?.putString("looks2:$key", "${looks.barTop},${looks.barBottom},${if (looks.busyBottom) 1 else 0},${looks.textLevel}")?.apply()
        // BitChord Audio: to pCloud within seconds, so a reinstall finds it (see CloudBackup).
        com.music.bitchord.data.CloudBackup.soon("bitchord_video_mode")
        TrackLog.d(TAG, "video $key looks: bars ${"%.2f".format(looks.barTop)}/${"%.2f".format(looks.barBottom)}, text at the bottom: ${looks.busyBottom} (level ${"%.2f".format(looks.textLevel)})")
    }

    fun showLooks(looks: Looks?) { _currentLooks.value = looks }

    // BitChord Audio: the lyrics' shade over a video set by hand — 0 automatic (by the text
    // found on screen), 1–5 from light to dark — kept per video.
    private val _shadeLevel = MutableStateFlow(0)
    val shadeLevel: StateFlow<Int> = _shadeLevel.asStateFlow()
    @Volatile private var shadeKey: String? = null

    /** The video now on screen, so its own shade is the one shown and set. */
    fun showingVideo(key: String) {
        shadeKey = key
        _shadeLevel.value = prefs?.getInt("shade:$key", 0) ?: 0
    }

    /** 0 automatic, 1–5 light to dark, −1 off (no shade, none worked out either). Quietly: the button shows it. */
    fun setShadeLevel(level: Int) {
        val v = level.coerceIn(-1, 5)
        _shadeLevel.value = v
        shadeKey?.let { k -> prefs?.edit()?.putInt("shade:$k", v)?.apply() }
    }

    /** One step darker; after the fifth, off; then the lightest again. */
    fun cycleShade() = setShadeLevel(
        when (val l = _shadeLevel.value) {
            in 0..4 -> l + 1
            5 -> -1
            else -> 1
        },
    )

    // ── The search, remembered ────────────────────────────────────────────

    /** What was last searched for [song]'s video, else for any. */
    fun lastQuery(song: Song): String? =
        prefs?.getString("q:id:" + song.videoId, null)

    fun rememberQuery(song: Song, query: String) {
        prefs?.edit()?.putString("q:id:" + song.videoId, query)?.apply()
    }

    // ── SponsorBlock: the parts of a music video that aren't the song ─────

    private val offTopic = ConcurrentHashMap<String, List<LongRange>>()

    /** The non-music stretches of YouTube video [id] (SponsorBlock), ms, in order; empty if none known. */
    fun nonMusic(id: String): List<LongRange> = offTopic[id].orEmpty()

    /** Asks SponsorBlock once per video. */
    fun fetchNonMusic(id: String) {
        if (offTopic.containsKey(id)) return
        offTopic[id] = emptyList()
        scope.launch {
            val url = "https://sponsor.ajay.app/api/skipSegments?videoID=" + id +
                "&categories=" + java.net.URLEncoder.encode("[\"music_offtopic\"]", "UTF-8")
            val body = runCatching {
                com.music.bitchord.data.Http.client.newCall(okhttp3.Request.Builder().url(url).build()).execute().use {
                    if (it.isSuccessful) it.body?.string() else null
                }
            }.getOrNull() ?: return@launch
            val ranges = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(body).let { it as kotlinx.serialization.json.JsonArray }
                    .mapNotNull { e ->
                        val seg = ((e as? kotlinx.serialization.json.JsonObject)?.get("segment") as? kotlinx.serialization.json.JsonArray)
                            ?: return@mapNotNull null
                        val a = seg.getOrNull(0)?.toString()?.toDoubleOrNull() ?: return@mapNotNull null
                        val b = seg.getOrNull(1)?.toString()?.toDoubleOrNull() ?: return@mapNotNull null
                        (a * 1000).toLong()..(b * 1000).toLong()
                    }
                    .filter { it.last > it.first }
                    .sortedBy { it.first }
            }.getOrDefault(emptyList())
            offTopic[id] = ranges
            if (ranges.isNotEmpty()) TrackLog.d(TAG, "SponsorBlock: ${ranges.size} non-music parts in $id")
        }
    }

    /**
     * Where in the video the song is at [audioMs]: past every non-music
     * stretch that comes before it (an intro skit, a dialogue in the middle).
     */
    fun skipNonMusic(id: String, audioMs: Long): Long {
        var v = audioMs
        for (r in nonMusic(id)) {
            if (r.first <= v) v += r.last - r.first else break
        }
        return v
    }

    /** BitChord Audio: told when the next song's video is known, to have its stream ready. */
    @Volatile var onAheadReady: ((VideoRef) -> Unit)? = null

    fun openSearch(song: Song) { _searchFor.value = song }
    fun closeSearch() { _searchFor.value = null }

    private fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    /** Every name a song goes by here: its id, its original's, and its title with its first artist. */
    private fun keysOf(song: Song): List<String> = buildList {
        add("id:" + song.videoId)
        SongOrigins.originOf(song.videoId)?.let { add("id:" + it.videoId) }
        val artist = song.artist.split(',', '&').firstOrNull().orEmpty()
        val t = norm(song.title)
        if (t.isNotEmpty()) add("n:$t|${norm(artist)}")
    }.distinct()

    /** The video you linked to [song], if any. */
    fun linked(song: Song): VideoRef? {
        val p = prefs ?: return null
        return keysOf(song).firstNotNullOfOrNull { k -> p.getString(LINK + k, null)?.let(VideoRef::decode) }
    }

    /** The one name a video found by itself is kept under: the song's title and artist, whatever copy plays. */
    private fun foundKey(song: Song): String = keysOf(song).last()

    /** The video found for [song] another time (not one you chose: that is [linked]). */
    private fun found(song: Song): VideoRef? =
        foundPrefs?.getString(foundKey(song), null)?.let(VideoRef::decode)?.takeUnless { isWrong(song, it) }

    /**
     * BitChord Audio: a video found by itself is kept for good, so the song has it at once the
     * next time and nothing is searched again. The one you choose by hand goes over it.
     */
    private fun remember(song: Song, ref: VideoRef) {
        if (foundPrefs?.getString(foundKey(song), null) == ref.encode()) return
        foundPrefs?.edit()?.putString(foundKey(song), ref.encode())?.apply()
    }

    private fun forgetFound(song: Song, ref: VideoRef) {
        val k = foundKey(song)
        if (foundPrefs?.getString(k, null)?.let(VideoRef::decode)?.key == ref.key) foundPrefs?.edit()?.remove(k)?.apply()
    }

    /** The songs asked for lately, by id: a video that won't play is replaced knowing its song. */
    private val asked = object : LinkedHashMap<String, Song>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Song>?) = size > 64
    }
    private fun songOf(mediaId: String): Song? = synchronized(asked) { asked[mediaId] }

    /** [ref] is [song]'s video from now on, wherever it plays from; video mode turns on. */
    fun link(song: Song, ref: VideoRef) {
        val e = prefs?.edit() ?: return
        keysOf(song).forEach { e.putString(LINK + it, ref.encode()) }
        e.apply()
        foundPrefs?.edit()?.remove(foundKey(song))?.apply()
        missing.remove(song.videoId)
        pairedFrom.remove(song.videoId)
        idsOf(song).forEach { waitingFor.remove(it) }
        // The one shown until now, for while the new one is on its way (see [meanwhile]).
        cached(song.videoId)?.takeIf { it.key != ref.key && !isWrong(song, it) }?.let { before ->
            alternatives[song.videoId] = (listOf(before) + alternatives[song.videoId].orEmpty().filter { it.key != before.key && it.key != ref.key }).toMutableList()
        }
        _ready.update { it + idsOf(song).associateWith { ref } }
        if (ref.site == VideoRef.Site.YOUTUBE) fetchNonMusic(ref.id)
        TrackLog.d(TAG, "video for '${song.title}' linked: ${ref.encode()}")
        setOn(true)
    }

    fun cached(mediaId: String): VideoRef? = _ready.value[mediaId]
        ?: SongOrigins.originOf(mediaId)?.let { _ready.value[it.videoId] }

    /** The ids a song's video is filed under: its own, and the one it stands in for. */
    private fun idsOf(song: Song): List<String> =
        listOfNotNull(song.videoId, SongOrigins.originOf(song.videoId)?.videoId).distinct()

    /** YouTube's song→video time map for what [mediaId] shows, when it paired them. */
    fun timeMap(mediaId: String, ref: VideoRef): VersionTimeMap? {
        if (ref.site != VideoRef.Site.YOUTUBE) return null
        if (mediaId == ref.id) return null
        linkedMaps[mediaId]?.takeIf { it.first == ref.id }?.let { return it.second }
        val from = pairedFrom[mediaId] ?: return null
        return YtMusicRepository.versionTimeMap(from, ref.id)
    }

    /** Looks [song]'s video up, unless known, missing, or already being looked up. */
    fun request(song: Song, sayIfMissing: Boolean = false, ahead: Boolean = false) {
        synchronized(asked) { asked[song.videoId] = song }
        cached(song.videoId)?.let { ref ->
            // Known from another time: its file is still to be fetched before its turn.
            if (ahead) runCatching { onAheadReady?.invoke(ref) }
            return
        }
        if (song.videoId in missing) {
            if (sayIfMissing) say(R.string.video_mode_none)
            return
        }
        if (!inFlight.add(song.videoId)) {
            // Being looked up ahead already: now it's the playing one.
            if (!ahead) _looking.value = song.videoId
            return
        }
        // BitChord Audio: the next song's video is looked up while this one
        // plays, so the player stays a video player across the change.
        if (!ahead) _looking.value = song.videoId
        scope.launch {
            try {
                val attempt = runCatching { resolve(song) }
                val ref = attempt.getOrNull()
                if (attempt.exceptionOrNull() is LookupFailed) {
                    // BitChord Audio: YouTube refused (busy, 403): not "no video". Asked again
                    // in a while instead of saying there is none for the rest of the session.
                    TrackLog.w(TAG, "video lookup for '${song.title}' failed (YouTube refused); trying again in ${RETRY_MS / 1000}s")
                    val tries = (lookupTries[song.videoId] ?: 0) + 1
                    lookupTries[song.videoId] = tries
                    if (tries <= 3) scope.launch {
                        kotlinx.coroutines.delay(RETRY_MS * tries)
                        if (!ahead || cached(song.videoId) == null) request(song, sayIfMissing = false, ahead = ahead)
                    }
                } else if (ref == null) {
                    missing += song.videoId
                    TrackLog.d(TAG, "no video for '${song.title}'")
                    if (sayIfMissing) say(R.string.video_mode_none)
                } else {
                    TrackLog.d(TAG, "video for '${song.title}': ${ref.encode()}")
                    // BitChord Audio: the next song's picture readied too, so it starts at once.
                    if (ahead) runCatching { onAheadReady?.invoke(ref) }
                    if (ref.site == VideoRef.Site.YOUTUBE) fetchNonMusic(ref.id)
                    _ready.update { (it + idsOf(song).associateWith { ref }).entries.toList().takeLast(64).associate { e -> e.key to e.value } }
                }
            } finally {
                inFlight.remove(song.videoId)
                if (_looking.value == song.videoId) _looking.value = null
            }
        }
    }

    /** Other videos for a song, best first, for when the one chosen can't be played. */
    private val alternatives = ConcurrentHashMap<String, MutableList<VideoRef>>()

    /** Videos YouTube wouldn't play here; never offered again this session. */
    private val unplayable = ConcurrentHashMap.newKeySet<String>()

    /** YouTube couldn't be asked (an error, not "no such video"): the song is looked up again later. */
    private class LookupFailed : Exception()

    /** [song]'s video. With [besides], one from elsewhere to show while that one downloads: nothing is kept for good. */
    private suspend fun resolve(song: Song, besides: VideoRef? = null): VideoRef? {
        fun struck(ref: VideoRef) = ref.key in unplayable || isWrong(song, ref) ||
            (besides != null && ref.site == besides.site)
        fun remember(ref: VideoRef) { if (besides == null) remember(song, ref) }
        fun others(list: List<VideoRef>) { if (besides == null) alternatives[song.videoId] = list.toMutableList() }
        var searchFailed = false
        // AnimeThemes couldn't be asked: what is found instead isn't kept for good.
        var themeUnasked = false
        fun usable(ref: VideoRef) = !struck(ref)
        // Asked once: an answer that changes halfway through a sort breaks the sort.
        val animeThemesResting = AnimeThemes.resting()
        fun restingNow(ref: VideoRef) = ref.site == VideoRef.Site.ANIMETHEMES && AnimeThemes.resting()
        val linked = linked(song)?.takeUnless(::struck)
        // BitChord Audio: a song of a series page brings its own videos (SERIES_PAGES_SPEC §5): yours in
        // pCloud, then AnimeThemes' creditless, then TV — used as they are, in that order, nothing
        // searched. One that won't play gives way to the next ([failed]); AnimeThemes goes last
        // while it is resting after a "busy" answer.
        if (linked == null) {
            val catalog = com.music.bitchord.data.catalog.CatalogSongs.videosFor(song.videoId)
                .filterNot(::struck)
                .sortedBy { if (it.site == VideoRef.Site.ANIMETHEMES && animeThemesResting) 1 else 0 }
            if (catalog.isNotEmpty()) {
                others(catalog.drop(1))
                TrackLog.d(TAG, "videos for '${song.title}' from its series page: ${catalog.joinToString { it.site.name.lowercase() }}")
                return catalog.first()
            }
        }
        // BitChord Audio: the one found another time; then, for an anime's opening or ending of
        // your library, its AnimeThemes video as the catalog links it. Nothing is searched.
        var known: VideoRef? = null
        var ofAnime = false
        // BitChord Audio: the music video YouTube Music pairs with the song: already in the song
        // links, or in what this phone was told. It goes over one a search found before, not
        // over an AnimeThemes one.
        val rec = if (linked == null) runCatching {
            com.music.bitchord.data.library.LibraryLinks.videoRecOf(song, SongOrigins.originOf(song.videoId)?.videoId)
        }.getOrNull() else null
        if (linked == null) {
            known = found(song)?.takeIf(::usable)
            if (known?.site == VideoRef.Site.ANIMETHEMES && !restingNow(known)) return known
            val tag = runCatching { com.music.bitchord.data.catalog.SongSeries.of(song) }.getOrNull()
            ofAnime = tag?.page?.startsWith(com.music.bitchord.data.catalog.SeriesCatalog.PREFIX + "anime/") == true
            if (known == null && ofAnime) {
                known = tag?.rec?.let { runCatching { com.music.bitchord.data.catalog.ThemeVideos.of(it) }.getOrNull() }?.takeIf(::usable)
                if (known != null) {
                    remember(known)
                    if (!restingNow(known)) return known
                }
            }
        }
        // BitChord Audio: your pCloud videos and bilibili are for choosing by hand (the
        // video picker); found by themselves they took over from YouTube's own video.
        if (song.isVideo && LocalLikes.isYouTubeId(song.videoId) && song.videoId !in unplayable) {
            return VideoRef(VideoRef.Site.YOUTUBE, song.videoId)
        }
        // The YouTube song this plays in place of, when it does: YouTube Music
        // pairs videos with its own songs (with a time map), not with files.
        val base = SongOrigins.originOf(song.videoId)?.takeIf { LocalLikes.isYouTubeId(it.videoId) }
            ?: song.takeIf { LocalLikes.isYouTubeId(it.videoId) }
        val search = base ?: song
        // BitChord Audio: the official pair, asked of YouTube Music once in the song's life (a file
        // of yours by the YouTube song the links tie to it). With it nothing is searched.
        var pair: SongVideos.Pair? = null
        if (linked == null) {
            val ids = runCatching { com.music.bitchord.data.library.LibraryLinks.youTubeIdsOf(song.videoId) }.getOrDefault(emptyList())
            // The song's own id; for a file, the one the times are of, or a song's before the video's.
            val asId = base?.videoId ?: rec?.videoMapOf ?: ids.firstOrNull { it != rec?.video } ?: ids.firstOrNull()
            pair = rec?.takeIf { it.videoAsked }?.let { r ->
                // Times of another release of it are kept only for want of its own.
                SongVideos.Pair(r.video, r.videoMap.takeIf { base == null || r.videoMapOf == null || r.videoMapOf == asId })
            }
            when {
                asId == null -> Unit
                // What plays is the video itself: there is nothing to pair or to line up.
                base != null && (pair?.video == asId || pair == null && SongVideos.of(asId) == null && SongVideos.ofVideo(asId) != null) ->
                    pair = SongVideos.Pair(asId, null)
                // The Mac's may have no time map: YouTube Music's own answer brings it, instead of measuring the sync.
                pair == null || pair.video != null && pair.map == null -> {
                    suspend fun known() = SongVideos.of(asId) ?: SongVideos.ofVideo(asId)
                    val told = known() ?: run {
                        val asked = runCatching { YtMusicRepository.askSongVideo(asId) }.getOrDefault(false)
                        known() ?: run {
                            // Nothing said of it: no song, so a video on its own.
                            if (asked && pair?.video == asId) SongVideos.noteAlone(asId)
                            null
                        }
                    }
                    if (pair == null) pair = told
                    else if (told != null && told.video == pair.video && told.map != null) pair = told
                    else if (rec?.videoMap != null) pair = SongVideos.Pair(pair.video, rec.videoMap)
                }
            }
            val official = pair?.video?.let { VideoRef(VideoRef.Site.YOUTUBE, it) }?.takeIf(::usable)
            if (official != null) {
                pair.map?.let { map -> idsOf(song).filter { it != official.id }.forEach { linkedMaps[it] = official.id to map } }
                // A TV-size opening or ending: AnimeThemes' video of it still goes first.
                val cut = if (known?.site != VideoRef.Site.ANIMETHEMES && (ofAnime || saysTheme(song)) && isThemeCut(song) && !AnimeThemes.resting()) {
                    runCatching { AnimeThemes.bestFor(song) }.getOrNull()
                        ?.let { VideoRef(VideoRef.Site.ANIMETHEMES, AnimeThemes.encode(it)) }?.takeIf(::usable)
                } else null
                others(listOfNotNull(official.takeIf { cut != null }, known?.takeIf { it.key != official.key }))
                TrackLog.d(TAG, "video for '${song.title}': YouTube Music's own, ${official.id}" + (if (pair.map != null) " with its time map" else "") + (if (cut != null) ", behind AnimeThemes'" else ""))
                if (cut != null) remember(cut)
                return cut ?: official
            }
            if (known != null && !restingNow(known)) return known
        }
        // BitChord Audio: YouTube Music's pairing and the searches asked at once, not one
        // after another — the first video of a song used to wait for four answers in a row.
        // BitChord Audio: an anime opening or ending, from AnimeThemes (a clean encode, usually
        // better than YouTube's uploads) — asked alongside, preferred when it is the song.
        // Only for a song of an anime: one of a series page, or named an opening or ending.
        val themeAsk = scope.async(Dispatchers.IO) {
            if (linked == null && known == null && (ofAnime || saysTheme(song))) runCatching { AnimeThemes.bestFor(song) }.onFailure { themeUnasked = true }.getOrNull() else null
        }
        val pairedAsk = scope.async(Dispatchers.IO) {
            // Not asked again when it is known to pair none.
            if (linked == null && pair == null) {
                runCatching { YtMusicRepository.resolveVideo(search) }.getOrNull()
                    ?.takeUnless { TrackMatcher.isKaraokeLike(it.title, it.albumName) }
            } else null
        }
        // Every likely video, best first: the one you linked or YouTube pairs,
        // then the search's matches — so a video YouTube won't play here
        // gives way to the next rather than to nothing.
        val searched = runCatching {
            // BitChord Audio: asked under each name the song goes by ("扉の向こうへ",
            // "Tobira no Mukou e"), and kept when its title carries the song's name
            // even where the strict matcher says no — a fan's upload of the real
            // video titled "Artist Title" was being left out for a cover that matched.
            val artistName = song.artist.split(',').first().trim()
            // BitChord Audio: and under its official Latin names, from the names database.
            val (latinTitle, latinArtist) = com.music.bitchord.data.names.OfficialNames.searchNames(song.title, song.artist)
            val names = (listOf(song.title) + com.music.bitchord.data.lyrics.LyricNames.cleanTitles(song.title) + listOfNotNull(latinTitle)).distinct()
            val queries = (
                listOf("${song.title} $artistName") +
                    names.drop(1).take(2).map { "$it $artistName" } +
                    listOfNotNull(latinTitle?.let { "$it ${latinArtist ?: artistName}" })
                ).distinct()
            // BitChord Audio: the song's own name first; the other names only when that
            // finds nothing that is the song. Four searches for every song (and the next
            // one's, ahead) had YouTube answering "Sorry…" (403) to all of them for a while.
            var failures = 0
            suspend fun ask(q: String): List<Song> =
                YtMusicRepository.search(q, SearchFilter.VIDEOS).fold(
                    onSuccess = { youTubeResults(q, it) },
                    onFailure = { failures++; emptyList() },
                )
            val firstResults = ask(queries.first())
            val firstGood = TrackMatcher.ranked(firstResults, TrackMatcher.targetOf(song)).isNotEmpty()
            val more = if (firstGood || failures > 0 || queries.size == 1) emptyList() else kotlinx.coroutines.coroutineScope {
                queries.drop(1).map { q -> async { runCatching { ask(q) }.getOrDefault(emptyList()) } }.awaitAll()
            }.flatten()
            val results = (firstResults + more).distinctBy { it.videoId }
            searchFailed = failures > 0 && results.isEmpty()
            val ranked = TrackMatcher.ranked(results, TrackMatcher.targetOf(song))
            // A short title ("OK!") must be a word of the video's title, not a piece of one
            // ("pOKémon"); a longer one may sit anywhere in it.
            val cores = names.map(::norm).filter { it.length >= 2 }
            fun words(x: String) = Normalizer.normalize(x, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
                .split(NameText.NOT_WORD).filter { it.isNotEmpty() }.toSet()
            val carried = results.filter { r ->
                val t = norm(r.title)
                val w = words(r.title)
                cores.any { c -> if (c.length >= 4) c in t else c in w }
            }
            (ranked + carried).distinctBy { it.videoId }
        }.getOrDefault(emptyList())
        val theme = themeAsk.await()
            ?.let { VideoRef(VideoRef.Site.ANIMETHEMES, AnimeThemes.encode(it)) }
            ?.takeUnless(::struck)
        val paired = pairedAsk.await()
        // BitChord Audio: the official video first — "(Official Video)", a
        // VEVO or the artist's own channel — over a lyric video, a visualizer
        // or an upload that only happens to run the song's exact length.
        val candidates = (listOfNotNull(paired) + searched).distinctBy { it.videoId }
        val ordered = candidates.withIndex()
            .sortedWith(compareByDescending<IndexedValue<Song>> { (i, v) ->
                officialScore(v, song) + if (v.videoId == paired?.videoId) 10 else 0
            }.thenBy { it.index })
            .map { it.value }
        if (ordered.isNotEmpty()) TrackLog.d(TAG, "videos for '${song.title}', best first: " +
            ordered.take(4).joinToString { "'${it.title}' · ${it.artist} (${officialScore(it, song)})" })
        // BitChord Audio: YouTube first. An AnimeThemes video (the TV-size opening or
        // ending, credits and all) leads only when the song is that — a TV-size cut or a
        // song named an opening/ending, or as short as one; for the full song it stays a
        // fallback behind YouTube's videos.
        // BitChord Audio: while AnimeThemes is resting after a "busy" answer, its video goes last.
        val themeLeads = theme != null && isThemeCut(song) && !AnimeThemes.resting()
        val youTubeRefs = ordered.map { VideoRef(VideoRef.Site.YOUTUBE, it.videoId) }
        // BitChord Audio: VK Video (your sign-in) when YouTube has nothing for the song.
        val vk = if (linked == null && youTubeRefs.isEmpty() && VkVideo.signedIn()) vkFor(song) else emptyList()
        val all = (listOfNotNull(linked) + (if (themeLeads) listOfNotNull(theme) + youTubeRefs else youTubeRefs + listOfNotNull(theme)) + vk + listOfNotNull(known))
            .distinctBy { it.key }
            .filterNot(::struck)
        val first = all.firstOrNull() ?: if (searchFailed) throw LookupFailed() else return null
        others(all.drop(1).take(5))
        if (base != null && paired != null && first.id == paired.videoId) pairedFrom[song.videoId] = base.videoId
        // Kept for good, unless something wasn't asked (AnimeThemes resting, YouTube refusing):
        // then it is only what there was for now.
        if (linked == null && known == null && !searchFailed && !themeUnasked && !AnimeThemes.resting()) remember(first)
        return first
    }

    /** VK's videos that are [song]: its name in the title, about its length. */
    private suspend fun vkFor(song: Song): List<VideoRef> {
        val artist = song.artist.split(',').first().trim()
        // BitChord Audio: under each name the song goes by, as YouTube's search is: the whole
        // title ("ことのほかやわらかい - KOTONOHOKA YAWARAKAI (con KAORI, …)") is in no video's
        // title, so all 19 VK found were left out while YouTube was refusing.
        val (latinTitle, _) = com.music.bitchord.data.names.OfficialNames.searchNames(song.title, song.artist)
        val names = (listOf(song.title) + com.music.bitchord.data.lyrics.LyricNames.cleanTitles(song.title) + listOfNotNull(latinTitle)).distinct()
        val hits = runCatching { VkVideo.search("${names.getOrElse(1) { song.title }} $artist") }.getOrDefault(emptyList())
            .ifEmpty { if (names.size > 1) runCatching { VkVideo.search("${song.title} $artist") }.getOrDefault(emptyList()) else emptyList() }
        // And each side of a "日本語 - Romaji" title: a video carries one of them, rarely both.
        val sides = names.flatMap { n -> n.split(Regex("\\s+[-–—/]\\s+")).takeIf { it.size > 1 }.orEmpty() }
        val artistKey = norm(artist)
        val cores = (names + sides).map(::norm).filter { it.length >= 2 && it != artistKey }.distinct()
        fun words(x: String) = Normalizer.normalize(x, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .split(NameText.NOT_WORD).filter { it.isNotEmpty() }.toSet()
        val length = song.durationMillis() / 1000
        return hits.filter { h ->
            val t = norm(h.title)
            val w = words(h.title)
            cores.any { c -> if (c.length >= 4) c in t else c in w } &&
                (length <= 0 || h.durationSec <= 0 || kotlin.math.abs(h.durationSec - length) <= 40)
        }.take(3).map { VideoRef(VideoRef.Site.VK, it.id) }
            .also { if (it.isNotEmpty()) TrackLog.d(TAG, "video for '${song.title}': VK has ${it.size}") }
    }

    private val THEME_CUT = Regex(
        "(?i)tv\\s*-?\\s*(size|ver|version|edit|mix)|\\b(op|ed)\\s*\\d*\\b|opening|ending|オープニング|エンディング|テレビサイズ|tvサイズ",
    )

    private fun saysTheme(song: Song): Boolean =
        THEME_CUT.containsMatchIn(song.title) || THEME_CUT.containsMatchIn(song.albumName.orEmpty())

    /** A TV-size opening or ending: so named, or no longer than one (about 1:30). */
    private fun isThemeCut(song: Song): Boolean {
        if (saysTheme(song)) return true
        val ms = song.durationMillis()
        return ms in 60_000L..115_000L
    }

    /**
     * BitChord Audio: the video shown for [song] is the wrong one — unlinked,
     * never offered for this song again, and the next likely video takes
     * its place.
     */
    fun markWrong(song: Song) {
        val ref = _ready.value[song.videoId] ?: linked(song) ?: return
        val e = prefs?.edit() ?: return
        keysOf(song).forEach { k ->
            if (prefs?.getString(LINK + k, null)?.let(VideoRef::decode) == ref) e.remove(LINK + k)
            val wrong = prefs?.getStringSet(WRONG + k, emptySet()).orEmpty() + ref.key
            e.putStringSet(WRONG + k, wrong)
        }
        e.apply()
        forgetFound(song, ref)
        TrackLog.d(TAG, "video ${ref.encode()} marked wrong for '${song.title}'")
        // Still downloading behind another one: it isn't to come back when it is here.
        idsOf(song).forEach { waitingFor.remove(it, ref) }
        val next = alternatives[song.videoId]?.let { list ->
            list.removeAll { it.key == ref.key || isWrong(song, it) }
            list.removeFirstOrNull()
        }
        if (next != null) remember(song, next)
        _ready.update { if (next != null) it + idsOf(song).associateWith { next } else it - idsOf(song).toSet() }
        if (next == null) {
            missing.remove(song.videoId)
            request(song, sayIfMissing = true)
        } else if (next.site == VideoRef.Site.YOUTUBE) fetchNonMusic(next.id)
    }

    private fun isWrong(song: Song, ref: VideoRef): Boolean =
        keysOf(song).any { k -> ref.key in prefs?.getStringSet(WRONG + k, emptySet()).orEmpty() }

    /**
     * BitChord Audio: [ref] can't be played here (YouTube refused every
     * client): the song's next likely video takes its place.
     */
    fun failed(mediaId: String, ref: VideoRef, transient: Boolean = false) {
        if (transient) return failedForNow(mediaId, ref)
        songOf(mediaId)?.let { forgetFound(it, ref) }
        giveUp(mediaId, ref)
    }

    /** [ref] isn't tried again this session: the song's next video, or another one looked up. */
    private fun giveUp(mediaId: String, ref: VideoRef) {
        unplayable += ref.key
        if (_ready.value[mediaId] != ref) return
        val next = alternatives[mediaId]?.let { list ->
            while (list.isNotEmpty() && list.first().key in unplayable) list.removeAt(0)
            list.removeFirstOrNull()
        }
        pairedFrom.remove(mediaId)
        TrackLog.d(TAG, "video ${ref.encode()} won't play here; " + (next?.let { "trying ${it.encode()}" } ?: "no other video"))
        _ready.update { if (next != null) it + (mediaId to next) else it - mediaId - (songOf(mediaId)?.let(::idsOf).orEmpty()).toSet() }
        if (next == null) {
            // One kept from another time brings no others with it: they are looked up now.
            val song = songOf(mediaId)
            if (song != null) request(song) else missing += mediaId
        } else if (next.site == VideoRef.Site.YOUTUBE) fetchNonMusic(next.id)
    }

    /** The AnimeThemes video each media id is to show once it is here. */
    private val waitingFor = ConcurrentHashMap<String, VideoRef>()

    /**
     * BitChord Audio: [ref], of AnimeThemes, is downloading slower than it plays: the song's next
     * video (looked up when none is known) shows until it is here, and then it takes its place.
     */
    fun meanwhile(mediaId: String, ref: VideoRef) {
        val ctx = app ?: return
        val song = songOf(mediaId)
        val ids = (song?.let(::idsOf).orEmpty() + mediaId).distinct()
        if (cached(mediaId) != ref || waitingFor.put(mediaId, ref) == ref) return
        ids.forEach { waitingFor[it] = ref }
        notice(R.string.video_animethemes_slow)
        fun standsIn(v: VideoRef) = v.site != VideoRef.Site.ANIMETHEMES && v.key !in unplayable && (song == null || !isWrong(song, v))
        scope.launch {
            val other = alternatives[mediaId]?.toList()?.firstOrNull(::standsIn)
                ?: song?.let { s -> runCatching { resolve(s, besides = ref) }.getOrNull() }?.takeIf(::standsIn)
            // Here by now, or another one chosen: nothing to stand in for.
            if (waitingFor[mediaId] != ref || cached(mediaId) != ref) return@launch
            TrackLog.d(TAG, "AnimeThemes is slow: " + (other?.let { "${it.encode()} meanwhile" } ?: "no other video to show meanwhile"))
            if (other == null) return@launch
            _ready.update { it + ids.associateWith { other } }
            if (other.site == VideoRef.Site.YOUTUBE) fetchNonMusic(other.id)
        }
        scope.launch {
            val here = ThemeFiles.get(ctx, AnimeThemes.videoOf(ref.id)).file != null
            val waited = ids.filter { waitingFor.remove(it, ref) }
            if (!here || waited.isEmpty()) return@launch
            val shown = _ready.value[mediaId]
            if (shown == null || shown == ref) return@launch
            TrackLog.d(TAG, "AnimeThemes' video is here: shown in place of ${shown.encode()}")
            _ready.update { it + waited.associateWith { ref } }
        }
    }

    private val retries = ConcurrentHashMap<String, Int>()

    /**
     * BitChord Audio: [ref] didn't answer in time — YouTube busy or refusing for a while
     * (the log: every client failing at once, "Sorry…" pages), not a video that can't
     * play. It isn't struck off: a video you chose is asked again in a moment rather
     * than swapped for another, and a found one gives way to the next for now, kept
     * behind it to come back to. Gone for good only after several tries.
     */
    private fun failedForNow(mediaId: String, ref: VideoRef) {
        val tries = (retries[ref.key] ?: 0) + 1
        retries[ref.key] = tries
        if (tries > 3) return giveUp(mediaId, ref)
        if (_ready.value[mediaId] != ref) return
        val chosen = prefs?.getString(LINK + "id:" + mediaId, null)?.let(VideoRef::decode) == ref
        val list = alternatives[mediaId]
        val next = if (chosen) null else list?.let {
            while (it.isNotEmpty() && it.first().key in unplayable) it.removeAt(0)
            it.removeFirstOrNull()
        }
        if (next != null) {
            list?.add(ref)
            pairedFrom.remove(mediaId)
            TrackLog.d(TAG, "video ${ref.encode()} didn't answer; trying ${next.encode()} for now")
            _ready.update { it + (mediaId to next) }
            if (next.site == VideoRef.Site.YOUTUBE) fetchNonMusic(next.id)
            return
        }
        // AnimeThemes busy: it rests 20 minutes, so the song's other videos are looked up meanwhile.
        val song = songOf(mediaId)
        if (!chosen && song != null && ref.site == VideoRef.Site.ANIMETHEMES && AnimeThemes.resting()) {
            _ready.update { it - mediaId - idsOf(song).toSet() }
            request(song)
            return
        }
        // The same video again, in a while: taken off and put back, so the player asks anew.
        TrackLog.d(TAG, "video ${ref.encode()} didn't answer; asking again in ${10 * tries}s")
        _ready.update { it - mediaId }
        scope.launch {
            kotlinx.coroutines.delay(10_000L * tries)
            if (_ready.value[mediaId] == null && mediaId !in missing) _ready.update { it + (mediaId to ref) }
        }
    }

    /** BitChord Audio: the YouTube release of [song] — what it plays in place of, or the best match. */
    suspend fun youTubeSongOf(song: Song): String? {
        if (LocalLikes.isYouTubeId(song.videoId) && !song.isVideo) return song.videoId
        SongOrigins.originOf(song.videoId)?.takeIf { LocalLikes.isYouTubeId(it.videoId) && !it.isVideo }?.let { return it.videoId }
        LocalLikes.youTubeOf(song.videoId)?.let { return it }
        val results = YtMusicRepository.search("${song.title} ${song.artist.split(',').first().trim()}", SearchFilter.SONGS)
            .getOrNull().orEmpty()
            .mapNotNull { (it as? SearchResult.Track)?.song ?: (it as? SearchResult.TopTrack)?.song }
            .filterNot { it.isVideo }
        return TrackMatcher.best(results, TrackMatcher.targetOf(song))?.videoId
    }

    /** The closest YouTube video to [song] by title, artist and length. */
    private suspend fun bestVideo(song: Song): Song? {
        val results = youTube("${song.title} ${song.artist.split(',').first().trim()}")
        val target = TrackMatcher.targetOf(song)
        return TrackMatcher.best(results, target)
    }

    /** YouTube's videos for [query], karaoke and the like left out unless asked for. */
    private val OFFICIAL = Regex("(?i)official\\s*(music\\s*)?video|official\\s*mv|\\bm/?v\\b|\\bpv\\b|music\\s*video|ミュージックビデオ|官方")
    private val NOT_THE_VIDEO = Regex(
        "(?i)lyric|letra|歌詞|visuali[sz]er|official\\s*audio|\\(audio\\)|\\[audio\\]|slowed|sped\\s*up|reverb|nightcore|8\\s*bit|" +
            "remix|cover|karaoke|instrumental|fan\\s*made|fanmade|\\bamv\\b|reaction|tutorial|piano|\\blive\\b|ライブ",
    )

    private fun loose(s: String) = s.lowercase().replace('$', 's').filter { it.isLetterOrDigit() }

    /**
     * BitChord Audio: how much a video looks like the song's official video:
     * named so, or on a VEVO / the artist's own channel; a lyric video,
     * visualizer, audio upload, edit or live take counts against it (unless
     * the song itself is one).
     */
    fun officialScore(video: Song, song: Song?): Int {
        val title = video.title
        val channel = loose(video.byline)
        val songTitle = song?.title.orEmpty()
        var score = 0
        if (OFFICIAL.containsMatchIn(title)) score += 50
        if ("vevo" in channel || "official" in channel) score += 30
        val artist = song?.artist?.split(',')?.firstOrNull()?.let(::loose).orEmpty()
        if (artist.length >= 2 && (channel == artist || channel.startsWith(artist))) score += 25
        // The artist named in the title or as the channel: the song as they
        // sing it. Named nowhere: likely someone else's take (a cover, an
        // UTAU or Vocaloid version, a fan edit).
        if (artist.length >= 3) {
            score += if (artist in loose(title) || artist in channel) 40 else -20
        }
        NOT_THE_VIDEO.findAll(title).forEach { m ->
            if (!songTitle.contains(m.value, ignoreCase = true)) score -= 60
        }
        return score
    }

    suspend fun youTube(query: String, song: Song? = null): List<Song> = withContext(Dispatchers.IO) {
        youTubeResults(query, YtMusicRepository.search(query, SearchFilter.VIDEOS).getOrNull().orEmpty(), song)
    }

    private fun youTubeResults(query: String, found: List<SearchResult>, song: Song? = null): List<Song> {
        val wantsKaraoke = TrackMatcher.isKaraokeLike(query)
        return found
            .mapNotNull {
                when (it) {
                    is SearchResult.Track -> it.song
                    is SearchResult.TopTrack -> it.song
                    else -> null
                }
            }
            .filter { wantsKaraoke || !TrackMatcher.isKaraokeLike(it.title, it.albumName) }
            .let { list ->
                // Official videos first, otherwise YouTube's order.
                if (song == null) list
                else list.withIndex().sortedWith(compareByDescending<IndexedValue<Song>> { officialScore(it.value, song) }.thenBy { it.index }).map { it.value }
            }
    }

    /** BitChord Audio: a short notice from the video player (once per kind of trouble a session). */
    private val noticed = ConcurrentHashMap.newKeySet<Int>()
    fun notice(text: Int) { if (noticed.add(text)) say(text) }

    private fun say(text: Int) {
        val ctx = app ?: return
        scope.launch(Dispatchers.Main) { Toast.makeText(ctx, ctx.getString(text), Toast.LENGTH_SHORT).show() }
    }
}
