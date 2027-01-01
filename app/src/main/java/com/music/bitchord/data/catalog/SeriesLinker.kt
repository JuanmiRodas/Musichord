package com.music.bitchord.data.catalog

import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesEdits.Use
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
 * BitChord Audio: «Vincular con su serie» — which opening, ending, insert song, main theme or
 * film's song a song is, proposed.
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
    data class Guess(
        val series: String, val slot: String?, val seasonName: String?, val from: From, val reason: String? = null, val sure: Boolean = true,
        /** For an insert song or a main theme [slot] is only its kind ("IN"): it gets the next number. */
        val use: Use = if (slot?.startsWith("ED") == true) Use.ENDING else Use.OPENING,
        /** The film, when it is a film's. */
        val movie: String? = null,
        /** Which of the series' films that is, in the order they came out. */
        val movieNumber: Int? = null,
    )

    /** What is at the place proposed. LISTED: the song itself, in a list the app can't change (an album's insert songs). */
    enum class There { NOTHING, ITSELF, LISTED, SAME, VERSION, OTHER }

    class Proposal(
        val page: SeriesV3.Page,
        val use: Use,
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
        /** For a film's song: one of the same film. */
        val beside: SeriesEdits.Place? = null,
    ) {
        val movie: String? get() = beside?.entry?.let { movieNames(it).firstOrNull() ?: it.optString("slot") }
    }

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
        /** After «Vincular»: the two files of Biblioteca the recording has, one of which can be put away. */
        val twins: Twins? = null,
        /** How many changes [undo] takes back. */
        val changes: Int = 1,
    ) {
        fun with(state: State = this.state, proposals: List<Proposal> = this.proposals, series: String? = this.series, note: String? = this.note, done: Proposal? = this.done, twins: Twins? = this.twins, changes: Int = this.changes) =
            Session(song, json, state, proposals, series, note, done, twins, changes)
    }

    /** Two files of one recording: [songs] as the catalog writes each, the one that seems better first. */
    class Twins(val place: SeriesEdits.Place, val songs: List<JSONObject>) {
        fun pathOf(i: Int): String = SeriesLinks.fileOf(songs[i]).orEmpty()
        fun kbpsOf(i: Int): Int? = kbps(songs[i])
    }

    private fun kbps(song: JSONObject): Int? {
        song.optJSONObject("library")?.optInt("kbps", 0)?.takeIf { it > 0 }?.let { return it }
        val seconds = song.optDouble("seconds", 0.0).takeIf { it > 0 } ?: return null
        val url = SeriesLinks.fileOf(song)?.let(SeriesCatalog::songUrl) ?: return null
        return com.music.bitchord.data.webdav.WebDavRepository.sizeOf(url)?.let { (it * 8 / 1000 / seconds).toInt() }
    }

    /** The better of [a] (the one there) and [b] first: no FLAC is kept, and then the higher bitrate. */
    private fun twins(place: SeriesEdits.Place, a: JSONObject?, b: JSONObject): Twins? {
        val x = SeriesLinks.fileOf(a) ?: return null
        val y = SeriesLinks.fileOf(b) ?: return null
        if (x == y) return null
        return Twins(place, listOf(a!!, b).sortedWith(compareBy<JSONObject> { SeriesLinks.fileOf(it)!!.endsWith(".flac", true) || it.optJSONObject("library")?.optBoolean("lossless") == true }.thenByDescending { kbps(it) ?: 0 }))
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

    /** [loose]: the songs of those lists with no place of their own. */
    private class Listed(val page: SeriesV3.Page, val tracks: List<SeriesV3.Item.Track>, val loose: List<SeriesV3.Item.Track>)

    private suspend fun look(s: Session): Session {
        SeriesEdits.refresh()
        val pages = HashMap<String, Listed?>()
        suspend fun page(series: String): Listed? = pages.getOrPut(series) {
            SeriesV3.page(series.substringBefore('/'), series.substringAfter('/'))?.let { p ->
                val (placed, loose) = SeriesV3.placed(p).flatMap { it.second }.partition { it.place != null }
                Listed(p, placed, loose)
            }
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
        val use = SeriesEdits.useOf(t.place?.section, slot)
        val label = t.place?.entry?.takeIf { use == Use.MOVIE }?.let(SeriesEdits::roleOf) ?: slot
        return Proposal(page, use, t.place?.show, label, from, reason, true, there, t, version, t.place.takeIf { use == Use.MOVIE })
    }

    private suspend fun propose(s: Session, guesses: List<Guess>, page: suspend (String) -> Listed?): List<Proposal> {
        val out = ArrayList<Proposal>()
        for (g in guesses) {
            val listed = page(g.series) ?: continue
            val named = onPage(s, listed, g.from, g.reason)
            if (named.isNotEmpty()) { out += named; continue }
            val slot = g.slot ?: continue
            // A film's theme, said to be so or named as the film is on AnimeThemes.
            val film = film(g, listed)
            if (film != null) {
                val (beside, certain) = film
                val there = listed.tracks.firstOrNull { t -> t.place?.let { filmOf(it) == filmOf(beside) && slotOfFilm(SeriesEdits.roleOf(it.entry)) == slotOfFilm(slot) } == true }
                out += Proposal(listed.page, Use.MOVIE, beside.show, there?.place?.entry?.let(SeriesEdits::roleOf) ?: slotOfFilm(slot), g.from, g.reason, g.sure && certain, if (there == null) There.NOTHING else There.OTHER, there, beside = beside)
                continue
            }
            if (g.use == Use.MOVIE) continue
            val seasons = listed.page.shows.map { Season(it.id, listOfNotNull(it.title, it.heading)) }
            val (season, certain) = season(g.seasonName, seasons)
            // A page with one season may not name it in its songs, nor one that had none its first.
            val shows = listed.tracks.map { it.place?.show }
            val show = if (seasons.size <= 1) (if (shows.isEmpty()) season else shows.last()) else season.takeIf { it != listed.page.firstShow || null !in shows }
            if (g.use == Use.INSERT || g.use == Use.THEME) {
                val loose = listed.loose.firstOrNull { isItself(s, it) }
                val next = slot + ThemeEdits.nextNumber(slot, listed.tracks.filter { it.place?.show == show }.map { it.slot })
                out += Proposal(listed.page, g.use, show, if (loose != null) "" else next, g.from, g.reason, g.sure && certain, if (loose != null) There.LISTED else There.NOTHING, loose)
                continue
            }
            val there = listed.tracks.firstOrNull { t ->
                t.place?.show == show && numbered(t.slot) == slot && SeriesEdits.useOf(t.place?.section, t.slot) == g.use
            }
            out += Proposal(listed.page, g.use, show, there?.slot ?: slot, g.from, g.reason, g.sure && certain && listed.page.sagas.isEmpty(), if (there == null) There.NOTHING else There.OTHER, there)
        }
        return out.distinctBy { listOf(it.page.id, it.use, it.show, it.slot, it.movie) }.sortedByDescending { it.sure }.take(MOST)
    }

    private const val MOST = 3

    // ── A film's songs ─────────────────────────────────────────────────────

    /** Every name [entry] gives its film: most give none, only its number ("Movie 1"). */
    internal fun movieNames(entry: JSONObject): List<String> {
        val named = entry.optJSONObject("movie")?.optJSONObject("names")?.let { SeriesEdits.namesOf(JSONObject().put("names", it)) }.orEmpty()
        val show = entry.optString("show").takeIf { it.isNotBlank() && it != "null" && !SeriesEdits.numberedFilm(entry) }
        return (named + listOfNotNull(show)).distinct()
    }

    /** What tells a film's songs from another's; null for one that doesn't say its film. */
    private fun filmOf(p: SeriesEdits.Place): String? = when {
        p.section != SeriesEdits.MOVIES -> null
        SeriesEdits.numberedFilm(p.entry) -> "${p.show.orEmpty()}/${ThemeEdits.numberOf(p.slot)}"
        else -> movieNames(p.entry).firstOrNull()
    }

    /** A song of the film [g] speaks of, and whether that is sure; null when the page has none by that name, or can't tell. */
    private fun film(g: Guess, listed: Listed): Pair<SeriesEdits.Place, Boolean>? {
        val name = g.movie ?: g.seasonName ?: return null
        // A season of the page isn't a film, though some songs of its films say it.
        val seasons = listed.page.shows.mapTo(HashSet()) { it.id }
        val films = listed.tracks.mapNotNull { it.place }.filter { filmOf(it) != null && (it.show !in seasons || SeriesEdits.numberedFilm(it.entry)) }.distinctBy(::filmOf)
        film(name, films.map { movieNames(it.entry) }, loosely = g.movie != null)?.let { return films[it.first] to it.second }
        // Known by its number alone: which film that is, is for you to check.
        val number = g.movieNumber ?: return null
        return films.singleOrNull { SeriesEdits.numberedFilm(it.entry) && ThemeEdits.numberOf(it.slot) == number }?.let { it to false }
    }

    /** Which of [films] (the names of each) is called [name]; [loosely]: also when one name is within the other. */
    internal fun film(name: String, films: List<List<String>>, loosely: Boolean): Pair<Int, Boolean>? {
        val key = NewThemes.nameKey(name).takeIf { it.isNotEmpty() } ?: return null
        val keys = films.map { f -> f.map(NewThemes::nameKey).filter { it.isNotEmpty() } }
        keys.indices.singleOrNull { key in keys[it] }?.let { return it to true }
        if (!loosely) return null
        return keys.indices.singleOrNull { i -> keys[i].any { minOf(it.length, key.length) >= 6 && (it in key || key in it) } }?.let { it to false }
    }

    /** "ED1" → "Ending": a film's songs are named, not numbered. */
    internal fun slotOfFilm(slot: String?): String = when (val kind = ThemeEdits.kindOf(slot)) {
        "OP" -> "Opening"
        "ED" -> "Ending"
        "IN" -> "Insert"
        "MAIN" -> "Theme"
        else -> kind.lowercase().replaceFirstChar { it.uppercase() }
    }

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

    /** The page of the series called [name], as a song's series; null when none is surely it. */
    internal suspend fun pageOf(name: String): SongSeries.Tag? = (titles()[name] ?: pageNamed(name))?.let(SongSeries::page)

    // ── What it is to the song there ───────────────────────────────────────

    /** [t], in a list with no places, is the session's song: the same file or YouTube Music song, or by all its details. */
    private fun isItself(s: Session, t: SeriesV3.Item.Track): Boolean =
        t.key == s.json.optString("rec") || t.song?.videoId == s.song.videoId || SeriesLinks.tie(copyOf(s.song), copyOf(t)) == SeriesLinks.Tie.SAME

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
Which anime or video game was this song made for or used in, and as what: opening, ending, insert song, main theme, or a film's song? Search the web (AnimeThemes, Wikipedia, VGMdb, anime wikis). Be sceptical: only say what a source confirms.
title: "${song.title}"
artist: "${song.artist}"
album: "${song.albumName ?: "?"}"
length: ${song.durationText ?: "?"}
${page?.let { p -> "It belongs to \"${p.canonical}\"${if (p.shows.size > 1) ", whose seasons are: ${p.shows.joinToString(" | ") { it.title }}" else ""}." } ?: "Series in the library, one per line:\n${listed.keys.joinToString("\n")}"}
The song may be a cover, a live or a short version: say what the original song was used for.
Answer ONLY a JSON object with every use you can confirm, the main one first:
{"uses": [{"series": "${if (page != null) "the series" else "exactly as written in the list, or its usual name when it isn't there"}", "season": "the season's title, or null", "movie": "the film's title when it is a film's song, else null", "movieNumber": which of the series' films it is by release order (1, 2…) or null, "type": "opening" | "ending" | "insert" | "theme" | "other", "number": its number among the openings or endings of that season or null, "confidence": 0.0-1.0, "reason": "one short sentence in Spanish"}]}
An empty list when it was used in none.
""".trim(),
            null, null,
        ) ?: return Said(emptyList(), null)
        TrackLog.d(TAG, "series link: the assistant says ${o.toString().take(300)}")
        return said(o, page?.let { "${it.kind}/${it.id}" }) { name -> listed[name] ?: pageNamed(name) }
    }

    /** What the answer [o] says that can be used: only pages that exist ([find]), and only the places a song has on them. */
    private suspend fun said(o: JSONObject, series: String?, find: suspend (String) -> String?): Said {
        val guesses = ArrayList<Guess>()
        var note: String? = null
        val uses = o.optJSONArray("uses") ?: return Said(guesses, null)
        for (i in 0 until uses.length()) {
            val u = uses.optJSONObject(i) ?: continue
            fun text(k: String) = u.optString(k).takeIf { it.isNotBlank() && it != "null" }
            val reason = text("reason")
            val movie = text("movie")
            val slot = slotFrom(u.optString("type"), u.optInt("number", 0))
            val name = text("series")
            val at = series ?: name?.let { find(it) }
            if (at == null || slot == null) { if (note == null) note = listOfNotNull(name, reason).joinToString(": ").takeIf { it.isNotEmpty() }; if (at == null) continue }
            val use = if (movie != null) Use.MOVIE else useFrom(u.optString("type")) ?: Use.OPENING
            // An opening or ending with no number, or a film no page has, is a guess or nothing: said as it is.
            if (movie != null && note == null) note = listOfNotNull(movie, reason).joinToString(": ")
            val numbered = use == Use.MOVIE || use == Use.INSERT || use == Use.THEME || u.optInt("number", 0) > 0
            guesses += Guess(at, slot, text("season") ?: name, From.AI, reason, sure = u.optDouble("confidence", 0.0) >= SURE && numbered, use = use, movie = movie, movieNumber = u.optInt("movieNumber", 0).takeIf { it > 0 })
        }
        return Said(guesses, note)
    }

    internal fun slotFrom(type: String?, number: Int): String? = when (type?.lowercase()) {
        "opening" -> "OP" + number.coerceIn(1, 999)
        "ending" -> "ED" + number.coerceIn(1, 999)
        "insert" -> "IN"
        "theme" -> "MAIN"
        else -> null
    }

    private fun useFrom(type: String?): Use? = when (type?.lowercase()) {
        "opening" -> Use.OPENING
        "ending" -> Use.ENDING
        "insert" -> Use.INSERT
        "theme" -> Use.THEME
        else -> null
    }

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
        if (p.use == Use.MOVIE) p.beside?.let { SeriesEdits.addToMovie(p.page, it, p.slot, s.json) }
        else SeriesEdits.add(p.page, SeriesEdits.sectionFor(p.page, p.use), p.show, p.slot, null, s.json)
        null
    }

    fun replace(p: Proposal) = keep(p) { s -> p.track?.place?.let { SeriesEdits.replace(p.page, it, s.json) }; null }

    /** The song and the one there are one recording. Returns what they are both known by. */
    fun link(p: Proposal, then: (copies: Set<String>, best: Song) -> Unit) = keep(p) { s ->
        val place = p.track?.place ?: return@keep null
        val now = SeriesEdits.link(p.page, place, s.json)
        val both = twins(now, place.entry.optJSONObject("song"), s.json)
        val other = p.track.song ?: return@keep both
        // One heart for both, as any other copy: "No es la misma canción" parts them.
        if (other.videoId !in LocalLikes.sameAs(s.song.videoId)) {
            if (LocalLikes.isYouTubeId(other.videoId)) LocalLikes.link(s.song, other) else if (LocalLikes.isYouTubeId(s.song.videoId)) LocalLikes.link(other, s.song)
            tied = s.song.videoId to other.videoId
        }
        val copies = LocalLikes.sameAs(s.song.videoId) + LocalLikes.sameAs(other.videoId) + s.song.videoId + other.videoId
        then(copies, listOf(other, s.song).firstOrNull { WebDavConfig.isWebDavId(it.videoId) } ?: other)
        both
    }

    /** Of the two files of the song just linked, the one at [keep] stays and the other is put away. */
    fun retire(keep: Int) {
        val s = _session.value ?: return
        val p = s.done ?: return
        val t = s.twins ?: return
        if (!_session.compareAndSet(s, s.with(twins = null, changes = s.changes + 1))) return
        scope.launch { SeriesEdits.retire(p.page, t.place, t.songs[keep], t.songs[1 - keep]) }
    }

    /** The song is another version of the one there, with its own recording. */
    fun version(p: Proposal) = keep(p) { s ->
        val t = p.track ?: return@keep null
        t.place?.let { SeriesEdits.addVersion(p.page, it, s.json, SeriesLinks.versionOf(copyOf(s.song), copyOf(t))) }
        null
    }

    /** What is there taken off the list: the song itself, or it as a version. Its file stays. */
    fun remove(p: Proposal) = keep(p) { _ ->
        val place = p.track?.place ?: return@keep null
        if (p.asVersion != null) SeriesEdits.removeVersion(p.page, place, p.asVersion) else SeriesEdits.remove(p.page, place)
        null
    }

    /** The change just made taken back, with the heart the two shared by it. */
    fun undo() {
        val s = _session.value ?: return
        val p = s.done ?: return
        scope.launch {
            repeat(s.changes) { SeriesEdits.undo(p.page) }
            tied?.let { (a, b) -> LocalLikes.unlink(a, b) }
            tied = null
            SongSeries.forget(s.song.videoId)
            withContext(Dispatchers.Main) { close() }
        }
    }

    private fun keep(p: Proposal, change: suspend (Session) -> Twins?) {
        val s = _session.value ?: return
        // Once: what is on screen after the first tap isn't a proposal any more.
        if (s.state != State.PROPOSED || !_session.compareAndSet(s, s.with(State.LOOKING))) return
        scope.launch {
            val kept = runCatching { change(s) }.onFailure { TrackLog.w(TAG, "series link: '${s.song.title}' not kept: ${it.message}") }
            SongSeries.forget(s.song.videoId)
            // Closed meanwhile: the change stays, and the page's editor can take it back.
            if (_session.value?.song === s.song) _session.value = if (kept.isSuccess) s.with(State.DONE, done = p, twins = kept.getOrNull()) else s
        }
    }
}
