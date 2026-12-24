package com.music.bitchord.playback

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.byline
import com.music.bitchord.data.remote.FileName
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the catalogue song behind a video YouTube doesn't pair with
 * one — a fan's lyric video, a re-upload, an "Artist - Title (Official Video)"
 * on a VEVO or "- Topic" channel.
 *
 * Those titles carry everything but the song's name: "(Lyric Video)",
 * "[Official Music Video]", "| 4K", the artist again in front. Searched as
 * they are, nothing in the catalogue matches and the video plays. Here the
 * title is cut back to the song ([cleanTitle]), the channel to the artist
 * ([cleanArtist]), and YouTube Music is asked for songs by that name. A
 * candidate is taken when the matcher accepts it, or failing that when its
 * title is the cleaned title and it shares the artist — lengths are not
 * required to agree, since a video's intro and outro are not the song's.
 */
internal object VideoTitles {

    private const val TAG = "BitChord"

    private val found = ConcurrentHashMap<String, Song>()

    /** Bracketed notes that describe the video, not the song. "(Taylor's Version)" stays. */
    private val VIDEO_NOTE = Regex(
        """\s*[(\[【「]\s*[^)\]】」]*?(official|lyric|lyrics|letra|video|vídeo|audio|visuali[sz]er|mv|m/v|pv|hd|hq|4k|8k|60fps|live session|clip|subtitulad|sub español|sub esp|traducid|vostfr|karaoke)[^)\]】」]*[)\]】」]""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING = Regex("""\s*(\||｜|//|•)\s.*$""")
    private val LOOSE_NOTE = Regex("""\s+(official\s+(music\s+)?video|lyric\s+video|lyrics?|official\s+audio|mv|m/v)\s*$""", RegexOption.IGNORE_CASE)
    /** "-Music Clip-", "~MV~", "— Official Video": a note set off by dashes or tildes at the end. */
    private val DASHED_NOTE = Regex(
        """\s*[-–—~～]\s*(music\s*clip|video\s*clip|music\s*video|official\s+video|mv|m/v|pv|short\s+ver(sion)?\.?)\s*[-–—~～]?\s*$""",
        RegexOption.IGNORE_CASE,
    )

    /** 「Title」 / 『Title』: how a Japanese video title quotes the song's name. */
    private val QUOTED = Regex("""[「『]([^」』]+)[」』]""")

    private val CHANNEL_NOISE = Regex("""\s*(-\s*topic|vevo|official|oficial|music|tv|channel|youtube)\s*$""", RegexOption.IGNORE_CASE)

    fun cleanArtist(artist: String): String {
        var a = artist.trim()
        repeat(3) { a = a.replace(CHANNEL_NOISE, "").trim() }
        // "TaylorSwiftVEVO" leaves "TaylorSwift": split camel case back into words.
        if (' ' !in a && a.length > 3) a = a.replace(Regex("""(?<=[a-z])(?=[A-Z])"""), " ")
        return a.ifBlank { artist }
    }

    fun cleanTitle(title: String, artist: String): String {
        var t = title.replace(TRAILING, "")
        repeat(3) { t = t.replace(VIDEO_NOTE, "") }
        t = t.replace(LOOSE_NOTE, "").replace(DASHED_NOTE, "").trim()
        // "Artist - Title": drop the artist in front.
        if (" - " in t) {
            val (left, right) = t.split(" - ", limit = 2)
            if (TrackMatcher.sharesArtist(artist, left) || FileName.key(left) == FileName.key(cleanArtist(artist))) {
                t = right.trim()
            }
        }
        return t.trim().trim('-', '–', '—', ' ').ifBlank { title }
    }

    /** "浜崎あゆみ / Rule", "Artist ／ Title", "Artist - Title": the separators a video title joins its parts with. */
    private val SPLIT = Regex("""\s+[/／|｜\-–—]\s+|／|｜""")

    /**
     * The names [title] might be the song under: the cleaned title, and each
     * side of a separator in it — the artist in front is often in another
     * script than the channel's ("浜崎あゆみ / Rule" on "ayumi hamasaki"),
     * so which side is the song can't be told by comparing names.
     */
    fun titleOptions(title: String, artist: String): List<String> {
        val clean = cleanTitle(title, artist)
        // "L'Arc-en-Ciel「Blurry Eyes」-Music Clip-": the quoted name is the song.
        val quoted = QUOTED.findAll(clean).map { it.groupValues[1].trim() }.filter { it.isNotBlank() }.toList()
        val parts = clean.split(SPLIT).map { it.trim().trim('「', '」', '『', '』', '"', '\'') }.filter { it.isNotBlank() }
        return (quoted + listOf(clean) + parts.reversed()).distinctBy { FileName.key(it) }.filter { FileName.key(it).isNotEmpty() }
    }

    /** The catalogue song for [video], or null when nothing is close enough. */
    suspend fun findRelease(video: Song): Song? {
        found[video.videoId]?.let { return it }
        val artist = cleanArtist(video.byline)
        val options = titleOptions(video.title, video.byline)
        if (options.isEmpty()) return null
        for (title in options.take(3)) {
            pick(video, artist, title, options)?.let {
                found[video.videoId] = it
                return it
            }
        }
        return null
    }

    private suspend fun pick(video: Song, artist: String, title: String, options: List<String>): Song? {
        val candidates = withTimeoutOrNull(8_000L) {
            YtMusicRepository.search("$title $artist", SearchFilter.SONGS).getOrNull()
        }.orEmpty()
            .mapNotNull { r ->
                when (r) {
                    is SearchResult.Track -> r.song
                    is SearchResult.TopTrack -> r.song
                    else -> null
                }
            }
            .filterNot { it.isVideo }
        if (candidates.isEmpty()) return null
        val target = TrackMatcher.Target(title = title, artist = artist, isVideo = true)
        val keys = options.map { FileName.key(it) }.toSet()
        // A side of the title that names the artist in another script counts
        // as the artist too.
        val artists = listOf(artist, video.byline) + options.drop(1)
        val pick = TrackMatcher.best(candidates, target)
            ?: TrackMatcher.bestOfficialAudioForVideo(candidates, target)
            ?: candidates.firstOrNull { c ->
                FileName.key(c.title) in keys && artists.any { TrackMatcher.sharesArtist(it, c.artist) }
            }
            ?: return null
        TrackLog.d(TAG, "audio-first: '${video.title}' → '${pick.title}' by ${pick.artist} (cleaned title)", about = video.videoId)
        return pick
    }
}
