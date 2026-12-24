package com.music.bitchord.data.catalog

import android.content.Context
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.video.AnimeThemes
import com.music.bitchord.data.video.VideoRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * BitChord Audio: the new openings and endings of an anime, looked for on AnimeThemes when its page
 * is opened and at least a week has gone by since the last time. Nothing is looked for otherwise.
 * The page opens at once with what it has; what is found shows the next time it is opened.
 *
 * It is kept as changes of [SeriesEdits] told apart from yours, which always win: what you took off
 * or replaced never comes back, and no place that has a song is touched. Each one plays your own
 * file, else YouTube Music's song, only when it is surely that recording; without either it is
 * listed dimmed, and looked for again the next week.
 */
object SeriesNews {

    private const val TAG = "BitChord"
    private const val EVERY_MS = 7L * 24 * 60 * 60 * 1000
    /** After a check that couldn't be finished (no connection, AnimeThemes busy). */
    private const val RETRY_MS = 6L * 60 * 60 * 1000
    /** The page and its header go first. */
    private const val START_MS = 5_000L
    /** Between searches of YouTube Music. */
    private const val PAUSE_MS = 4_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("SeriesNews"))
    private val lock = Mutex()
    private val going = ConcurrentHashMap.newKeySet<String>()

    /** Something couldn't be asked: nothing is known, and the check isn't done. */
    private class Unanswered(what: String) : Exception(what)

    /** The page [page] has been opened. */
    fun visited(context: Context, page: SeriesV3.Page) {
        // A page in sagas has labels and an order of its own, made by hand.
        if (page.kind != "anime" || page.sagas.isNotEmpty()) return
        val series = "${page.kind}/${page.id}"
        val prefs = context.applicationContext.getSharedPreferences("bitchord_series_news", Context.MODE_PRIVATE)
        if (!due(System.currentTimeMillis(), prefs.getLong(series, 0L), prefs.getLong("tried $series", 0L))) return
        if (!going.add(series)) return
        scope.launch {
            try {
                delay(START_MS)
                lock.withLock {
                    prefs.edit().putLong("tried $series", System.currentTimeMillis()).apply()
                    check(page, series)
                    prefs.edit().putLong(series, System.currentTimeMillis()).apply()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "series news: ${page.title} not checked: ${e.message}")
            } finally {
                going -= series
            }
        }
    }

    /** Whether a page last checked at [done], and last tried at [tried], is to be checked. A clock put back counts as due. */
    internal fun due(now: Long, done: Long, tried: Long): Boolean = now - done !in 0 until EVERY_MS && now - tried !in 0 until RETRY_MS

    private suspend fun check(page: SeriesV3.Page, series: String) {
        SeriesEdits.refresh(force = true)
        // Every list whole: a part that can't be read would make its songs look new.
        for (s in page.sections.flatMap { listOfNotNull(it, it.endings) }.filter { it.id == SeriesEdits.OPENINGS || it.id == SeriesEdits.ENDINGS }) {
            s.files.firstOrNull { CatalogStore.json(it) == null }?.let { throw Unanswered("$it can't be read") }
        }
        val videos = ThemeVideos.all().ifEmpty { throw Unanswered("theme-videos.json can't be read") }
        val tracks = SeriesV3.themes(page).flatMap { (_, list) -> list }.filter { it.place != null }
        val listed = tracks.map { listedOf(it, videos) }

        val animes = animesOf(page, listed, videos.values)
        val decided = SeriesEdits.decided(series)
        val seasons = page.shows.map { NewThemes.Season(it.id, listOf(it.title, it.heading)) }
        val found = NewThemes.find(listed, animes, seasons, Calendar.getInstance().get(Calendar.YEAR), AnimeThemes::sameTitle)
            .filter { f ->
                // With no singer named there yet, it waits for the next time.
                f.aired.credits.isNotEmpty() && "${f.anime.slug}/${f.aired.theme.slug}" !in decided.themes &&
                    Triple(section(f.aired.ending), f.show, f.slot) !in decided.places &&
                    decided.songs.none { AnimeThemes.sameTitle(it, f.aired.theme) }
            }
        var sourced = 0
        for (f in found) {
            val song = sourceOf(f.aired)
            if (song != null) sourced++
            put(page, f, song)
        }

        // Those of other weeks still without a song: it may have come out since.
        val byRec = animes.flatMap { a -> a.themes.map { recOf(a, it) to it } }.toMap()
        var late = 0
        for (t in tracks) {
            val place = t.place ?: continue
            val aired = byRec[place.entry.optJSONObject("song")?.optString("rec")] ?: continue
            if (t.song != null) continue
            val song = sourceOf(aired) ?: continue
            SeriesEdits.sourced(page, place, songJson(aired, null, song))
            late++
        }
        TrackLog.d(TAG, "series news: ${page.title}: ${animes.size} anime on AnimeThemes, ${found.size} new (${found.joinToString { "${it.show.orEmpty()} ${it.slot}" }}), $sourced with a song, $late more found theirs")
    }

    private fun section(ending: Boolean) = if (ending) SeriesEdits.ENDINGS else SeriesEdits.OPENINGS

    private fun listedOf(t: SeriesV3.Item.Track, videos: Map<String, String>): NewThemes.Listed {
        val place = t.place!!
        val song = place.entry.optJSONObject("song")
        val own = HashSet<String>()
        song?.optJSONArray("videos")?.let { a ->
            for (i in 0 until a.length()) {
                val ref = VideoRef.decode(a.optJSONObject(i)?.optString("ref").orEmpty()) ?: continue
                if (ref.site == VideoRef.Site.ANIMETHEMES) own += AnimeThemes.videoOf(ref.id).substringAfterLast('/')
            }
        }
        if (own.isEmpty()) song?.optString("rec")?.takeIf { it.isNotBlank() }?.let { videos[ThemeVideos.keyOf(it)] }?.let(own::add)
        return NewThemes.Listed(place.show, place.slot, place.section == SeriesEdits.ENDINGS, own, song?.let(SeriesEdits::namesOf).orEmpty())
    }

    // ── Which anime the page is ────────────────────────────────────────────

    /** The page's anime on AnimeThemes, with those of the same series started lately that no other page has. */
    private suspend fun animesOf(page: SeriesV3.Page, listed: List<NewThemes.Listed>, linked: Collection<String>): List<AnimeThemes.Anime> {
        // Two videos of each anime: one of them may have another name by now.
        val mine = listed.flatMap { it.videos }.mapNotNull { v -> NewThemes.videoOf(v)?.let { it.anime to v } }.groupBy({ it.first }, { it.second })
        val known = if (mine.isNotEmpty()) {
            AnimeThemes.animeOf(mine.values.flatMap { it.distinct().takeLast(2) }) ?: throw Unanswered("AnimeThemes doesn't answer")
        } else byName(page)
        if (known.isEmpty()) return emptyList()
        val year = Calendar.getInstance().get(Calendar.YEAR)
        val lately = (AnimeThemes.seriesSince(known.values.flatten().toSet(), year - 1) ?: throw Unanswered("AnimeThemes doesn't answer")) - known.keys
        val all = AnimeThemes.animes(known.keys + lately) ?: throw Unanswered("AnimeThemes doesn't answer")
        // "Boruto" is of Naruto's series there, and has a page of its own here.
        val elsewhere = linked.mapNotNullTo(HashSet()) { v -> NewThemes.videoOf(v)?.anime } - mine.keys
        val pages = otherPages(page)
        return all.filter { a ->
            a.slug in known || (a.names.none { NewThemes.nameKey(it) in pages } &&
                a.themes.none { t -> t.videos.any { v -> NewThemes.videoOf(v)?.anime in elsewhere } })
        }
    }

    /** A page with no video linked: the anime of exactly its name, of its years when it says them. */
    private suspend fun byName(page: SeriesV3.Page): Map<String, Set<String>> {
        val names = (listOf(page.title, page.canonical, SeriesV3.latinOf(page.canonical)) + page.otherNames).mapTo(HashSet(), NewThemes::nameKey) - ""
        val found = AnimeThemes.named(SeriesV3.latinOf(page.canonical)) ?: throw Unanswered("AnimeThemes doesn't answer")
        val years = page.years?.split('–')?.mapNotNull { it.toIntOrNull() }.orEmpty()
        return found.filter { (a, _) ->
            a.names.any { NewThemes.nameKey(it) in names } && (years.isEmpty() || a.year == null || a.year in years.first()..years.last())
        }.associate { (a, series) -> a.slug to series }
    }

    private suspend fun otherPages(page: SeriesV3.Page): Set<String> {
        val items = CatalogStore.json("anime-index.json")?.optJSONArray("items") ?: throw Unanswered("anime-index.json can't be read")
        return ((0 until items.length()).mapNotNull { items.optJSONObject(it) } + SeriesEdits.created("anime"))
            .filter { it.optString("id") != page.id }
            .flatMap { o -> SeriesEdits.namesOf(o).flatMap { listOf(it, SeriesV3.latinOf(it)) } }
            .mapTo(HashSet(), NewThemes::nameKey) - ""
    }

    // ── What it plays ──────────────────────────────────────────────────────

    /** The full recording of [aired], as the catalog writes a song: your file, else YouTube Music's; null when neither is sure. */
    private suspend fun sourceOf(aired: AnimeThemes.Aired): JSONObject? {
        val credits = aired.credits.ifEmpty { return null }
        val theme = aired.theme
        val titles = listOfNotNull(theme.title, theme.titleNative).distinct()
        val artists = credits.flatMap { listOfNotNull(it.name, it.native) }.distinct()
        fun fits(s: Song): Boolean = AnimeThemes.sameTitle(s, theme) && AnimeThemes.sameArtist(s, theme) &&
            !TrackMatcher.isPlaceholderArtist(s.artist) && whole(s, theme)

        val files = titles.flatMap { t -> artists.flatMap { a -> OwnFileMatcher.matches(t, a, null) } }.distinctBy { it.videoId }.filter { whole(it, theme) }
        oneRecording(files)?.let { file -> SeriesEdits.songJson(file, sameRecording = true)?.let { return it } }
        // Yours, but more than one recording of it: which one isn't for the app to say.
        if (files.isNotEmpty()) return null

        // The song AnimeThemes itself links, when it is the whole one.
        aired.youTubeId?.let { id ->
            YtMusicRepository.trackLinks(id).getOrNull()?.takeIf { fits(it) && !it.isVideo }
                ?.let { SeriesEdits.songJson(it, sameRecording = true) }?.let { return it }
        }
        val songs = ArrayList<Song>()
        for (q in listOfNotNull("${theme.titleNative ?: theme.title} ${credits.first().native ?: credits.first().name}", "${theme.title} ${credits.first().name}").distinct()) {
            delay(PAUSE_MS)
            val rows = YtMusicRepository.search(q, SearchFilter.SONGS).getOrElse { throw Unanswered("YouTube Music doesn't answer") }
            songs += rows.mapNotNull { r -> (r as? SearchResult.Track)?.song ?: (r as? SearchResult.TopTrack)?.song }
                .filter { LocalLikes.isYouTubeId(it.videoId) && !it.isVideo && fits(it) }
            if (songs.isNotEmpty()) break
        }
        return oneRecording(songs)?.let { SeriesEdits.songJson(it, sameRecording = true) }
    }

    /** The shortest a whole song is taken to be: a TV cut lasts a minute and a half. */
    private const val WHOLE_SEC = 120

    /** Whether [s] is the song itself: no TV cut, live, cover, karaoke, dub or other version. */
    private fun whole(s: Song, theme: AnimeThemes.Theme): Boolean =
        OwnFileMatcher.kindsOf(s.title, s.albumName).isEmpty() && !TrackMatcher.isKaraokeLike(s.title, s.albumName) &&
            OwnFileMatcher.dubTags(s.title, s.albumName).isEmpty() &&
            (OwnFileMatcher.versionLabel(s.title) == null || OwnFileMatcher.versionLabel(theme.title) != null) &&
            (secondsOf(s) ?: 0) >= WHOLE_SEC

    private fun secondsOf(s: Song): Int? = TrackMatcher.secondsOf(s.durationText)

    /** The first of [songs] when they are all one recording, on whatever releases; null when they aren't. */
    private fun oneRecording(songs: List<Song>): Song? {
        val first = songs.firstOrNull() ?: return null
        val seconds = secondsOf(first) ?: return null
        return first.takeIf { songs.all { s -> secondsOf(s)?.let { abs(it - seconds) <= SAME_SEC } == true } }
    }

    private const val SAME_SEC = 4

    // ── As the catalog writes it ───────────────────────────────────────────

    private fun recOf(anime: AnimeThemes.Anime, aired: AnimeThemes.Aired) = recOf(anime.slug, aired.theme.slug)

    /** What a theme without a song goes by, as the Mac writes it (SERIES_PAGES_SPEC.md §8.2): "none:" says it is no recording. */
    internal fun recOf(anime: String, theme: String): String =
        "none:" + java.security.MessageDigest.getInstance("SHA-1").digest("animethemes|$anime|$theme".toByteArray())
            .joinToString("") { "%02x".format(it) }.take(12)

    /** [aired] as a song of the catalog; [source]: what it plays, null when it has nothing ([rec] names it then). */
    private fun songJson(aired: AnimeThemes.Aired, rec: String?, source: JSONObject?): JSONObject {
        val o = source ?: JSONObject().put("rec", rec).put("play", JSONObject.NULL)
        val theme = aired.theme
        val native = theme.titleNative?.takeIf { it != theme.title }
        o.put("names", JSONObject().put("canonical", named(theme.title, native)).put("romaji", JSONArray(listOf(theme.title))).also { n -> native?.let { n.put("jp", it) } })
        o.put("artists", JSONArray(aired.credits.map { c ->
            val jp = c.native?.takeIf { it != c.name }
            JSONObject().put("name", named(c.name, jp)).put("romaji", c.name).also { a ->
                jp?.let { a.put("jp", it) }
                c.character?.let { a.put("character", it) }
            }
        }))
        val video = VideoRef(VideoRef.Site.ANIMETHEMES, AnimeThemes.encode(theme))
        o.put("videos", JSONArray().put(JSONObject().put("ref", video.encode()).put("res", theme.resolution).put("source", "animethemes")))
        return o
    }

    /** "Uta (歌)", as the catalog writes a name with its Japanese one. */
    private fun named(latin: String, native: String?) = if (native != null && OwnFileMatcher.hasCjk(native)) "$latin ($native)" else latin

    private fun put(page: SeriesV3.Page, f: NewThemes.Found, source: JSONObject?) {
        val theme = f.aired.theme
        val entry = JSONObject().put("slot", f.slot).put("no", ThemeEdits.numberOf(f.slot))
        f.show?.let { entry.put("show", it) }
        f.aired.episodes?.let { entry.put("episodes", it) }
        entry.put("song", songJson(f.aired, recOf(f.anime, f.aired), source))
        val from = JSONObject().put("site", "animethemes").put("anime", f.anime.slug).put("theme", theme.slug).put("video", theme.video.substringAfterLast('/'))
        val season = f.season?.let { a ->
            val names = JSONObject().put("canonical", named(a.romaji, a.native))
            a.english?.let { names.put("en", it) }
            a.native?.let { names.put("jp", it) }
            JSONObject().put("id", f.show).put("names", names).also { o -> a.year?.let { o.put("years", JSONArray(listOf(it, it))) } }
        }
        SeriesEdits.found(page, section(f.aired.ending), entry, from, season)
    }
}
