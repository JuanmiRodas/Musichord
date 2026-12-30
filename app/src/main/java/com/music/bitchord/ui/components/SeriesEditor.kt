package com.music.bitchord.ui.components

import com.music.bitchord.R
import com.music.bitchord.data.catalog.SeriesEdits
import com.music.bitchord.data.catalog.SeriesEdits.Use
import com.music.bitchord.data.catalog.SeriesLinker
import com.music.bitchord.data.catalog.SeriesV3
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * BitChord Audio: the openings and endings of a series changed by hand, from anywhere in the app:
 * a song of the page replaced by another ([replace]), all of them in the editor ([edit]), and the
 * song playing put on a page, where it is proposed ([link]) or where you say ([byHand]). What is changed is kept by
 * [SeriesEdits]; the windows are drawn by [SeriesEditorHost].
 */
object SeriesEditor {

    /** A song to put on a page, as you see it ([song]) and as the catalog writes it ([json]). */
    class Placing(val song: Song, val json: JSONObject)

    /** A song to choose, for [title]; the search starts with [query], or [shorter] when it finds nothing of yours. */
    class Pick(val title: String?, val detail: String?, val query: String, val shorter: String, val onPick: (Song) -> Unit)

    /** The editor of the page [series] ("anime/pokemon"); with [placing], to say where that song goes. */
    class Edit(val series: String, val placing: Placing? = null)

    val pick = MutableStateFlow<Pick?>(null)
    val edit = MutableStateFlow<Edit?>(null)
    val choose = MutableStateFlow<Placing?>(null)

    /** A line to show for a moment: its text's resource and what goes in it. */
    val notice = MutableStateFlow<Pair<Int, String>?>(null)

    /** Set by the activity: closes the player and opens the page (its browse id, its title). */
    @Volatile var open: ((String, String) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + com.music.bitchord.data.JobCost("SeriesEditor"))

    /** The row of a series page whose menu is being opened. */
    class Held(val page: SeriesV3.Page, val track: SeriesV3.Item.Track) { val at = System.currentTimeMillis() }

    @Volatile private var held: Held? = null

    /** A row of a series page held: its song's menu, opened next, can change it. */
    fun hold(page: SeriesV3.Page, track: SeriesV3.Item.Track) {
        held = if (track.place != null) Held(page, track) else null
    }

    /** The opening or ending whose menu is this one of [song]; null when it was opened from anywhere else. */
    fun heldFor(song: Song): Held? = held?.takeIf { it.track.song?.videoId == song.videoId && System.currentTimeMillis() - it.at < HELD_MS }

    private const val HELD_MS = 2_000L

    fun edit(page: SeriesV3.Page) { edit.value = Edit("${page.kind}/${page.id}") }

    /** Another song searched for the place of [track]. */
    fun replace(page: SeriesV3.Page, track: SeriesV3.Item.Track) {
        val place = track.place ?: return
        val artist = track.subtitle.substringBefore(" · ")
        pick.value = Pick(labelOf(track.slot, page.title), track.title.takeIf { it.isNotBlank() }?.let { "$it · $artist" }, "${plain(track.title)} $artist".trim(), plain(track.title)) { song ->
            json(song, sameRecording = false) { SeriesEdits.replace(page, place, it); done(track.slot, page.title) }
        }
    }

    /** «Vincular con su serie»: where [song] goes, proposed ([SeriesLinker]). */
    fun link(song: Song) = placing(song) { SeriesLinker.start(it.song, it.json) }

    /** [song] put by hand on the page [series], or on the one you choose. */
    fun byHand(song: Song, json: JSONObject, series: String?) {
        if (series != null) edit.value = Edit(series, Placing(song, json)) else choose.value = Placing(song, json)
    }

    private fun placing(song: Song, then: (Placing) -> Unit) {
        scope.launch {
            val json = withContext(Dispatchers.IO) { runCatching { SeriesEdits.songJson(song, sameRecording = true) }.getOrNull() }
            if (json != null) { then(Placing(song, json)); return@launch }
            // A copy only the phone has: which of yours, or YouTube Music's, it is.
            pick.value = Pick(null, "${song.title} · ${song.artist}", "${plain(song.title)} ${song.artist}".trim(), plain(song.title)) { chosen ->
                json(chosen, sameRecording = false) { then(Placing(chosen, it)) }
            }
        }
    }

    /** [song] as the catalog writes it, for [then]; said when it can't be used. */
    fun json(song: Song, sameRecording: Boolean, then: (JSONObject) -> Unit) {
        scope.launch {
            val json = withContext(Dispatchers.IO) { runCatching { SeriesEdits.songJson(song, sameRecording) }.getOrNull() }
            if (json == null) notice.value = R.string.series_edit_failed to "" else then(json)
        }
    }

    /** A page called [title] made, with [placing] in it as [slot]. */
    fun create(kind: String, title: String, japanese: String?, placing: Placing, use: Use, slot: String, episodes: String?) {
        scope.launch {
            val series = withContext(Dispatchers.IO) {
                val cover = placing.json.optJSONObject("release")?.optString("cover")?.takeIf { it.isNotBlank() }
                val series = SeriesEdits.create(kind, title, japanese, cover)
                val page = SeriesV3.page(kind, series.substringAfter('/'))
                if (page != null) SeriesEdits.add(page, SeriesEdits.sectionFor(page, use), null, slot, episodes, placing.json)
                series
            }
            done(slot, title)
            edit.value = Edit(series)
        }
    }

    fun done(slot: String?, title: String) { notice.value = R.string.series_done to labelOf(slot, title) }

    fun labelOf(slot: String?, title: String): String = listOfNotNull(slot, title).joinToString(" · ")

    /** What [track] is to its series: by its section, or by its label on a page that has endings among its openings. */
    fun useOf(track: SeriesV3.Item.Track): Use = SeriesEdits.useOf(track.place?.section, track.slot)

    /** "Opening", "Insert song"… */
    fun nameOf(use: Use): Int = when (use) {
        Use.OPENING -> R.string.series_opening
        Use.ENDING -> R.string.series_ending
        Use.INSERT -> R.string.series_insert
        Use.THEME -> R.string.series_main_theme
        Use.MOVIE -> R.string.series_movie_song
    }

    /** The season a song added next goes in: the one the last of [tracks] is in, else the page's first. */
    fun seasonFor(page: SeriesV3.Page, tracks: List<SeriesV3.Item.Track>): String? =
        if (tracks.isNotEmpty()) tracks.last().place?.show else page.shows.firstOrNull()?.id

    private val BRACKETS = Regex("""\s*[(\[（【][^)\]）】]*[)\]）】]""")

    /** [title] without what is in brackets, to search with. */
    private fun plain(title: String): String = title.replace(BRACKETS, " ").trim().ifEmpty { title }
}
