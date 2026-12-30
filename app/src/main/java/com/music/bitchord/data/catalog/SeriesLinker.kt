package com.music.bitchord.data.catalog

import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.cleanup.Gemini
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.RecordingIdentity
import com.music.bitchord.data.video.AnimeThemes
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * BitChord Audio: «Vincular con su serie» — which opening or ending a song is, proposed.
 *
 * What is known comes first: the catalog and the library's links ([SongSeries]), the page's own
 * lists, AnimeThemes. The assistant is asked only when those don't tell, and only what it answers
 * that exists here counts. Nothing is kept until you say so: each answer is a line of
 * [SeriesEdits], which the Mac applies each time it makes the catalog.
 */
object SeriesLinker {
    private const val TAG = "BitChord"
    /** As sure as [com.music.bitchord.data.cleanup.FilingAssistant] asks of it. */
    private const val SURE = 0.7

    enum class From { CATALOG, THEMES, AI }

    /** Where a song goes, as something says it: [slot] ("OP1") null when only the series is known. */
    data class Guess(val series: String, val slot: String?, val seasonName: String?, val from: From, val reason: String? = null, val sure: Boolean = true, val show: String? = null)

    /** What is at the place proposed. */
    enum class There { NOTHING, ITSELF, SAME, VERSION, OTHER }

    class Proposal(
        val page: SeriesV3.Page,
        val ending: Boolean,
        val show: String?,
        val slot: String,
        val from: From,
        val reason: String?,
        /** False when the season or the song itself is a guess: said so. */
        val sure: Boolean,
        val there: There,
        /** The song there now. */
        val track: SeriesV3.Item.Track?,
        /** The one it is of the [track]'s versions; null when it is the song itself. */
        val asVersion: String? = null,
    )

    enum class State { LOOKING, PROPOSED, NOT_FOUND, NO_AI, DONE }

    class Session(
        val song: Song,
        val json: JSONObject,
        val state: State = State.LOOKING,
        val proposals: List<Proposal> = emptyList(),
        /** The series, when that is all that is known. */
        val series: String? = null,
        /** What the assistant said it is, when it can't be put on a page from here. */
        val note: String? = null,
        val done: Proposal? = null,
    ) {
        fun with(state: State = this.state, proposals: List<Proposal> = this.proposals, series: String? = this.series, note: String? = this.note, done: Proposal? = this.done) =
            Session(song, json, state, proposals, series, note, done)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("SeriesLinker"))
    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session
    private var job: Job? = null
    /** The two whose heart became one by the last «Vincular»: only that is parted again by [undo]. */
    @Volatile private var tied: Pair<String, String>? = null

