package com.music.bitchord.data.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the player gets its lyrics.
 *
 * Sources tried in [order] — the user's own priority list in Settings,
 * defaulting to [LyricsSource.offered]; a [hidden][LyricsSource.hidden] one is
 * never asked, whatever the saved settings say:
 *
 *  - [LrcRed] — Apple Music TTML filed by ISRC, and the catalogue
 *    [BiniLyrics] itself answers from.
 *  - [BetterLyrics], [PaxSenix] and [BiniLyrics] — Apple Music TTML,
 *    per-syllable, from three independent hosts so one having a bad day
 *    doesn't cost the timing.
 *  - [LyricsPlus] — the YouLy+ backend; finest timing of the lot, flakiest hosting.
 *  - [SimpMusicLyrics] — keyed on the video id, so it can't fetch the wrong edit.
 *  - [Unison] — contributed rather than licensed; thin, and occasionally the
 *    only place a track exists.
 *  - [LrcLib], [Musixmatch], [KuGou] — line-synced only, but between them
 *    almost always up, and [KuGou] carries a lot that the others don't.
 *
 * Every enabled source is asked *at the same time*, but their answers are
 * taken in [order]: the loop awaits them one at a time in that sequence, so a
 * lower-priority source finishing first never preempts one still pending
 * ahead of it. Asked one after another instead, a miss on each source would
 * cost its own round trip before the next was even tried, and a track with no
 * lyrics anywhere would spend the best part of a minute finding that out with
 * eight of them. Run together, a miss costs whatever the slowest one needed
 * to still be waited on took.
 *
 * A word-timed answer wins outright. Failing that, a line-timed one is taken
 * from the highest-priority source that had it — better a whole line lighting
 * up in sync than the right animation on lyrics that don't exist.
 *
 * ### Matching on the recording
 *
 * Everything above matches a *name*, and a name is ambiguous in a way that
 * matters: a single and its album cut share a title, an artist and very nearly
 * a length, and routinely differ in the words. An ISRC names one recording and
 * settles it. Two sources accept one — [BiniLyrics] and [LyricsPlus] — and
 * [BiniLyrics] is also the one that hands them out, reporting the ISRC of
 * whatever its own search matched.
 *
 * So the recording is settled *before* anybody is asked for words: one small
 * search against [BiniLyrics], whose answer is a name every other source can
 * use. It costs a round trip at the head of the lookup, which is why it is
 * capped at [IDENTIFY_TIMEOUT_MS] and why its result is kept against the video
 * id — a track asked about twice pays for this once. A downloaded or local file
 * can skip it entirely: its own tags name the recording, which is what the
 * [isrc] parameter is for.
 *
 * Only run when the user has [LyricsSource.BINI_LYRICS] enabled. It is a
 * request to a third party like any other, and a source somebody has turned off
 * is a source this app does not contact — not even for something it would only
 * use to help the sources they left on.
 */
object LyricsRepository {

    /** Lyrics, and which source they turned out to come from. */
    data class Result(val source: LyricsSource, val lines: List<LyricLine>)

