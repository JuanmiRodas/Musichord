package com.music.bitchord.data.lyrics

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * BitChord Audio: the manual lyrics search ("Search all", in the lyrics menu),
 * run without the dialog — the same names (yours, else the song's names in
 * romaji and Japanese), the same sources, the same requests — so what the
 * automatic choice sees is exactly what you would see searching by hand.
 * The best of it is then picked by [LyricsQuality]: word by word first.
 */
object LyricsSearchAll {

    /** Every answer for [song], as the manual search gets them. */
    suspend fun answers(
        song: Song,
        timeoutMs: Long = 30_000,
        sources: Collection<LyricsSource> = LyricsSource.offered,
        onResult: ((LyricsRepository.Result) -> Unit)? = null,
    ): List<LyricsRepository.Result> {
        val mine = LyricAliases.userNames(song.videoId, song.title, song.artist)
        val (titles, artists) = if (!mine.isEmpty) {
            mine.titles to mine.artists
        } else {
            val s = runCatching { LyricNames.suggest(song) }.getOrNull()
            (s?.titles ?: listOf(song.title)) to (s?.artists ?: listOf(song.artist))
        }
        val rounds = rounds(titles, artists)
        if (rounds.isEmpty()) return emptyList()
        val duration = song.durationMillis()
        val flagged = BadLyrics.flagged(song.videoId)
        val asked = sources.filter { it.name !in flagged }
        val out = java.util.Collections.synchronizedList(ArrayList<LyricsRepository.Result>())
        withTimeoutOrNull(timeoutMs) {
            for (round in rounds) {
                coroutineScope {
                    for ((t, a) in round) launch {
                        LyricsRepository.everyAnswer(song.videoId, t, a, duration, song.albumName, asked) { r ->
                            out += r
                            onResult?.invoke(r)
                        }
                    }
                }
                if (synchronized(out) { out.any { it.source !in LyricsRepository.BY_VIDEO } }) break
            }
        }
        return synchronized(out) { out.toList() }
    }

    /**
     * The searches to make for these names, a name in both scripts taken as
     * the two it is ([BilingualName]). Several rounds of [ROUND] at most, each
     * only worth asking when the one before found nothing.
     */
    fun rounds(titles: List<String>, artists: List<String>): List<List<LyricsRepository.Spelling>> =
        BilingualName.pairs(
            BilingualName.splitAll(titles).take(MAX_TITLES),
            BilingualName.splitAll(artists).take(MAX_ARTISTS),
        ).take(2 * ROUND).chunked(ROUND)

    private const val ROUND = 6
    private const val MAX_TITLES = 4
    private const val MAX_ARTISTS = 6

    /** The best of [answers] for a song of [durationMs]: word by word, then line by line, then the rest. */
    fun best(answers: List<LyricsRepository.Result>, durationMs: Long, japaneseSong: Boolean = false): LyricsRepository.Result? {
        if (answers.isEmpty()) return null
        val japanese = japaneseSong || answers.any { LyricsQuality.looksJapanese(it.lines) }
        return answers.maxByOrNull { LyricsQuality.score(it.lines, japanese, durationMs) }
    }

    /**
     * One scale for every comparison of two lyrics of a song — on screen, kept,
     * in the background — so two places never disagree and swap them back and
     * forth. [japaneseSong]: the song is Japanese (its names, or any lyrics
     * found for it, say so) — whatever these [lines] are written in.
     */
    fun score(lines: List<LyricLine>, durationMs: Long, japaneseSong: Boolean = false): Int =
        LyricsQuality.score(lines, japaneseSong || LyricsQuality.looksJapanese(lines), durationMs)

    fun namesJapanese(song: Song): Boolean =
        CrossScript.hasJapanese(song.title) || CrossScript.hasJapanese(song.artist) || CrossScript.hasJapanese(song.albumName.orEmpty())

    /**
     * Whether two sets of lyrics are the same song — compared in traditional
     * kanji (a Chinese source writes some simplified) and regardless of where
     * the lines break.
     */
    fun sameSong(a: List<LyricLine>, b: List<LyricLine>): Boolean {
        val toTraditional = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            runCatching { android.icu.text.Transliterator.getInstance("Hans-Hant") }.getOrNull()
        } else {
            null
        }
        fun pairs(lines: List<LyricLine>): Set<String> {
            val raw = lines.joinToString("") { it.text }
            val t = (toTraditional?.transliterate(raw) ?: raw).lowercase().filter { it.isLetterOrDigit() }
            return (0 until (t.length - 1).coerceAtLeast(0)).map { t.substring(it, it + 2) }.toSet()
        }
        val x = pairs(a)
        val y = pairs(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return x.count { it in y }.toDouble() / minOf(x.size, y.size) >= 0.6
    }
}
