package com.music.bitchord.data.lyrics

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.NightShift
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.music.bitchord.data.covers.CoverWriter
import com.music.bitchord.data.edits.TagWriter
import com.music.bitchord.download.Downloads

/**
 * BitChord Audio: lyrics found once are kept — so a song's lyrics are never
 * looked for (or a different source chosen) again.
 *
 *  - Timed lyrics shown for a song, found automatically or picked by you,
 *    are saved on the phone and on the sync server ([EditedLyrics], which the
 *    player reads before any lookup).
 *  - Every Liked Music song's lyrics are looked up in the background, on
 *    Wi-Fi, a song every few seconds, and kept the same way. Songs no source
 *    has are tried again after a month. Kept word by word, a song is never
 *    searched again; kept with line times only, it is searched once more, in
 *    the sources that give words.
 *  - The lyrics are also written inside the song's own files (the LYRICS
 *    tag, any format, through TagLib) when it is a download on the phone. Your
 *    files in pCloud are not touched.
 */
object LyricsKeeper {

    private const val TAG = "BitChord"
    private const val PREFS = "bitchord_lyrics_keeper"
    private const val RETRY_AFTER_MS = 30L * 24 * 60 * 60 * 1000

    private var prefs: SharedPreferences? = null
    private var app: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("LyricsKeeper"))
    private val embedLock = Mutex()

    private val _embed = MutableStateFlow(true)

    /** Whether lyrics are written inside the song files too. */
    val embed: StateFlow<Boolean> = _embed.asStateFlow()

    fun init(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        app = context.applicationContext
        _embed.value = p.getBoolean(KEY_EMBED, true)
    }

    fun setEmbed(on: Boolean) {
        _embed.value = on
        prefs?.edit()?.putBoolean(KEY_EMBED, on)?.apply()
    }

    private const val KEY_EMBED = "embed_in_files"
    private const val EMBEDDED = "embedded:"

    /**
     * Keeps [lines] as [song]'s lyrics. [picked]: you chose them, so they
     * replace what was kept; otherwise lyrics already kept stay.
     */
    fun keep(song: Song, lines: List<LyricLine>, picked: Boolean = false, upgrade: Boolean = false) {
        if (lines.none { it.timeMs > 0 } || lines.count { it.text.isNotBlank() } < 2) return
        if (!picked && !upgrade && EditedLyrics.has(song.videoId)) return
        if (upgrade && !mayUpgrade(song.videoId)) return
        // BitChord Audio: what an upgrade replaces can be put back (lyric search).
        if (upgrade) EditedLyrics.keepPrevious(song.videoId)
        val wasPicked = upgrade && isPicked(song.videoId)
        EditedLyrics.save(song, lines, besideFile = false, quiet = !picked && !upgrade)
        // BitChord Audio: remembered as chosen by the app (may be upgraded later)
        // or by you (never replaced) — see [isAutoKept].
        prefs?.edit()?.remove(song.videoId)?.apply {
            when {
                picked -> remove(AUTO + song.videoId).putLong(PICKED + song.videoId, System.currentTimeMillis())
                wasPicked -> putLong(PICKED + song.videoId, System.currentTimeMillis())
                else -> putLong(AUTO + song.videoId, System.currentTimeMillis()).remove(PICKED + song.videoId)
            }
        }?.apply()
        // Off the main thread: finding the song's files matches names across the library
        // (a pick from the lyric search froze the screen until Android closed the app).
        scope.launch {
            if (upgrade || picked) runCatching { forgetEmbedded(song) }
            runCatching { embedInFiles(song, lines) }
            // The same song under its other id (your pCloud file ↔ the liked track) gets them too.
            runCatching { twinOf(song.videoId)?.let { adoptTwin(it) } }
        }
    }

    /**
     * BitChord Audio: the same song under its other id — the liked track for one
     * of your files, or the file for a liked track. Lyrics are kept per id, so a
     * song that plays from your file had its own, older lyrics.
     */
    fun twinOf(videoId: String): Song? = runCatching {
        if (com.music.bitchord.data.webdav.WebDavConfig.isWebDavId(videoId)) {
            com.music.bitchord.data.sources.SourceMap.fileSong(videoId)?.let(com.music.bitchord.data.sources.SourceMap::likedSongFor)
        } else {
            com.music.bitchord.data.sources.SourceMap.entry(videoId)?.file?.let(com.music.bitchord.data.sources.SourceMap::fileSong)
        }
    }.getOrNull()?.takeIf { it.videoId != videoId }

    /**
     * [song] takes its twin's kept lyrics when it has none, or when they are
     * better and its own were the app's choice. True when they were taken.
     */
    suspend fun adoptTwin(song: Song): Boolean {
        // BitChord Audio: lyrics you timed by hand under any id of this song (your file, the
        // YouTube track, a local like's link) come along first, whatever scores higher — the
        // song playing from another copy than the one you timed it on showed none of them.
        if (!EditedLyrics.isHandTimed(song.videoId)) {
            val ids = LinkedHashSet<String>()
            twinOf(song.videoId)?.let { ids += it.videoId }
            runCatching { ids += com.music.bitchord.data.LocalLikes.sameAs(song.videoId) }
            runCatching { ids += com.music.bitchord.data.sources.SourceMap.idsForFile(song.videoId) }
            runCatching { com.music.bitchord.data.sources.SourceMap.entry(song.videoId)?.file?.let { ids += it } }
            ids.remove(song.videoId)
            val timed = ids.firstOrNull { EditedLyrics.isHandTimed(it) }
            val lines = timed?.let { EditedLyrics.get(it) }?.takeIf { l -> l.any { it.timeMs > 0 } }
            if (lines != null && EditedLyrics.get(song.videoId)?.map { it.text } != lines.map { it.text }) {
                EditedLyrics.save(song, lines, besideFile = true)
                TrackLog.d(TAG, "lyrics: '${song.title}' took the lyrics you timed on its other copy")
                return true
            }
        }
        val twin = twinOf(song.videoId) ?: return false
        val theirs = EditedLyrics.get(twin.videoId)?.takeIf { l -> l.any { it.timeMs > 0 } } ?: return false
        val mine = EditedLyrics.get(song.videoId)
        if (mine != null && (!mayUpgrade(song.videoId) || mine.map { it.text } == theirs.map { it.text })) return false
        if (mine != null) {
            val d = song.durationMillis().takeIf { it > 0 } ?: twin.durationMillis()
            val japanese = LyricsSearchAll.namesJapanese(song) || LyricsQuality.looksJapanese(mine) || LyricsQuality.looksJapanese(theirs)
            if (LyricsSearchAll.score(theirs, d, japanese) <= LyricsSearchAll.score(mine, d, japanese)) return false
        }
        keep(song, theirs, upgrade = mine != null)
        TrackLog.d(TAG, "lyrics: '${song.title}' took the lyrics kept for its other copy")
        return true
    }

    private const val AUTO = "auto:"
    private const val PICKED = "picked:"

    /** BitChord Audio: lyrics you picked from the lyric search (not timed by hand). */
    fun notePicked(videoId: String) {
        prefs?.edit()?.putLong(PICKED + videoId, System.currentTimeMillis())?.remove(AUTO + videoId)?.apply()
    }

    // BitChord Audio: a pick stays a pick whatever rewrites the file later (a shift, a copy
    // for the song's other id, a restore from pCloud) — the app's own saves clear the mark.
    fun isPicked(videoId: String): Boolean = (prefs?.getLong(PICKED + videoId, 0L) ?: 0L) > 0L

    /**
     * BitChord Audio: whether a better version may replace the kept lyrics on
     * its own — the app's choice, or one you picked from the search (then only
     * by word-by-word lyrics of the same song). Lyrics you timed never.
     */
    // Yours only when picked from the search or timed by hand. Kept lyrics with no mark
    // (kept before the marks existed, or whose file was rewritten since) were the app's own.
    fun mayUpgrade(videoId: String): Boolean = !EditedLyrics.isHandTimed(videoId) && !isPicked(videoId)

    /**
     * Whether the lyrics kept for [videoId] were chosen by the app (the best
     * found then), not picked or timed by you — and so may be replaced when a
     * better version turns up. A save in the editor afterwards makes them yours.
     */
    fun isAutoKept(videoId: String): Boolean {
        val at = prefs?.getLong(AUTO + videoId, 0L) ?: 0L
        if (at <= 0L) return false
        val saved = EditedLyrics.savedAt(videoId)
        return saved == 0L || saved <= at + 5_000
    }

    private fun forgetEmbedded(song: Song) {
        val e = prefs?.edit() ?: return
        e.remove(EMBEDDED + "d:" + song.videoId)
        e.apply()
    }

    /**
     * [lines] written into [song]'s download. Each file once; choosing other
     * lyrics writes them again.
     */
    private suspend fun embedInFiles(song: Song, lines: List<LyricLine>, wifiOnlyAll: Boolean = false) {
        val ctx = app ?: return
        if (!_embed.value || song.isVideo) return
        val lrc = SidecarLyrics.toLrc(lines, null, null, 0).trim()
        if (lrc.isBlank()) return
        // BitChord Audio: files are written at night only (the night pass writes what is
        // waiting) — writing into the playing file restarted its sound mid-song.
        if (!com.music.bitchord.data.BackgroundHours.now()) return
        embedLock.withLock {
            val p = prefs ?: return
            val change = TagWriter.Change(lyrics = lrc)
            // A file on the phone only: a pCloud address in localUri is no download
            // ("No content provider" — it was tried as one).
            val download = (song.localUri ?: Downloads.verifiedSavedUri(song.videoId))
                ?.takeIf { it.startsWith("content:") || it.startsWith("file:") }
            if (download != null && !p.contains(EMBEDDED + "d:" + song.videoId) &&
                (!wifiOnlyAll || AppSettings.meteredConnection.value == false)
            ) {
                val o = TagWriter.intoDownload(ctx, download, change)
                if (o !is CoverWriter.Outcome.Failed) p.edit().putBoolean(EMBEDDED + "d:" + song.videoId, true).apply()
                TrackLog.d(TAG, "lyrics into the download of ${song.title}: $o")
            }
        }
    }

    /** Lyrics kept before (or while on mobile data) written into the liked songs' files. */
    private suspend fun embedKept(songs: List<Song>) {
        if (!_embed.value) return
        val p = prefs ?: return
        var done = 0
        for (s in songs) {
            if (AppSettings.meteredConnection.value != false || !_embed.value) break
            if (s.isVideo || !EditedLyrics.has(s.videoId)) continue
            if (!NightShift.breathe()) break
            val hasDownload = (s.localUri ?: Downloads.verifiedSavedUri(s.videoId))
                ?.let { it.startsWith("content:") || it.startsWith("file:") } == true
            if (!hasDownload || p.contains(EMBEDDED + "d:" + s.videoId)) continue
            val lines = EditedLyrics.get(s.videoId) ?: continue
            if (lines.none { it.timeMs > 0 }) continue
            runCatching { embedInFiles(s, lines, wifiOnlyAll = true) }
            done++
            delay(1_500)
        }
        if (done > 0) TrackLog.d(TAG, "lyrics: written into the files of $done songs")
    }

    @Volatile
    private var running = false

    /** Looks up the lyrics of every Liked Music song not kept yet, while on Wi-Fi. */
    suspend fun prefetchLiked() {
        if (running) return
        running = true
        try {
            val songs = LikedMusicCache.load(LikedMusicCache.lastProfile)?.songs.orEmpty()
            if (prefs?.getBoolean(KEY_PICKS_BACK, false) == false) {
                picksBack(songs)
                prefs?.edit()?.putBoolean(KEY_PICKS_BACK, true)?.apply()
            }
            if (prefs?.getBoolean(KEY_WORD_SWEEP, false) == false) {
                if (wordSweep(songs)) prefs?.edit()?.putBoolean(KEY_WORD_SWEEP, true)?.apply()
            }
            val now = System.currentTimeMillis()
            val todo = songs.filter { s ->
                !s.isVideo && !EditedLyrics.has(s.videoId) &&
                    (prefs?.getLong(s.videoId, 0L) ?: 0L).let { tried -> now - tried > RETRY_AFTER_MS }
            }
            if (prefs?.getBoolean(KEY_RECHECKED, false) == false) {
                if (recheckKept(songs)) prefs?.edit()?.putBoolean(KEY_RECHECKED, true)?.apply()
            }
            if (todo.isEmpty()) {
                embedKept(songs)
                return
            }
            TrackLog.d(TAG, "lyrics: looking up ${todo.size} liked songs in the background")
            var found = 0
            for (s in todo) {
                if (AppSettings.meteredConnection.value != false || !NightShift.breathe()) break
                val lines = withTimeoutOrNull(45_000) { runCatching { lookUp(s) }.getOrNull() }
                if (lines != null) keep(s, lines)
                // Also what was found and couldn't be kept (no times, a single line): it was
                // looked for again on every pass of every night.
                if (EditedLyrics.has(s.videoId)) found++ else {
                    prefs?.edit()?.putLong(s.videoId, System.currentTimeMillis())?.apply()
                }
                delay(2_500)
            }
            TrackLog.d(TAG, "lyrics: kept $found of ${todo.size} looked up")
            embedKept(songs)
        } finally {
            running = false
        }
    }

    /**
     * BitChord Audio: one pass over lyrics kept before the lyric sources
     * checked that a hit was the right song (KuGou and Megalobiz answered any
     * search with *something* — often a Chinese song of the same length). The
     * app's own picks are looked up again: replaced when a different version
     * is found now, dropped — here and from the download
     * they were written into — when nothing is. Lyrics you picked or timed are
     * left alone, unless they are Chinese-script lyrics on a song whose names
     * have none, which only the old matching could have produced.
     *
     * True once every song was seen (a mobile-data break leaves it for later).
     */
    private suspend fun recheckKept(songs: List<Song>): Boolean {
        val suspects = songs.filter { s ->
            !s.isVideo && EditedLyrics.has(s.videoId) && !tried(RECHECKED, s) &&
                (isAutoKept(s.videoId) || (!namesHaveCjk(s) && EditedLyrics.get(s.videoId)?.let(::chineseOnly) == true))
        }
        if (suspects.isEmpty()) return true
        TrackLog.d(TAG, "lyrics: checking ${suspects.size} kept lyrics against the stricter matching")
        var replaced = 0
        var dropped = 0
        for (s in suspects) {
            if (AppSettings.meteredConnection.value != false || !NightShift.breathe()) return false
            val kept = EditedLyrics.get(s.videoId) ?: continue
            val auto = isAutoKept(s.videoId)
            val now = withTimeoutOrNull(45_000) { runCatching { lookUp(s) }.getOrNull() }
            markTried(RECHECKED, s)
            when {
                now != null && now.map { it.text } != kept.map { it.text } -> {
                    if (!auto) prefs?.edit()?.putLong(AUTO + s.videoId, System.currentTimeMillis())?.apply()
                    keep(s, now, upgrade = true)
                    replaced++
                    TrackLog.d(TAG, "lyrics: replaced the kept lyrics of '${s.title}'")
                }
                now == null && (auto || chineseOnly(kept)) -> {
                    unkeep(s)
                    dropped++
                    TrackLog.d(TAG, "lyrics: dropped the kept lyrics of '${s.title}' (no matching lyrics found)")
                }
            }
            delay(2_500)
        }
        TrackLog.d(TAG, "lyrics: kept-lyrics check done — $replaced replaced, $dropped dropped of ${suspects.size}")
        return true
    }

    /** Kept lyrics undone where they went: the app and the download. */
    private suspend fun unkeep(song: Song) {
        EditedLyrics.clear(song.videoId)
        prefs?.edit()?.remove(AUTO + song.videoId)?.putLong(song.videoId, System.currentTimeMillis())?.apply()
        val ctx = app ?: return
        val p = prefs ?: return
        embedLock.withLock {
            val download = song.localUri ?: Downloads.verifiedSavedUri(song.videoId)
            if (download != null && p.contains(EMBEDDED + "d:" + song.videoId)) {
                runCatching { TagWriter.intoDownload(ctx, download, TagWriter.Change(lyrics = "")) }
                p.edit().remove(EMBEDDED + "d:" + song.videoId).apply()
            }
        }
    }

    private val CJK = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]")
    private val KANA_OR_HANGUL = Regex("[\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]")
    private val HAN = Regex("\\p{IsHan}")

    private fun namesHaveCjk(s: Song) = CJK.containsMatchIn(s.title) || CJK.containsMatchIn(s.artist) ||
        CJK.containsMatchIn(s.albumName.orEmpty())

    /** Mostly Han characters and no kana or hangul anywhere: Chinese, not Japanese. */
    private fun chineseOnly(lines: List<LyricLine>): Boolean {
        val text = lines.filter { it.text.isNotBlank() }
        if (text.isEmpty() || text.any { KANA_OR_HANGUL.containsMatchIn(it.text) }) return false
        return text.count { HAN.containsMatchIn(it.text) } * 2 >= text.size
    }

    private const val KEY_RECHECKED = "kept_rechecked_v1"
    private const val KEY_WORD_SWEEP = "word_sweep_v1"
    private const val KEY_PICKS_BACK = "picks_back_v1"

    /**
     * BitChord Audio: once — lyrics you picked that the app later swapped on its
     * own for word-by-word lyrics with no Japanese in them (an English version
     * or a translation of a Japanese song) are put back to your pick.
     */
    private suspend fun picksBack(songs: List<Song>) {
        var back = 0
        for (s in songs) {
            if (s.isVideo || !EditedLyrics.hasPrevious(s.videoId) || EditedLyrics.isHandTimed(s.videoId)) continue
            val now = EditedLyrics.get(s.videoId) ?: continue
            val before = EditedLyrics.previous(s.videoId) ?: continue
            val d = s.durationMillis()
            val translation = now.none { CrossScript.hasJapanese(it.text) } &&
                LyricsQuality.score(now, true, d) < LyricsQuality.score(now, false, d)
            if (!translation || before.none { CrossScript.hasJapanese(it.text) }) continue
            keep(s, before, picked = true)
            notePicked(s.videoId)
            EditedLyrics.dropPrevious(s.videoId)
            back++
            TrackLog.d(TAG, "lyrics: your pick for '${s.title}' put back (the app had swapped in a translation)")
        }
        if (back > 0) TrackLog.d(TAG, "lyrics: $back picks put back")
    }

    /**
     * BitChord Audio: once, over every liked song — the full search (as the
     * manual "Search all") for the ones whose lyrics are not word by word yet,
     * and for the ones never found. Word-by-word lyrics replace kept ones the
     * app chose; ones you picked or timed only give way to word-by-word lyrics
     * of the same song. True once every song was seen.
     */
    private suspend fun wordSweep(songs: List<Song>): Boolean {
        // Only songs with no lyrics yet, or with lyrics the app chose: your picks are final.
        val todo = songs.filter { s ->
            !s.isVideo && !tried(WORDS, s) && (!EditedLyrics.has(s.videoId) || (mayUpgrade(s.videoId) && EditedLyrics.get(s.videoId)?.any { it.isWordSynced } != true))
        }
        if (todo.isEmpty()) return true
        TrackLog.d(TAG, "lyrics: word-by-word sweep over ${todo.size} liked songs")
        var upgraded = 0
        var found = 0
        for (s in todo) {
            if (AppSettings.meteredConnection.value != false || !NightShift.breathe()) return false
            val kept = EditedLyrics.get(s.videoId)
            val now = withTimeoutOrNull(60_000) { runCatching { lookUp(s, wordsOnly = kept?.any { it.timeMs > 0 } == true) }.getOrNull() }
            markTried(WORDS, s)
            if (now != null) {
                val duration = s.durationMillis()
                val japanese = LyricsSearchAll.namesJapanese(s) || LyricsQuality.looksJapanese(now) ||
                    (kept != null && LyricsQuality.looksJapanese(kept))
                when {
                    kept == null -> { keep(s, now); found++ }
                    mayUpgrade(s.videoId) && now.map { it.text } != kept.map { it.text } &&
                        LyricsSearchAll.score(now, duration, japanese) > LyricsSearchAll.score(kept, duration, japanese) -> {
                        keep(s, now, upgrade = true)
                        upgraded++
                        TrackLog.d(TAG, "lyrics: '${s.title}' now word by word")
                    }
                }
            } else if (kept == null) {
                prefs?.edit()?.putLong(s.videoId, System.currentTimeMillis())?.apply()
            }
            delay(1_500)
        }
        TrackLog.d(TAG, "lyrics: word-by-word sweep done — $upgraded upgraded, $found newly found of ${todo.size}")
        return true
    }

    // BitChord Audio: each pass goes on the next night from the song it was at. It started again
    // from the first one, asking every service about the same songs night after night.
    private const val WORDS = "words:"
    private const val RECHECKED = "rechecked:"
    private fun tried(pass: String, s: Song) = prefs?.contains(pass + s.videoId) == true
    private fun markTried(pass: String, s: Song) { prefs?.edit()?.putBoolean(pass + s.videoId, true)?.apply() }

    /** Songs whose lyrics were looked for before they played, this run. */
    private val ahead = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun lookedAhead(videoId: String): Boolean = videoId in ahead

    /**
     * BitChord Audio: the lyrics of the song coming next, looked for while the one before it plays
     * and kept, so they are there when it starts. Nothing is asked for one with word-by-word
     * lyrics saved, or with ones you picked or timed; once a run for the rest.
     */
    suspend fun lookAhead(song: Song) = withContext(Dispatchers.IO) {
        val ctx = app ?: return@withContext
        val id = song.videoId
        if (!AppSettings.syncedLyrics.value || AppSettings.meteredConnection.value == null || id in ahead) return@withContext
        runCatching { adoptTwin(song) }
        val kept = EditedLyrics.get(id)
        if (kept != null && (kept.any { it.isWordSynced } || !mayUpgrade(id))) return@withContext
        // Your own lyrics, beside the file or in it, come first when it plays: nothing to look for.
        if (kept == null && BadLyrics.OWN !in BadLyrics.flagged(id)) {
            if (AppSettings.ownLyricsFirst.value &&
                SidecarLyrics.forSong(ctx, id, song.localUri, song.localPath, listOf(song.title), listOf(song.artist)) != null
            ) return@withContext
            if (song.localUri?.let { EmbeddedLyrics.forUri(ctx, it) }?.let(EmbeddedLyrics::isSynced) == true) return@withContext
        }
        val found = withTimeoutOrNull(60_000) { lookUp(song, wordsOnly = kept?.any { it.timeMs > 0 } == true) }
        ahead += id
        TrackLog.d(TAG, "lyrics: '${song.title}' looked for before it plays: " + if (found == null) "nothing better" else if (found.any { it.isWordSynced }) "word by word" else "by lines")
        if (found == null) return@withContext
        if (kept == null) return@withContext keep(song, found)
        val japanese = LyricsSearchAll.namesJapanese(song) || LyricsQuality.looksJapanese(found) || LyricsQuality.looksJapanese(kept)
        val length = song.durationMillis()
        if (LyricsSearchAll.score(found, length, japanese) > LyricsSearchAll.score(kept, length, japanese)) keep(song, found, upgrade = true)
    }

    /** The best lyrics for [s]; [wordsOnly]: it has timed ones already, so only word by word will do. */
    private suspend fun lookUp(s: Song, wordsOnly: Boolean = false): List<LyricLine>? {
        val seconds = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
            ?.fold(0) { acc, p -> acc * 60 + p } ?: return null
        if (seconds <= 0) return null
        val flagged = BadLyrics.flagged(s.videoId)
        // BitChord Audio: every source the lyric search offers, as the search does.
        val sources = LyricsSource.offered.filterTo(LinkedHashSet()) { it.name !in flagged && !it.untimed && (!wordsOnly || it in LyricsSource.withWords) }
        if (sources.isEmpty()) return null
        val artist = LyricNames.lookupArtist(s.videoId, s.title, s.artist)
        val spellings = runCatching { LyricNames.variants(s.title, artist, seconds * 1000L) }.getOrDefault(emptyList())
        // BitChord Audio: the best version under any name (see LyricsRepository.best).
        val best = LyricsRepository.best(
            videoId = s.videoId,
            spellings = LyricAliases.queries(s.videoId, s.title, artist, spellings).map { LyricsRepository.Spelling(it.title, it.artist) },
            durationMs = seconds * 1000L,
            album = s.albumName,
            sources = sources,
            order = AppSettings.lyricsSourceOrder.value,
        )
        // Word by word already: nothing else is asked.
        if (best?.result?.lines?.any { it.isWordSynced } == true) return best.result.lines
        // BitChord Audio: and the manual search, as it runs by hand — the best of both.
        val all = runCatching { LyricsSearchAll.answers(s, sources = if (wordsOnly) LyricsSource.withWords else LyricsSource.offered) }.getOrDefault(emptyList())
            .filter { r -> r.source.name !in flagged && r.lines.any { it.timeMs > 0 } }
        val auto = best?.result?.takeIf { r -> r.lines.any { it.timeMs > 0 } }
        val japanese = LyricsSearchAll.namesJapanese(s) || listOfNotNull(auto).plus(all).any { LyricsQuality.looksJapanese(it.lines) }
        val manual = LyricsSearchAll.best(all, seconds * 1000L, japanese)
        val pick = listOfNotNull(auto, manual).maxByOrNull { LyricsSearchAll.score(it.lines, seconds * 1000L, japanese) }
        return pick?.lines?.takeIf { l -> !wordsOnly || l.any { it.isWordSynced } }
    }
}