    /**
     * [sources] is the user's pick from Settings; anything not in it is not
     * contacted at all. An empty set means no lyrics, which is the same answer
     * as switching the feature off. [order] is tried first-to-last; a source
     * missing from it (an upgrade that added one after the order was last
     * saved) falls in after everything named, in [LyricsSource]'s own order.
     *
     * [prioritizeSyllableSync] decides what happens once *something* has come
     * back: off, the highest-priority source's own answer is taken as-is,
     * word-synced or not — priority is priority, and second-guessing it with
     * more network calls after it has already answered is not what "first"
     * was supposed to mean. On, a merely line-synced answer is kept only as a
     * fallback, and the search keeps going through the rest of [order] for a
     * word-synced one, taking the top-priority source that has one.
     */
    suspend fun lyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        sources: Set<LyricsSource> = LyricsSource.entries.toSet(),
        order: List<LyricsSource> = LyricsSource.entries,
        prioritizeSyllableSync: Boolean = false,
        isrc: String? = null,
        /** Called from the provider job itself, including for lazily-started providers. */
        onSourceStarted: ((LyricsSource) -> Unit)? = null,
        /**
         * Reports a completed provider attempt. A null result is a genuine miss;
         * a cancelled race loser is deliberately not reported as one.
         */
        onSourceResult: ((LyricsSource, Result?) -> Unit)? = null,
        /** Lets callers turn a cancelled race loser back into "not fetched". */
        onSourceCancelled: ((LyricsSource) -> Unit)? = null,
    ): Result? {
        // BitChord Audio: "Romaji (日本語)" is two names, and nobody files a song
        // under both at once: each is asked for in turn (see [BilingualName]).
        val names = BilingualName.expand(listOf(Spelling(title, artist))).take(MAX_SPELLINGS)
        for ((i, name) in names.withIndex()) {
            val last = i == names.lastIndex
            lyricsAs(
                videoId, name.title, name.artist, durationMs, album?.let { BilingualName.matching(it, name.title) },
                sources, order, prioritizeSyllableSync, isrc, onSourceStarted,
                // A miss is only a miss once every name has been tried.
                onSourceResult?.let { report -> { source, found -> if (found != null || last) report(source, found) } },
                onSourceCancelled,
            )?.let { return it }
        }
        return null
    }

    /** [lyrics], under one name. */
    private suspend fun lyricsAs(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
    ): Result? = coroutineScope {
        val sequence = (order + LyricsSource.offered)
            .distinct()
            .filter { it in sources && !it.hidden }
            // BitChord Audio: untimed words only after every timed source.
            .sortedBy { it.untimed }

        // Every source but [SimpMusicLyrics] is asked for a name, and
        // YouTube's is not the name anyone catalogued. Cleaned once, here,
        // rather than by whichever source thought to do it for itself.
        val searchTitle = title.forLyricsSearch()
        val searchArtist = artist.artistForLyricsSearch()

        // Settled before anyone is asked for words, so every source that can
        // name the recording does. What the caller knows beats what we worked
        // out last time, and both beat asking again.
        val known = isrc?.takeIf { it.isNotBlank() } ?: isrcs[videoId]
        val hit = if (known == null) {
            identify(videoId, searchTitle, searchArtist, durationMs, album, sequence)
        } else {
            null
        }
        val recording = known ?: hit?.isrc?.takeIf { it.isNotBlank() }
        val documents = SharedDocuments(this)

        // Genius is a plain text web scraper. To preserve bandwidth and avoid rate-limiting,
        // it starts lazily and is only contacted if all higher-priority synced sources miss.
        val racing: List<Pair<LyricsSource, Deferred<Result?>>> = sequence.map { source ->
            val startMode = if (source.untimed) kotlinx.coroutines.CoroutineStart.LAZY else kotlinx.coroutines.CoroutineStart.DEFAULT
            source to async(Dispatchers.IO, start = startMode) {
                onSourceStarted?.invoke(source)
                try {
                    val found = fetch(
                        source,
                        videoId,
                        searchTitle,
                        searchArtist,
                        durationMs,
                        album,
                        recording,
                        hit,
                        documents::get,
                    )?.let { result(source, it) }
                    onSourceResult?.invoke(source, found)
                    found
                } catch (cancelled: CancellationException) {
                    onSourceCancelled?.invoke(source)
                    throw cancelled
                } catch (_: Exception) {
                    onSourceResult?.invoke(source, null)
                    null
                }
            }
        }

        try {
            pick(racing.map { (source, job) -> source to suspend { job.await() } }, prioritizeSyllableSync)
        } finally {
            // Whoever lost the race is no longer worth waiting on, and
            // coroutineScope will not return while they are still running.
            racing.forEach { it.second.cancel() }
            documents.cancel()
        }
    }

    /**
     * The first word-synced result in [racing] order; failing that, the first
     * line-synced one; failing that, the first plain one. Without
     * [prioritizeSyllableSync], the first timed result wins outright.
     *
     * Plain and line-synced are kept apart: a plain result that happened to
     * arrive first must not shadow a line-synced one further down the order.
     */
    internal suspend fun pick(
        racing: List<Pair<LyricsSource, suspend () -> Result?>>,
        prioritizeSyllableSync: Boolean,
    ): Result? {
        var lineSynced: Result? = null
        var plain: Result? = null
        for ((source, await) in racing) {
            // If we already found a line-synced or better result, skip Genius completely
            // BitChord Audio: and every other source of untimed words.
            if ((lineSynced ?: plain) != null && (source == LyricsSource.GENIUS || source.untimed)) continue

            val found = runCatching { await() }.getOrNull() ?: continue
            if (found.lines.any { it.isWordSynced }) return found
            if (found.lines.any { it.timeMs > 0 }) {
                if (!prioritizeSyllableSync) return found
                if (lineSynced == null) lineSynced = found
            } else if (plain == null) {
                plain = found
            }
        }
        return lineSynced ?: plain
    }

    private suspend fun fetch(
        source: LyricsSource,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        isrc: String?,
        /** What [identify] already found, where it ran; saves a second search. */
        hit: BiniLyrics.Hit?,
        /** Fetches a document once per lookup, however many sources want it. */
        get: suspend (String) -> String?,
    ): List<LyricLine>? {
        val found = when (source) {
            LyricsSource.LRC_RED -> LrcRed.lyrics(title, artist, durationMs, isrc, get)
            LyricsSource.BETTER_LYRICS -> BetterLyrics.lyrics(title, artist, durationMs, album)
            LyricsSource.BETTER_LYRICS_PORTATO -> BetterLyrics.portato(title, artist, durationMs, album)
            LyricsSource.LYRICS_PLUS -> LyricsPlus.lyrics(title, artist, durationMs, album, isrc)
            LyricsSource.BINI_LYRICS ->
                (hit?.let { BiniLyrics.lyricsFor(it, get) }
                    ?: BiniLyrics.lyrics(title, artist, durationMs, album, isrc, get))
                    ?.also { remember(videoId, it.isrc) }
                    ?.lines
            LyricsSource.UNISON -> Unison.lyrics(title, artist, durationMs, album)
            LyricsSource.SIMP_MUSIC -> SimpMusicLyrics.lyrics(videoId, durationMs)
            LyricsSource.YOUTUBE_TRANSCRIPT -> YouTubeTranscriptLyrics.lyrics(videoId)
            LyricsSource.YOUTUBE_MUSIC -> YouTubeMusicLyrics.lyrics(videoId)
            LyricsSource.LRCLIB -> LrcLib.lyrics(title, artist, durationMs)
            LyricsSource.MUSIXMATCH -> Musixmatch.lyrics(title, artist, durationMs)
            LyricsSource.PAXSENIX -> PaxSenix.lyrics(title, artist, durationMs, album)
            LyricsSource.PAXSENIX_SPOTIFY -> PaxSenix.spotifyLyrics(title, artist, durationMs)
            LyricsSource.PAXSENIX_MUSIXMATCH -> PaxSenix.musixmatchLyrics(title, artist, durationMs)
            LyricsSource.KUGOU -> KuGou.lyrics(title, artist, durationMs, album)
            LyricsSource.NETEASE -> NetEase.lyrics(title, artist, durationMs)
            LyricsSource.QQ_MUSIC -> QqMusic.lyrics(title, artist, durationMs)
            LyricsSource.LYRICFIND -> LyricFind.lyrics(title, artist, durationMs)
            LyricsSource.UTATEN -> UtaTen.lyrics(title, artist)
            LyricsSource.UTA_NET -> UtaNet.lyrics(title, artist)
            LyricsSource.J_LYRIC -> JLyric.lyrics(title, artist)
            LyricsSource.MEGALOBIZ -> Megalobiz.lyrics(title, artist)
            LyricsSource.GENIUS -> Genius.lyrics(title, artist)
        }
        // An instrumental's "pure music, please enjoy" is no lyrics, whoever relays it.
        return found?.takeUnless(KuGou::isInstrumentalNotice)
    }

    /**
     * Whichever source won, its lines get the same last pass: the answering
     * vocal split off the lead so it can be drawn under it. Done here rather
     * than in each parser because most of them write it as a bracket and only
     * [TtmlLyrics] knows it structurally — [withBackgroundVocals] leaves that
     * one's own split alone.
     */
    private fun result(source: LyricsSource, lines: List<LyricLine>) =
        Result(source, lines.withBackgroundVocals())

    /**
     * Longest the lookup will wait to find out which recording this is.
     *
     * Short on purpose. Knowing the recording makes every match better, but not
     * knowing it only puts things back where they were a release ago, and a
     * lyrics panel sitting empty because one host is having a slow morning is a
     * worse failure than a fuzzy match.
     */
    private const val IDENTIFY_TIMEOUT_MS = 2_500L

    /**
     * The one request made before the race: which recording is this?
     *
     * Skipped entirely when the source that answers it is switched off, and
     * given up on rather than waited out — see [IDENTIFY_TIMEOUT_MS]. What it
     * finds is remembered, so a track pays for this once rather than once per
     * lookup, and the hit is handed back so [BiniLyrics] need not search twice.
     */
    private suspend fun identify(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sequence: List<LyricsSource>,
    ): BiniLyrics.Hit? {
        if (LyricsSource.BINI_LYRICS !in sequence) return null
        val hit = withTimeoutOrNull(IDENTIFY_TIMEOUT_MS) {
            runCatching { BiniLyrics.identify(title, artist, durationMs, album) }.getOrNull()
        }
        if (hit == null) return null
        remember(videoId, hit.isrc)
        return hit
    }

    /** How many recordings to keep in hand; see [isrcs]. */
    private const val REMEMBERED = 100

    /**
     * The recording behind a video id, once something has worked it out.
     *
     * Bounded, least-recently-used, and in memory only. This is a shortcut,
     * not a store: losing it costs one fuzzy match, which is what every lookup
     * did before any of this, and keeping it on disk would mean keeping a
     * wrong answer on disk too.
     */
    private val isrcs: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(REMEMBERED, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > REMEMBERED
        },
    )

    private fun remember(videoId: String, isrc: String?) {
        if (isrc.isNullOrBlank() || videoId.isEmpty()) return
        isrcs.put(videoId, isrc)
    }

    /**
     * Documents fetched during one lookup, by URL, so two sources after the
     * same file make one request between them. That is the ordinary case, not
     * an edge: [BiniLyrics]' search answers with an [LrcRed] URL, and [LrcRed],
     * handed the ISRC that search found, asks for exactly that URL too.
     *
     * Each download runs in the lookup's own scope rather than the asking
     * source's, so the source that started it losing the race doesn't take
     * the other one's copy down with it; [cancel] ends whatever is left.
     */
    /**
     * BitChord Audio: every source's answer for one title and artist, for the
     * listener to choose from — nothing is picked. All sources are asked at
     * once (switched off or not) and each answer is handed to [onResult] as it
     * arrives; a source that takes longer than [timeoutMs] is left out.
     */
    suspend fun everyAnswer(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        sources: List<LyricsSource> = LyricsSource.offered,
        timeoutMs: Long = 15_000,
        onResult: (Result) -> Unit,
    ) = coroutineScope {
        val documents = SharedDocuments(this)
        try {
            sources.map { source ->
                async(Dispatchers.IO) {
                    val lines = withTimeoutOrNull(timeoutMs) {
                        runCatching {
                            fetch(source, videoId, title.forLyricsSearch(), artist.artistForLyricsSearch(),
                                durationMs, album?.let { BilingualName.matching(it, title) }, null, null, documents::get)
                        }.getOrNull()
                    }
                    if (!lines.isNullOrEmpty() && lines.any { it.text.isNotBlank() }) onResult(result(source, lines))
                }
            }.awaitAll()
        } finally {
            documents.cancel()
        }
    }

    /** BitChord Audio: one way to name the song to the sources. */
    data class Spelling(val title: String, val artist: String)

    /** BitChord Audio: the winner of [best], and the spelling that found it. */
    data class Best(val result: Result, val spelling: Spelling, val score: Int)

    /**
     * BitChord Audio: the best lyrics any enabled source has under any of
     * [spellings] (the song's own names first, then e.g. its Japanese ones),
     * ranked by [LyricsQuality] — word-synced over line-synced over untimed,
     * a Japanese song's own romaji over Japanese alone — with the Settings
     * order breaking ties, then the order of [spellings].
     *
     * Every timed source is asked for every spelling (at most [MAX_SPELLINGS])
     * at once, each given [perSourceTimeoutMs]; [onBetter] hears each new
     * leader as it arrives, so the player can show something at once and
     * upgrade it. Untimed sources only run when nothing timed exists. Per
     * source, [onSourceResult] reports its best answer over all spellings once
     * all of them are in (null: a miss under every spelling).
     */
    suspend fun best(
        videoId: String,
        spellings: List<Spelling>,
        durationMs: Long,
        album: String? = null,
        sources: Set<LyricsSource> = LyricsSource.entries.toSet(),
        order: List<LyricsSource> = LyricsSource.entries,
        isrc: String? = null,
        perSourceTimeoutMs: Long = 12_000,
        onSourceStarted: ((LyricsSource) -> Unit)? = null,
        onSourceResult: ((LyricsSource, Result?) -> Unit)? = null,
        onBetter: ((Best) -> Unit)? = null,
    ): Best? = coroutineScope {
        // BitChord Audio: a name in both scripts, "Romaji (日本語)", is asked for as each of them.
        val names = BilingualName.expand(spellings.filter { it.title.isNotBlank() }).take(MAX_SPELLINGS)
        if (names.isEmpty()) return@coroutineScope null
        val sequence = (order + LyricsSource.offered).distinct().filter { it in sources && !it.hidden }
        val rank = sequence.withIndex().associate { (i, src) -> src to i }
        val japaneseNamed = names.any { CrossScript.hasJapanese(it.title) || CrossScript.hasJapanese(it.artist) }
        val documents = SharedDocuments(this)
        val lock = kotlinx.coroutines.sync.Mutex()
        val found = ArrayList<Triple<Result, Int, LyricsSource>>() // result, spelling index, source
        var leader: Best? = null

        fun japaneseSong() = japaneseNamed || found.any { LyricsQuality.looksJapanese(it.first.lines) }
        fun keyOf(r: Result, qi: Int) = Triple(
            -LyricsQuality.score(r.lines, japaneseSong(), durationMs),
            rank[r.source] ?: Int.MAX_VALUE,
            qi,
        )
        fun leaderNow(): Best? = found.minWithOrNull(compareBy({ keyOf(it.first, it.second).first }, { keyOf(it.first, it.second).second }, { it.second }))
            ?.let { (r, qi, _) -> Best(r, names[qi], LyricsQuality.score(r.lines, japaneseSong(), durationMs)) }

        // The recording, once, from the first spelling — as [lyrics] does.
        val searchFirst = names.first()
        val known = isrc?.takeIf { it.isNotBlank() } ?: isrcs[videoId]
        val hit = if (known == null) {
            identify(videoId, searchFirst.title.forLyricsSearch(), searchFirst.artist.artistForLyricsSearch(), durationMs,
                album?.let { BilingualName.matching(it, searchFirst.title) }, sequence)
        } else null
        val recording = known ?: hit?.isrc?.takeIf { it.isNotBlank() }

        suspend fun round(round: List<LyricsSource>) {
            val pending = java.util.concurrent.ConcurrentHashMap<LyricsSource, Int>()
            val perSource = java.util.concurrent.ConcurrentHashMap<LyricsSource, Result>()
            // Sources that look a song up by its video, not its name, are asked once.
            fun spellingsFor(source: LyricsSource) = if (source in BY_VIDEO) listOf(0) else names.indices.toList()
            round.forEach { pending[it] = spellingsFor(it).size; onSourceStarted?.invoke(it) }
            round.flatMap { source ->
                spellingsFor(source).map { qi ->
                    val name = names[qi]
                    async(Dispatchers.IO) {
                        val lines = withTimeoutOrNull(perSourceTimeoutMs) {
                            runCatching {
                                fetch(
                                    source, videoId, name.title.forLyricsSearch(), name.artist.artistForLyricsSearch(),
                                    durationMs, album?.let { BilingualName.matching(it, name.title) }, if (qi == 0) recording else null, if (qi == 0) hit else null, documents::get,
                                )
                            }.getOrNull()
                        }?.takeIf { l -> l.any { it.text.isNotBlank() } }
                        lock.withLock {
                            if (lines != null) {
                                val r = result(source, lines)
                                found += Triple(r, qi, source)
                                val mine = perSource[source]
                                if (mine == null || LyricsQuality.score(r.lines, japaneseSong(), durationMs) >
                                    LyricsQuality.score(mine.lines, japaneseSong(), durationMs)
                                ) perSource[source] = r
                                val now = leaderNow()
                                if (now != null && now.result !== leader?.result) {
                                    leader = now
                                    onBetter?.invoke(now)
                                }
                            }
                            val left = (pending[source] ?: 1) - 1
                            pending[source] = left
                            if (left == 0) onSourceResult?.invoke(source, perSource[source])
                        }
                    }
                }
            }.awaitAll()
        }

        try {
            round(sequence.filterNot { it.untimed })
            val timedFound = found.any { (r, _, _) -> r.lines.any { it.timeMs > 0 } }
            if (!timedFound) round(sequence.filter { it.untimed })
            lock.withLock { leaderNow() }
        } finally {
            documents.cancel()
        }
    }

    /** BitChord Audio: spellings asked at most per lookup in [best]. */
    private const val MAX_SPELLINGS = 4

    /** BitChord Audio: these answer by the video id, whatever name is asked. */
    val BY_VIDEO = setOf(LyricsSource.SIMP_MUSIC, LyricsSource.YOUTUBE_TRANSCRIPT, LyricsSource.YOUTUBE_MUSIC)

    private class SharedDocuments(private val scope: CoroutineScope) {
        private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

        suspend fun get(url: String): String? =
            inFlight.computeIfAbsent(url) { scope.async(Dispatchers.IO) { lyricsGet(url) } }.await()

        fun cancel() = inFlight.values.forEach { it.cancel() }
    }
}
