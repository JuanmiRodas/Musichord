package com.music.bitchord.data.catalog

import android.content.Context
import android.os.Build
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteTagStore
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: the openings and endings changed by hand in the app, and the series pages made
 * in it (SERIES_PAGES_SPEC.md §8).
 *
 * The catalog is the Mac's: the app never writes in it. Each change is a line of
 * `Biblioteca/.bitchord-library/series-edits/<device>.jsonl`, only ever added to, which the Mac
 * applies each time it generates the catalog. Until it is published with them, the app applies
 * them itself over the pages it reads ([entries]). `applied.json`, written by the Mac, lists those
 * the catalog has already: those are the catalog's from then on. Taking a change back is another
 * change, the other way round. No music file is ever touched.
 */
object SeriesEdits {

    private const val TAG = "BitChord"
    private const val DIR = ".bitchord-library/series-edits/"
    private const val APPLIED = "applied.json"
    private const val FRESH_MS = 2L * 60 * 1000
    private const val MAX_BYTES = 16 * 1024 * 1024
    const val OPENINGS = "openings"
    const val ENDINGS = "endings"
    const val MOVIES = "movies"
    const val INSERTS = "inserts"
    /** The main themes that are neither an opening nor an ending. */
    const val MAIN = "themes"

    /** What a song is to its series. [prefix]: of its label ("IN2"); a film's songs have no number. */
    enum class Use(val section: String, val prefix: String?) {
        OPENING(OPENINGS, "OP"), ENDING(ENDINGS, "ED"), INSERT(INSERTS, "IN"), THEME(MAIN, "MAIN"), MOVIE(MOVIES, null)
    }

    /** What the song listed in [section] as [slot] is: a page in sagas has its endings among its openings. */
    fun useOf(section: String?, slot: String?): Use =
        Use.entries.firstOrNull { it.section == section && it != Use.OPENING } ?: if (ThemeEdits.kindOf(slot).startsWith("ED")) Use.ENDING else Use.OPENING

    private const val CREATE = "series"
    private const val AUTO = "auto"
    /** A YouTube Music song (`y`) is the recording `rec`, and that taken back: for the Mac's links, no list changes. */
    private const val LINK = "link"
    private const val UNLINK = "unlink"
    /** Files of Biblioteca that are another copy of `rec`, which plays `keep`: put away by the Mac, once you said so. */
    private const val RETIRE = "retire"
    private const val UNRETIRE = "unretire"

    /** Where a row of a page comes from: its section and its entry in the catalog, its season named. */
    class Place(val section: String, val entry: JSONObject) {
        val slot: String? get() = entry.text("slot")
        val show: String? get() = entry.text("show")
    }

    private class Edit(val json: JSONObject) {
        val id = json.optString("id")
        val at = json.optLong("at")
        val series = json.optString("series")
        val op = json.optString("op")
        val section = json.text("section")
        val entry: JSONObject? = json.optJSONObject("entry")
        val before: JSONObject? = json.optJSONObject("before")
        val key get() = ThemeEdits.Key(json.text("show"), slotIn(section, json.text("slot"), before ?: entry), json.text("rec"))
        val undoes = json.text("undoes")
        /** Two lines that are one change (an opening made an ending) have the same one. */
        val group = json.text("group")
        /** Found by the app ([SeriesNews]), not a change of yours. */
        val auto = json.optString("via") == AUTO
        /** The theme of AnimeThemes it was made from ("one_piece/OP28"). */
        val theme = json.optJSONObject("source")?.let { "${it.optString("anime")}/${it.optString("theme")}" }
        /** The season it is of, when the page hadn't got it. */
        val season: JSONObject? = json.optJSONObject("season")
    }