    /** [song], which the catalog would write as [json]. */
    fun start(song: Song, json: JSONObject) {
        job?.cancel()
        tied = null
        val s = Session(song, json)
        _session.value = s
        job = scope.launch {
            val out = try {
                look(s)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "series link: '${song.title}' not looked up: ${e.message}")
                s.with(State.NOT_FOUND)
            }
            TrackLog.d(TAG, "series link: '${song.title}' · '${song.artist}' → ${out.state} ${out.proposals.joinToString { "${it.page.id} ${it.show.orEmpty()} ${it.slot} (${it.from}, ${it.there})" }}")
            _session.value = out
        }
    }

    fun close() {
        job?.cancel()
        _session.value = null
        Gemini.activity(null)
    }

    // ── Where it goes ──────────────────────────────────────────────────────

    private class Listed(val page: SeriesV3.Page, val tracks: List<SeriesV3.Item.Track>)

    private suspend fun look(s: Session): Session {
        SeriesEdits.refresh()
        val pages = HashMap<String, Listed?>()
        suspend fun page(series: String): Listed? = pages.getOrPut(series) {
            SeriesV3.page(series.substringBefore('/'), series.substringAfter('/'))?.let { p -> Listed(p, SeriesV3.themes(p).flatMap { it.second }.filter { it.place != null }) }
        }

        val known = SongSeries.of(s.song)
        val series = known?.page?.removePrefix(SeriesCatalog.PREFIX)
        val here = series?.let { page(it) }
        // On its page by name already: that is its place, whoever numbered it.
        if (here != null) onPage(s, here, From.CATALOG, null).takeIf { it.isNotEmpty() }?.let { return s.with(State.PROPOSED, it, series) }

        val guesses = ArrayList<Guess>()
        runCatching { AnimeThemes.bestFor(s.song) }.getOrNull()?.let { theme ->
            val its = pageNamed(theme.anime) ?: series
            if (its != null) guesses += Guess(its, slotOf(theme.slug), theme.anime, From.THEMES, theme.label)
        }
        propose(s, guesses, ::page).takeIf { it.any(Proposal::sure) }?.let { return s.with(State.PROPOSED, it, series) }

        if (!Gemini.ready) {
            val some = propose(s, guesses, ::page)
            return if (some.isNotEmpty()) s.with(State.PROPOSED, some, series) else s.with(State.NO_AI, series = series)
        }
        val said = ask(s.song, here?.page)
        guesses += said.guesses
        val all = propose(s, guesses, ::page)
        return if (all.isNotEmpty()) s.with(State.PROPOSED, all, series, said.note) else s.with(State.NOT_FOUND, series = series ?: guesses.firstOrNull()?.series, note = said.note)
    }

    /** The song's place on [listed] when the page has it by name: itself, a copy or another version of it. */
    private fun onPage(s: Session, listed: Listed, from: From, reason: String?): List<Proposal> {
        val found = listed.tracks.mapNotNull { t ->
            val (there, version) = thereOf(s, t)
            t.takeIf { there != There.OTHER }?.let { at(listed.page, it, from, reason, there, version) }
        }
        // What it is comes before what it resembles.
        val best = found.minOfOrNull { it.there.ordinal } ?: return emptyList()
        return found.filter { it.there.ordinal == best }.take(MOST)
    }

    private fun at(page: SeriesV3.Page, t: SeriesV3.Item.Track, from: From, reason: String?, there: There, version: String?): Proposal? {
        val slot = t.slot ?: return null
        val ending = t.place?.section == SeriesEdits.ENDINGS || ThemeEdits.kindOf(slot).startsWith("ED")
        return Proposal(page, ending, t.place?.show, slot, from, reason, true, there, t, version)
    }

    private suspend fun propose(s: Session, guesses: List<Guess>, page: suspend (String) -> Listed?): List<Proposal> {
        val out = ArrayList<Proposal>()
        for (g in guesses) {
            val listed = page(g.series) ?: continue
            val named = onPage(s, listed, g.from, g.reason)
            if (named.isNotEmpty()) { out += named; continue }
            val slot = g.slot ?: continue
            val ending = slot.startsWith("ED")
            val seasons = listed.page.shows.map { Season(it.id, listOfNotNull(it.title, it.heading)) }
            val (season, certain) = season(g.seasonName, seasons)
            // A page with one season may not name it in its songs, nor one that had none its first.
            val shows = listed.tracks.map { it.place?.show }
            val show = if (seasons.size <= 1) (if (shows.isEmpty()) season else shows.last()) else season.takeIf { it != listed.page.firstShow || null !in shows }
            val there = listed.tracks.firstOrNull { t ->
                t.place?.show == show && numbered(t.slot) == slot && (t.place?.section == SeriesEdits.ENDINGS || ThemeEdits.kindOf(t.slot).startsWith("ED")) == ending
            }
            out += Proposal(listed.page, ending, show, there?.slot ?: slot, g.from, g.reason, g.sure && certain && listed.page.sagas.isEmpty(), if (there == null) There.NOTHING else There.OTHER, there)
        }
        return out.distinctBy { listOf(it.page.id, it.show, it.slot) }.sortedByDescending { it.sure }.take(MOST)
    }

    private const val MOST = 3

    internal class Season(val id: String, val names: List<String>)

    /** The season called [name], and whether that is sure; a page with none, or just one, needs no choosing. */
    internal fun season(name: String?, seasons: List<Season>): Pair<String?, Boolean> {
        if (seasons.isEmpty()) return null to true
        if (seasons.size == 1) return seasons[0].id to true
        val key = name?.let(NewThemes::nameKey)?.takeIf { it.isNotEmpty() }
        val hit = seasons.filter { s -> key != null && s.names.any { NewThemes.nameKey(it) == key } }
        return if (hit.size == 1) hit[0].id to true else (hit.firstOrNull() ?: seasons[0]).id to false
    }

    /** "OP2v2", "OP", "op02" → "OP2", "OP1", "OP2"; null for what is neither an opening nor an ending. */
    internal fun slotOf(label: String?): String? = SLOT.find(label.orEmpty().trim())?.let { m ->
        m.groupValues[1].uppercase() + (m.groupValues[2].toIntOrNull() ?: 1)
    }

    private fun numbered(slot: String?): String? = slotOf(slot)
    private val SLOT = Regex("^(OP|ED)\\s*0*(\\d{0,3})(?![A-Za-z]*-[A-Za-z])", RegexOption.IGNORE_CASE)

    /** The page whose name is exactly [name] ("anime/yawara"); null when there is none, or more than one. */
    private suspend fun pageNamed(name: String): String? {
        val hits = CatalogSearch.search(name).filter { it.kind != "artists" && it.rank <= 1 }.map { "${it.kind}/${it.id}" }.distinct()
        return hits.singleOrNull() ?: hits.filter { it.startsWith("anime/") }.singleOrNull()
    }

    // ── What it is to the song there ───────────────────────────────────────

    private fun thereOf(s: Session, t: SeriesV3.Item.Track): Pair<There, String?> {
        val entry = t.place?.entry ?: return There.OTHER to null
        val song = entry.optJSONObject("song") ?: return There.OTHER to null
        val rec = s.json.optString("rec")
        val id = s.song.videoId
        val youTube = s.json.optJSONObject("ytm")?.optString("videoId")?.takeIf { it.isNotBlank() }
        val ids = SeriesLinks.otherIds(song) + song.optJSONObject("ytm")?.optString("videoId").orEmpty()
        if (song.optString("rec") == rec || t.song?.videoId == id || youTube != null && youTube in ids) return There.ITSELF to null
        SeriesLinks.versionsOf(entry).firstOrNull { it.optString("rec") == rec }?.let { return There.ITSELF to rec }

        val other = t.song
        if (other != null && NotSame.blocked(id, other.videoId)) return (if (SeriesLinks.tie(copyOf(s.song), copyOf(t)) == SeriesLinks.Tie.OTHER) There.OTHER else There.VERSION) to null
        // Tied by the library's links, and not another version all the same.
        val linked = other != null && LibraryLinks.recFor(id)?.id?.let { it == LibraryLinks.recFor(other.videoId)?.id } == true && LibraryLinks.libraryFileFor(id, s.song) != null
        if (linked) return There.SAME to null
        return when (SeriesLinks.tie(copyOf(s.song), copyOf(t))) {
            SeriesLinks.Tie.SAME -> There.SAME
            SeriesLinks.Tie.VERSION -> There.VERSION
            SeriesLinks.Tie.OTHER -> There.OTHER
        } to null
    }

    /** A file of yours goes by its own details, not by those of the list it was opened from. */
    private fun copyOf(song: Song): SeriesLinks.Copy = RecordingIdentity.of(song).let { r ->
        SeriesLinks.Copy(listOf(r.title, song.title).filter { it.isNotBlank() }.distinct().ifEmpty { listOf("") }, r.artist.ifBlank { song.artist }, r.albumName, RecordingIdentity.secondsOf(r.durationText))
    }

    private fun copyOf(t: SeriesV3.Item.Track): SeriesLinks.Copy {
        val song = t.place?.entry?.optJSONObject("song")
        val names = song?.let(SeriesEdits::namesOf).orEmpty()
        val artist = song?.optJSONArray("artists")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name") }.joinToString(", ") }
        return SeriesLinks.Copy(
            (names + t.title).filter { it.isNotBlank() }.distinct().ifEmpty { listOf("") }, artist ?: t.subtitle.substringBefore(" · "),
            t.release?.title ?: t.song?.albumName,
            song?.optDouble("seconds", 0.0)?.takeIf { it > 0 }?.toInt() ?: RecordingIdentity.secondsOf(t.song?.durationText),
        )
    }

    // ── The assistant ──────────────────────────────────────────────────────

    private class Said(val guesses: List<Guess>, val note: String?)

    private suspend fun ask(song: Song, page: SeriesV3.Page?): Said {
        val listed = titles()
        val o = Gemini.ask(
            """
Which anime or video game is this song the opening or ending of? Search the web (AnimeThemes, Wikipedia, VGMdb, anime wikis). Be sceptical: only say what a source confirms.
title: "${song.title}"
artist: "${song.artist}"
album: "${song.albumName ?: "?"}"
length: ${song.durationText ?: "?"}
${page?.let { p -> "It belongs to \"${p.canonical}\"${if (p.shows.size > 1) ", whose seasons are: ${p.shows.joinToString(" | ") { it.title }}" else ""}." } ?: "Series in the library, one per line:\n${listed.keys.joinToString("\n")}"}
The song may be a cover, a live or a short version: say what the original song was used for.
Answer ONLY a JSON object with every use you can confirm, the main one first:
{"uses": [{"series": "${if (page != null) "the series" else "exactly as written in the list, or its usual name when it isn't there"}", "season": "the season's title, or null", "type": "opening" | "ending" | "insert" | "movie" | "theme" | "other", "number": its number among the openings or endings of that season or null, "confidence": 0.0-1.0, "reason": "one short sentence in Spanish"}]}
An empty list when it was used in none.
""".trim(),
            null, null,
        ) ?: return Said(emptyList(), null)
        TrackLog.d(TAG, "series link: the assistant says ${o.toString().take(300)}")
        return said(o, page?.let { "${it.kind}/${it.id}" }) { name -> listed[name] ?: pageNamed(name) }
    }

    /** What the answer [o] says that can be used: only pages that exist ([find]), and only openings and endings. */
    private suspend fun said(o: JSONObject, series: String?, find: suspend (String) -> String?): Said {
        val guesses = ArrayList<Guess>()
        var note: String? = null
        val uses = o.optJSONArray("uses") ?: return Said(guesses, null)
        for (i in 0 until uses.length()) {
            val u = uses.optJSONObject(i) ?: continue
            fun text(k: String) = u.optString(k).takeIf { it.isNotBlank() && it != "null" }
            val reason = text("reason")
            val slot = slotFrom(u.optString("type"), u.optInt("number", 0))
            val name = text("series")
            val at = series ?: name?.let { find(it) }
            if (at == null || slot == null) { if (note == null) note = listOfNotNull(name, reason).joinToString(": ").takeIf { it.isNotEmpty() }; if (at == null) continue }
            guesses += Guess(at, slot, text("season") ?: name, From.AI, reason, sure = u.optDouble("confidence", 0.0) >= SURE && u.optInt("number", 0) > 0)
        }
        return Said(guesses, note)
    }

    internal fun slotFrom(type: String?, number: Int): String? = when (type?.lowercase()) {
        "opening" -> "OP"
        "ending" -> "ED"
        else -> null
    }?.let { it + number.coerceIn(1, 999) }

    /** The series and games there are pages of, by name. */
    private suspend fun titles(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (kind in listOf("anime", "games")) {
            val items = CatalogStore.json("$kind-index.json")?.optJSONArray("items")
            val all = (0 until (items?.length() ?: 0)).mapNotNull { items?.optJSONObject(it) } + SeriesEdits.created(kind)
            for (o in all) {
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
                val name = o.optJSONObject("names")?.optString("canonical")?.takeIf { it.isNotBlank() } ?: continue
                out.putIfAbsent(SeriesV3.latinOf(name), "$kind/$id")
            }
        }
        return out
    }

    // ── What you say ───────────────────────────────────────────────────────

    /** The song put in the free place of [p], or beside the one there. */
    fun add(p: Proposal) = keep(p) { s ->
        SeriesEdits.add(p.page, SeriesEdits.sectionFor(p.page, p.ending), p.show, p.slot, null, s.json)
    }

    fun replace(p: Proposal) = keep(p) { s -> p.track?.place?.let { SeriesEdits.replace(p.page, it, s.json) } }

    /** The song and the one there are one recording. Returns what they are both known by. */
    fun link(p: Proposal, then: (copies: Set<String>, best: Song) -> Unit) = keep(p) { s ->
        val place = p.track?.place ?: return@keep
        SeriesEdits.link(p.page, place, s.json)
        val other = p.track.song ?: return@keep
        // One heart for both, as any other copy: "No es la misma canción" parts them.
        if (other.videoId !in LocalLikes.sameAs(s.song.videoId)) {
            if (LocalLikes.isYouTubeId(other.videoId)) LocalLikes.link(s.song, other) else if (LocalLikes.isYouTubeId(s.song.videoId)) LocalLikes.link(other, s.song)
            tied = s.song.videoId to other.videoId
        }
        val copies = LocalLikes.sameAs(s.song.videoId) + LocalLikes.sameAs(other.videoId) + s.song.videoId + other.videoId
        then(copies, listOf(other, s.song).firstOrNull { WebDavConfig.isWebDavId(it.videoId) } ?: other)
    }

    /** The song is another version of the one there, with its own recording. */
    fun version(p: Proposal) = keep(p) { s ->
        val t = p.track ?: return@keep
        t.place?.let { SeriesEdits.addVersion(p.page, it, s.json, SeriesLinks.versionOf(copyOf(s.song), copyOf(t))) }
    }

    /** What is there taken off the list: the song itself, or it as a version. Its file stays. */
    fun remove(p: Proposal) = keep(p) { _ ->
        val place = p.track?.place ?: return@keep
        if (p.asVersion != null) SeriesEdits.removeVersion(p.page, place, p.asVersion) else SeriesEdits.remove(p.page, place)
    }

    /** The change just made taken back, with the heart the two shared by it. */
    fun undo() {
        val s = _session.value ?: return
        val p = s.done ?: return
        scope.launch {
            SeriesEdits.undo(p.page)
            tied?.let { (a, b) -> LocalLikes.unlink(a, b) }
            tied = null
            SongSeries.forget(s.song.videoId)
            withContext(Dispatchers.Main) { close() }
        }
    }

    private fun keep(p: Proposal, change: suspend (Session) -> Unit) {
        val s = _session.value ?: return
        // Once: what is on screen after the first tap isn't a proposal any more.
        if (s.state != State.PROPOSED || !_session.compareAndSet(s, s.with(State.LOOKING))) return
        scope.launch {
            val ok = runCatching { change(s) }.onFailure { TrackLog.w(TAG, "series link: '${s.song.title}' not kept: ${it.message}") }.isSuccess
            SongSeries.forget(s.song.videoId)
            // Closed meanwhile: the change stays, and the page's editor can take it back.
            if (_session.value?.song === s.song) _session.value = if (ok) s.with(State.DONE, done = p) else s
        }
    }
}