    @Volatile private var dir: File? = null
    /** This device's, all of them, as its file has them. */
    @Volatile private var mine: List<Edit> = emptyList()
    /** File name → the changes made on another device. */
    @Volatile private var others: Map<String, List<Edit>> = emptyMap()
    @Volatile private var applied: Set<String> = emptySet()
    /** Every change the catalog hasn't got yet, oldest first. */
    @Volatile private var pending: List<Edit> = emptyList()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("SeriesEdits"))
    private val syncLock = Mutex()
    private val stamps = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var checkedAt = 0L
    private var soon: Job? = null

    private val _changed = MutableSharedFlow<String>(extraBufferCapacity = 64)
    /** How many changes [series] has had: a page kept as it was shown is only good with the same ones. */
    fun countOf(series: String): Int = history().count { it.series == series }

    /** The page ("anime/pokemon") whose lists have just changed. */
    val changed: SharedFlow<String> = _changed

    private val device: String
        get() = "phone-" + (Build.MODEL ?: "android").lowercase().replace(Regex("[^a-z0-9_-]+"), "_")

    fun init(context: Context) {
        if (dir != null) return
        val d = File(context.filesDir, "series_edits").apply { mkdirs() }
        dir = d
        mine = read(File(d, "$device.jsonl"))
        others = d.listFiles().orEmpty().filter { it.name.endsWith(".jsonl") && it.name != "$device.jsonl" }.associate { it.name to read(it) }
        applied = runCatching { idsOf(File(d, APPLIED).readText()) }.getOrDefault(emptySet())
        arrange()
        // What was waiting for a connection goes as soon as there is one.
        scope.launch {
            AppSettings.meteredConnection.collect { metered ->
                if (metered != null) { delay(6_000); refresh(force = true) }
            }
        }
    }

    private fun read(f: File): List<Edit> = runCatching { parse(f.readText()) }.getOrDefault(emptyList())

    private fun parse(text: String): List<Edit> = text.lineSequence().mapNotNull { l ->
        l.takeIf { it.isNotBlank() }?.let { runCatching { Edit(JSONObject(it)) }.getOrNull() }?.takeIf { it.id.isNotBlank() && '/' in it.series }
    }.toList()

    private fun idsOf(text: String): Set<String> {
        val o = JSONObject(text)
        o.optJSONArray("failed")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { TrackLog.w(TAG, "series edits: the Mac couldn't apply ${it.optString("id")}: ${it.optString("why")}") }
        }
        val ids = o.optJSONArray("ids") ?: return emptySet()
        return (0 until ids.length()).mapTo(HashSet()) { ids.optString(it) }
    }

    private fun arrange() {
        pending = (mine + others.values.flatten()).distinctBy { it.id }.filter { it.id !in applied }
            .sortedWith(compareBy<Edit> { it.at }.thenBy { it.id })
    }

    // ── What the pages show ────────────────────────────────────────────────

    /** Whether [section] of the page [series] has changes the catalog hasn't got. */
    fun touches(series: String, section: String): Boolean =
        pending.any { it.series == series && it.section == section && it.op != CREATE }

    /** How many songs more (or fewer) than the catalog says the section has. */
    fun delta(series: String, section: String): Int {
        val here = pending.filter { it.series == series && it.section == section }
        return here.count { it.op == "add" } - here.count { it.op == "remove" }
    }

    /** The entries of [section] of the page [series], [base] being the catalog's. */
    fun entries(series: String, section: String, base: List<JSONObject>, shows: List<String>): List<JSONObject> {
        val steps = pending.filter { it.series == series && it.section == section && !(it.auto && it.op == "add" && takenOff(it)) }.mapNotNull { e ->
            val op = when (e.op) { "set" -> ThemeEdits.Op.SET; "add" -> ThemeEdits.Op.ADD; "remove" -> ThemeEdits.Op.REMOVE; else -> return@mapNotNull null }
            ThemeEdits.Step(op, e.key, e.entry, e.auto)
        }
        return if (steps.isEmpty()) base else ThemeEdits.apply(base, steps, shows, exact = section == MOVIES) { keyOf(it, section) }
    }

    /** Whether you had taken off what was at the place of [e] before the app found it. */
    private fun takenOff(e: Edit): Boolean = history().any { it.isRemovalAt(e.series, e.section, e.key.show, e.key.slot) && it.at < e.at }

    private fun Edit.isRemovalAt(series: String, section: String?, show: String?, slot: String?) =
        !auto && op == "remove" && this.series == series && this.section == section && key.show == show && key.slot == slot

    /** Every change made, the ones the catalog has too. */
    private fun history(): List<Edit> = mine + others.values.flatten()

    /** What the changes already made to [series] say of a theme the app finds for it. */
    class Decided internal constructor(
        /** Themes put on the page before ("one_piece/OP28"): never again, wherever they are now. */
        val themes: Set<String>,
        /** Places you took a song off: its section, season and label. */
        val places: Set<Triple<String?, String?, String?>>,
        /** The songs you took off or replaced, by all the names of each. */
        val songs: List<List<String>>,
    )

    fun decided(series: String): Decided {
        val here = history().filter { it.series == series }
        val yours = here.filter { !it.auto }
        return Decided(
            here.mapNotNullTo(HashSet()) { it.theme },
            yours.filter { it.op == "remove" }.mapTo(HashSet()) { Triple(it.section, it.key.show, it.key.slot) },
            yours.filter { it.op == "remove" || it.op == "set" }.mapNotNull { e ->
                // A place or a number corrected isn't a song taken off.
                e.before?.optJSONObject("song")?.takeIf { e.op == "remove" || it.text("rec") != e.entry?.optJSONObject("song")?.text("rec") }?.let(::namesOf)
            },
        )
    }

    /** Every name of the catalog's [song]. */
    fun namesOf(song: JSONObject): List<String> {
        val n = song.optJSONObject("names") ?: return emptyList()
        val romaji = n.optJSONArray("romaji")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: listOfNotNull(n.text("romaji"))
        return (listOfNotNull(n.text("canonical"), n.text("jp"), n.text("en")) + romaji).filter { it.isNotBlank() }.distinct()
    }

    /** The seasons of [series] the app found that the catalog hasn't got, with a song still in them. */
    fun seasons(series: String): List<JSONObject> = pending.filter { e ->
        e.series == series && e.season != null && e.op == "add" && !takenOff(e) &&
            pending.none { it.at > e.at && it.series == series && it.op == "remove" && it.isAt(e) }
    }.mapNotNull { it.season }.distinctBy { it.optString("id") }

    private fun Edit.isAt(e: Edit) = section == e.section && key.show == e.key.show && key.slot == e.key.slot

    private fun keyOf(entry: JSONObject, section: String?) = ThemeEdits.Key(entry.text("show"), slotIn(section, entry.text("slot"), entry), entry.optJSONObject("song")?.text("rec"))

    /** The label [slot] of [entry] that tells it apart: most films' songs are "Movie 1", and what each is there is its `theme`. */
    private fun slotIn(section: String?, slot: String?, entry: JSONObject?): String? =
        entry?.text("theme")?.takeIf { section == MOVIES }?.let { "${slot.orEmpty()} · $it" } ?: slot

    /** The pages made here that the catalog hasn't got, as its index would list them. */
    fun created(kind: String): List<JSONObject> = pending.filter { it.op == CREATE && it.series.substringBefore('/') == kind }.map { e ->
        JSONObject().put("id", e.series.substringAfter('/')).put("names", e.json.optJSONObject("names") ?: JSONObject())
            .also { o -> e.json.text("cover")?.let { o.put("cover", it) } }
    }

    /** The page [series] as its `page.json` would be, when it was made here. */
    fun createdPage(series: String): JSONObject? = pending.firstOrNull { it.op == CREATE && it.series == series }?.let { e ->
        JSONObject().put("names", e.json.optJSONObject("names") ?: JSONObject()).put("sections", JSONArray())
            .also { o -> e.json.text("cover")?.let { o.put("hero", JSONObject().put("poster", it)) } }
    }

    /** The page a song put in one here is on, and where: the last one it was put in, still there. */
    fun placeOf(videoId: String): Pair<String, Place>? {
        for (e in pending.asReversed()) {
            val entry = e.entry ?: continue
            if (e.section == null || songIdOf(entry.optJSONObject("song")) != videoId) continue
            val gone = pending.any { it.at > e.at && it.series == e.series && it.section == e.section && it.op != "add" && it.key == keyOf(entry, e.section) }
            if (!gone) return e.series to Place(e.section, entry)
        }
        return null
    }

    /**
     * The page a song was tied to here as a version of an opening or ending, or as another copy of
     * its recording: the catalog lists neither as a song of its own. Looked for in every change,
     * the ones the catalog has too.
     */
    fun pageWith(videoId: String): Pair<String, Place>? {
        val all = history().distinctBy { it.id }.sortedByDescending { it.at }
        for (e in all) {
            val entry = e.entry ?: continue
            if (e.section == null || !holds(entry, videoId)) continue
            val key = keyOf(entry, e.section)
            if (all.none { it.at > e.at && it.series == e.series && it.section == e.section && it.op != "add" && it.key == key }) return e.series to Place(e.section, entry)
        }
        return null
    }

    private fun holds(entry: JSONObject, videoId: String): Boolean =
        videoId in SeriesLinks.otherIds(entry.optJSONObject("song")) ||
            objects(entry.optJSONArray("versions")).any { songIdOf(it) == videoId || it.optJSONObject("ytm")?.text("videoId") == videoId }

    private fun songIdOf(song: JSONObject?): String? = when (song?.text("play")) {
        "library" -> song.optJSONObject("library")?.text("path")?.let { SeriesCatalog.songUrl(it) }?.let(WebDavConfig::idFor)
        "ytm" -> song.optJSONObject("ytm")?.text("videoId")
        else -> null
    }

    // ── Changes ────────────────────────────────────────────────────────────

    /** The section an opening ([ending]: an ending) of [page] goes in: a page in sagas has both in one. */
    fun sectionFor(page: SeriesV3.Page, use: Use): String = if (use == Use.ENDING && page.sagas.isNotEmpty()) OPENINGS else use.section

    /** [song] in the place of the one at [place]. */
    fun replace(page: SeriesV3.Page, place: Place, song: JSONObject) {
        val old = place.entry.optJSONObject("song")
        val entry = copy(place.entry).put("song", song)
        // Its other versions stay when the new song is one of them, the old one with them; they aren't
        // the versions of a song that has nothing to do with it.
        val versions = objects(place.entry.optJSONArray("versions"))
        entry.remove("versions")
        val rec = song.text("rec")
        if (old != null && versions.any { it.text("rec") == rec }) {
            entry.put("versions", JSONArray(listOf(old) + versions.filter { it.text("rec") != rec }))
        }
        set(page, place, entry)
    }

    /** [song] is another copy of the very recording at [place]: the entry stays one, playing the better of them. Returns it. */
    fun link(page: SeriesV3.Page, place: Place, song: JSONObject): Place {
        val entry = SeriesLinks.sameRecording(place.entry, song)
        // A YouTube Music song that is a file of the library is for the library's links too, which
        // every list goes by: a line of its own, that the Mac puts in song-links.json if it agrees.
        val now = entry.optJSONObject("song")
        val rec = now?.text("rec")?.takeIf { it.startsWith("bc:") }
        val had = place.entry.optJSONObject("song")
        val known = listOfNotNull(had?.optJSONObject("ytm")?.text("videoId")).filter { had?.text("rec") == rec } + SeriesLinks.otherIds(had)
        val ids = if (rec == null) emptyList() else (listOfNotNull(now.optJSONObject("ytm")?.text("videoId")) + SeriesLinks.otherIds(now)).distinct()
            .filter { it !in known && "bc:" + LibraryLinks.referenceOf(it) != rec }
        val whole = ids.takeIf { it.isNotEmpty() }?.let { System.currentTimeMillis().toString(36) }
        if (!entry.has("no")) ThemeEdits.numberOf(entry.text("slot"))?.let { entry.put("no", it) }
        ids.forEach { y -> record(tie(page, LINK, rec!!, y).put("group", whole)) }
        record(line(page, "set", place.section, place.entry).put("entry", entry).put("before", place.entry).also { o -> whole?.let { o.put("group", it) } })
        return Place(place.section, entry)
    }

    /**
     * Of the two files the recording at [place] has, [keep] stays and [gone] is put away. Only when
     * you said so with both in front of you: the Mac hears them first, and moves the file to `removed/`.
     */
    fun retire(page: SeriesV3.Page, place: Place, keep: JSONObject, gone: JSONObject) {
        val stays = SeriesLinks.fileOf(keep) ?: return
        val goes = SeriesLinks.fileOf(gone)?.takeIf { it != stays } ?: return
        val group = System.currentTimeMillis().toString(36)
        val entry = SeriesLinks.playing(place.entry, keep)
        if (entry !== place.entry) record(line(page, "set", place.section, place.entry).put("entry", entry).put("before", place.entry).put("group", group))
        record(
            blank("${page.kind}/${page.id}", page.canonical, RETIRE).put("rec", keep.optString("rec")).put("keep", stays)
                .put("files", JSONArray(listOf(goes))).put("confirmedAt", System.currentTimeMillis()).put("group", group),
        )
    }

    private fun tie(page: SeriesV3.Page, op: String, rec: String, y: String): JSONObject =
        blank("${page.kind}/${page.id}", page.canonical, op).put("rec", rec).put("y", y)

    /** [song] is another version of the one at [place]: listed with it, as a recording of its own. */
    fun addVersion(page: SeriesV3.Page, place: Place, song: JSONObject, version: String?) =
        set(page, place, SeriesLinks.withVersion(place.entry, song, version))

    /** The version [rec] of the song at [place] taken off. */
    fun removeVersion(page: SeriesV3.Page, place: Place, rec: String) =
        set(page, place, SeriesLinks.withoutVersion(place.entry, rec))

    /** The song at [place] listed as [slot] of [show] instead, from [episodes]. */
    fun move(page: SeriesV3.Page, place: Place, section: String, show: String?, slot: String, episodes: String?) {
        val entry = named(copy(place.entry), show, slot, episodes)
        if (section == place.section) return set(page, place, entry)
        entry.remove("movie")
        // An opening made an ending is one taken off and one added.
        val both = System.currentTimeMillis().toString(36)
        record(line(page, "remove", place.section, place.entry).put("before", place.entry).put("group", both))
        record(line(page, "add", section, entry).put("entry", entry).put("group", both))
    }

    /** [song] added to [section] as [slot] ("ED2") of the season [show]. */
    fun add(page: SeriesV3.Page, section: String, show: String?, slot: String, episodes: String?, song: JSONObject) =
        addEntry(page, section, named(JSONObject(), show, slot, episodes).put("song", song))

    /** [song] added as [role] ("Ending") to the film the song at [beside] is of, written as that one is. */
    fun addToMovie(page: SeriesV3.Page, beside: Place, role: String, song: JSONObject) {
        val inFilm = numberedFilm(beside.entry)
        val entry = named(JSONObject(), beside.show, if (inFilm) beside.slot.orEmpty() else role, null).put("song", song)
        if (inFilm) entry.put("theme", role)
        beside.entry.optJSONObject("movie")?.let { entry.put("movie", it) }
        addEntry(page, MOVIES, entry)
    }

    /** Whether the label of a film's song is the film ("Movie 1", its `theme` saying what the song is there) and not what the song is ("Ending", its `show` being the film). */
    fun numberedFilm(entry: JSONObject): Boolean = ThemeEdits.kindOf(entry.text("slot")) == "MOVIE" && ThemeEdits.numberOf(entry.text("slot")) != null

    /** What a film's song is there: "Theme", "Ending"… */
    fun roleOf(entry: JSONObject): String? = entry.text("theme") ?: entry.text("slot")

    private fun named(entry: JSONObject, show: String?, slot: String, episodes: String?): JSONObject {
        entry.put("slot", slot)
        if (show != null) entry.put("show", show) else entry.remove("show")
        ThemeEdits.numberOf(slot)?.let { entry.put("no", it) } ?: entry.remove("no")
        if (!episodes.isNullOrBlank()) entry.put("episodes", episodes) else entry.remove("episodes")
        return entry
    }

    private fun set(page: SeriesV3.Page, place: Place, entry: JSONObject) {
        // A place with no number says so: the Mac asks for it in each line.
        if (!entry.has("no")) ThemeEdits.numberOf(entry.text("slot"))?.let { entry.put("no", it) }
        record(line(page, "set", place.section, place.entry).put("entry", entry).put("before", place.entry))
    }

    private fun addEntry(page: SeriesV3.Page, section: String, entry: JSONObject) =
        record(line(page, "add", section, entry).put("entry", entry))

    /** The song at [place] taken off the list. Its file and its release stay where they are. */
    fun remove(page: SeriesV3.Page, place: Place) =
        record(line(page, "remove", place.section, place.entry).put("before", place.entry))

    /**
     * A page for a series the catalog hasn't got: [kind] "anime" or "games". Returns its id
     * ("anime/ufo-baby"). The Mac publishes it once it has a song.
     */
    fun create(kind: String, title: String, japanese: String?, cover: String?): String {
        val taken = objects(CatalogStore.localJson("$kind-index.json")?.optJSONArray("items")).mapTo(HashSet()) { it.optString("id") }
        CatalogStore.paths("$kind/").forEach { taken += it.removePrefix("$kind/").substringBefore('/') }
        (mine + others.values.flatten()).filter { it.series.startsWith("$kind/") }.forEach { taken += it.series.substringAfter('/') }
        val series = "$kind/" + ThemeEdits.slug(title, taken)
        val names = JSONObject().put("canonical", title.trim())
        japanese?.trim()?.takeIf { it.isNotEmpty() }?.let { names.put("jp", it) }
        val o = blank(series, title.trim(), CREATE).put("type", if (kind == "games") "game" else "anime").put("names", names)
        cover?.let { o.put("cover", it) }
        record(o)
        return series
    }

    // ── What the app finds by itself ───────────────────────────────────────

    /**
     * [entry] (with its song) found for [section] of [page]: added like one of yours, but told apart
     * from them and never in the place of anything. [source]: the theme it was made from; [season]:
     * its season, when the page hasn't got it. The page open isn't changed: it shows the next time.
     */
    fun found(page: SeriesV3.Page, section: String, entry: JSONObject, source: JSONObject, season: JSONObject?) {
        val o = line(page, "add", section, entry).put("via", AUTO).put("entry", entry).put("source", source)
        season?.let { o.put("season", it) }
        record(o, quiet = true)
    }

    /** The [song] of an entry [found] without one: only while it is still there as it was. */
    fun sourced(page: SeriesV3.Page, place: Place, song: JSONObject) {
        val entry = copy(place.entry).put("song", song)
        record(line(page, "set", place.section, place.entry).put("via", AUTO).put("entry", entry).put("before", place.entry), quiet = true)
    }

    private fun blank(series: String, name: String, op: String): JSONObject {
        return stamped(JSONObject()).put("via", "phone").put("series", series).put("seriesName", name).put("op", op)
    }

    private fun line(page: SeriesV3.Page, op: String, section: String, at: JSONObject): JSONObject {
        val key = keyOf(at, null)
        return blank("${page.kind}/${page.id}", page.canonical, op).put("section", section)
            .put("show", key.show ?: JSONObject.NULL).put("slot", key.slot ?: JSONObject.NULL).put("rec", key.rec ?: JSONObject.NULL)
    }

    @Synchronized
    private fun record(o: JSONObject, quiet: Boolean = false) {
        val e = Edit(o)
        mine = mine + e
        save("$device.jsonl", mine)
        arrange()
        TrackLog.d(TAG, "series edits: ${if (e.auto) "found, " else ""}${e.op} ${e.series} ${e.section.orEmpty()} ${e.key.show.orEmpty()} ${e.key.slot.orEmpty()} ${e.key.rec.orEmpty()} → ${e.entry?.optJSONObject("song")?.text("rec").orEmpty()}")
        if (quiet) SeriesV3.forget(SeriesCatalog.PREFIX + e.series) else _changed.tryEmit(e.series)
        soon?.cancel()
        soon = scope.launch { delay(4_000); refresh(force = true) }
    }

    /** The last change made here to [series] that hasn't been taken back; null when there is none. */
    private fun lastOf(series: String): Edit? {
        val undone = mine.mapNotNullTo(HashSet()) { it.undoes }
        return mine.lastOrNull { it.series == series && it.op != CREATE && !it.auto && it.undoes == null && it.id !in undone }
    }

    fun canUndo(series: String): Boolean = lastOf(series) != null

    /** Takes back the last change made here to [page]: the same change the other way round. */
    fun undo(page: SeriesV3.Page): Boolean {
        val last = lastOf("${page.kind}/${page.id}") ?: return false
        // Both lines of a change that took two, the second one first.
        val whole = if (last.group == null) listOf(last) else mine.filter { it.group == last.group && it.series == last.series }.asReversed()
        val back = whole.map { e ->
            if (e.op == LINK) return@map tie(page, UNLINK, e.json.optString("rec"), e.json.optString("y")) to e.id
            if (e.op == RETIRE) return@map blank(e.series, page.canonical, UNRETIRE).put("rec", e.json.opt("rec")).put("keep", e.json.opt("keep")).put("files", e.json.opt("files")) to e.id
            val section = e.section ?: return false
            when (e.op) {
                "set" -> line(page, "set", section, e.entry ?: return false).put("entry", e.before ?: return false).put("before", e.entry)
                "add" -> line(page, "remove", section, e.entry ?: return false).put("before", e.entry)
                "remove" -> line(page, "add", section, e.before ?: return false).put("entry", e.before)
                else -> return false
            } to e.id
        }
        back.forEach { (o, id) -> record(stamped(o).put("undoes", id)) }
        return true
    }

    /** [o] made now, and later than the last one even when the clock went back: the order is what counts. */
    private fun stamped(o: JSONObject): JSONObject {
        val at = maxOf(System.currentTimeMillis(), (mine.lastOrNull()?.at ?: 0L) + 1)
        return o.put("at", at).put("id", "e-${at.toString(36)}-${(0..0xffff).random().toString(36)}")
    }

    // ── A song as the catalog writes it ────────────────────────────────────

    /**
     * [song] as the entries have it (SERIES_PAGES_SPEC.md §4), to play as it is: your file, or
     * YouTube Music's. [sameRecording]: a YouTube song that is a file of yours goes in as both.
     * Null when it is neither (a copy on the phone the links don't know, another service's song).
     */
    fun songJson(song: Song, sameRecording: Boolean): JSONObject? {
        val id = song.videoId
        val file = when {
            WebDavConfig.isWebDavId(id) -> id
            LocalLikes.isYouTubeId(id) && !sameRecording -> null
            else -> runCatching { LibraryLinks.libraryFileFor(id, song) }.getOrNull()
        }?.let(WebDavConfig::fileUrlOf)
        val youTube = if (LocalLikes.isYouTubeId(id)) id else if (file == null) runCatching { LocalLikes.youTubeOf(id, song) }.getOrNull() else null
        val path = file?.let(SeriesCatalog::pathOfUrl)
        val o = JSONObject()
        if (path != null) {
            val bitchordId = RemoteTagStore.bitchordIdOf(file) ?: LibraryLinks.referenceOf(WebDavConfig.idFor(file))
            // Out of Biblioteca ("PCLOUD:OnlineOnly/…") a file has no BITCHORD_ID: its path names it.
            o.put("rec", if (bitchordId != null) "bc:$bitchordId" else "file:" + path.removePrefix("PCLOUD:"))
            o.put("library", JSONObject().put("path", path).also { l -> bitchordId?.let { l.put("bitchordId", it) } })
            o.put("play", "library")
        } else {
            if (youTube == null) return null
            o.put("rec", "ytm:$youTube").put("play", "ytm")
        }
        if (youTube != null) {
            o.put("ytm", JSONObject().put("videoId", youTube).also { y -> song.albumId?.takeIf { it.startsWith("MPRE") }?.let { y.put("albumBrowseId", it) } })
        }
        o.put("names", JSONObject().put("canonical", song.title))
        val artists = song.artists.map { it.name }.filter { it.isNotBlank() }.ifEmpty { song.artist.split(", ").filter { it.isNotBlank() } }
        o.put("artists", JSONArray(artists.map { JSONObject().put("name", it) }))
        song.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }?.let { o.put("seconds", it) }
        val cover = coverOf(song)
        if (song.albumName != null || cover != null) {
            o.put("release", JSONObject().also { r -> song.albumName?.let { r.put("title", it) }; cover?.let { r.put("cover", it) } })
        }
        return o
    }

    /** [song]'s cover as the catalog names it; null for a picture only the phone has. */
    fun coverOf(song: Song): String? = song.thumbnailUrl?.takeIf { it.startsWith("http") }?.let { SeriesCatalog.pathOfUrl(it) ?: it }

    // ── pCloud ─────────────────────────────────────────────────────────────

    /**
     * Sends what was done here, and reads what other devices did and what the catalog has by now.
     * Asked at most every couple of minutes, unless [force].
     */
    suspend fun refresh(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!force && System.currentTimeMillis() - checkedAt < FRESH_MS) return@withContext
        syncLock.withLock {
            if (!force && System.currentTimeMillis() - checkedAt < FRESH_MS) return@withLock
            checkedAt = System.currentTimeMillis()
            runCatching { sync() }.onFailure { TrackLog.w(TAG, "series edits: not in step with pCloud yet: ${it.message}") }
        }
    }

    private suspend fun sync() {
        val lib = SeriesCatalog.libraryUrl() ?: return
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val url = lib + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"
        val name = "$device.jsonl"
        val listed = WebDavClient.listFiles(url, user, pass).getOrElse { e ->
            // No such folder yet: made with the first change. Anything else: nothing is known, nothing is written.
            if ("404" !in e.message.orEmpty() || mine.isEmpty()) return
            WebDavClient.ensureCollection(url, user, pass).getOrThrow()
            emptyList()
        }
        val before = pending.associateBy { it.id }

        // This device's own file: what it has and the phone doesn't (the app installed again) is kept.
        val there = listed.firstOrNull { it.displayName == name }
        val remote = if (there == null) emptyList() else parse(WebDavClient.readText(url + SeriesCatalog.encodePath(name), user, pass, MAX_BYTES).getOrThrow())
        val sending = synchronized(this) {
            val known = mine.mapTo(HashSet()) { it.id }
            val back = remote.filter { it.id !in known }
            if (back.isNotEmpty()) {
                mine = (back + mine).sortedBy { it.at }
                save(name, mine)
            }
            mine
        }
        val has = remote.mapTo(HashSet()) { it.id }
        if (sending.any { it.id !in has }) {
            val bytes = textOf(sending).toByteArray()
            WebDavClient.putFile(url + SeriesCatalog.encodePath(name), bytes.inputStream(), bytes.size.toLong(), "application/x-ndjson", user, pass, overwrite = true).getOrThrow()
            TrackLog.d(TAG, "series edits: ${sending.count { it.id !in has }} sent")
        }

        for (f in listed) {
            val file = f.displayName
            if (file == name || "conflicted" in file.lowercase() || !(file == APPLIED || file.endsWith(".jsonl"))) continue
            val stamp = "${f.size}|${f.modified}"
            if (stamps[file] == stamp) continue
            val text = WebDavClient.readText(url + SeriesCatalog.encodePath(file), user, pass, MAX_BYTES).getOrNull() ?: continue
            val ok = if (file == APPLIED) runCatching { applied = idsOf(text) }.isSuccess else {
                others = others + (file to parse(text))
                true
            }
            if (!ok) continue
            stamps[file] = stamp
            runCatching { dir?.let { CatalogStore.replace(File(it, file), text) } }
        }
        synchronized(this) { arrange() }
        val now = pending.associateBy { it.id }
        // The catalog has a change now: its files are asked for again with it.
        if (before.keys.any { it in applied }) CatalogStore.expect()
        val touched = ((before.keys - now.keys).map { before.getValue(it).series } + (now.keys - before.keys).map { now.getValue(it).series }).toSet()
        touched.forEach { _changed.tryEmit(it) }
    }

    private fun save(name: String, edits: List<Edit>) {
        val d = dir ?: return
        runCatching { CatalogStore.replace(File(d, name), textOf(edits)) }
            .onFailure { TrackLog.w(TAG, "series edits: not kept on the phone: ${it.message}") }
    }

    private fun textOf(edits: List<Edit>) = edits.joinToString("") { it.json.toString() + "\n" }

    // ── JSON ───────────────────────────────────────────────────────────────

    /** A copy to change: the catalog's own objects are shared by every page that reads them. */
    private fun copy(o: JSONObject): JSONObject = JSONObject().also { c -> o.keys().forEach { k -> c.put(k, o.get(k)) } }

    private fun objects(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    internal fun JSONObject.text(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }

    /** [entry] fit for a list of any season: its own season said ([show], its file's, when it doesn't). */
    fun placed(entry: JSONObject, show: String?): JSONObject =
        if (show == null || entry.text("show") != null) entry else copy(entry).put("show", show)
}
