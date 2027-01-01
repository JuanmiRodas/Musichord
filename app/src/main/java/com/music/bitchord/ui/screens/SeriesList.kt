package com.music.bitchord.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.catalog.Sagas
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.catalog.SeriesEdits
import com.music.bitchord.data.catalog.SeriesV3
import com.music.bitchord.data.catalog.SeriesV3.Item
import com.music.bitchord.data.covers.FoundCovers
import com.music.bitchord.data.covers.ReleaseCovers
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UiState
import com.music.bitchord.data.model.playingRowMatcher
import com.music.bitchord.data.text.NameText
import com.music.bitchord.ui.MainViewModel.SeriesView
import com.music.bitchord.ui.components.CoverPicker
import com.music.bitchord.ui.components.MessageState
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.SeriesEditor
import com.music.bitchord.ui.components.SongRow
import com.music.bitchord.ui.components.rememberReleaseCover
import com.music.bitchord.ui.theme.ArtworkPalette

/** BitChord Audio: what a catalog v3 series page shows under its header, and what its controls do. */
class SeriesBody(
    val view: SeriesView,
    val onTab: (String) -> Unit,
    val onShow: (String?) -> Unit,
    val onAlbum: (Item.Album) -> Unit,
    val onVideo: (Item.Video) -> Unit,
    /** Another page it links to: ("games", "pokemon-games"). */
    val onRelated: (String, String) -> Unit,
    /** The page has been taken to the song it was opened on. */
    val onFocusShown: () -> Unit = {},
    val onLang: (String) -> Unit = {},
    /** A release's name tapped: its names in Japanese script, or back. */
    val onJp: (String) -> Unit = {},
    /** A kind of release folded or unfolded in the discography by type. */
    val onCollapse: (String) -> Unit = {},
    /** Every tab read, for the discography, a search or Shuffle. */
    val onLoadAll: () -> Unit = {},
    /** Shuffle: every song of the page, less what it is set to leave out. */
    val onShuffle: () -> Unit = {},
)

private val GUTTER = PAGE_GUTTER

/** One row of a series page's list. */
private sealed class SRow {
    abstract val key: String

    data class Heading(val text: String, override val key: String, val kind: String? = null, val folded: Boolean = false, val level: Int = 1) : SRow()
    data class Card(
        val id: String,
        val title: String,
        val titleJp: String?,
        val line: String,
        val cover: String?,
        val ytmBrowseId: String?,
        override val key: String,
        val type: String? = null,
        val date: String? = null,
    ) : SRow()
    data class AlbumHead(val release: SeriesV3.Release, val line: String, override val key: String) : SRow()
    data class Song(val track: Item.Track, val number: Int?, override val key: String) : SRow()
    data class Video(val video: Item.Video, override val key: String) : SRow()
    data class KindChips(val kinds: List<Pair<String, String>>, override val key: String) : SRow()
}

/** The tabs whose order is that of a discography: by date, or by kind when tapped again. */
private const val DISCOGRAPHY = "discography"

/** The tabs listed in order (OP1, OP2…) with nothing grouping their songs; a dub language's own tab is another. */
private val UNGROUPED = setOf("openings", "endings")
/** The other tabs whose songs have a place, and can be changed in the app. */
private val PLACED = setOf(SeriesEdits.MOVIES, SeriesEdits.INSERTS, SeriesEdits.MAIN)

/**
 * BitChord Audio: a catalog v3 series page (SERIES_PAGES_SPEC.md §10): its names, the pages
 * it links to, a tab per section (tapped again: albums ↔ songs, or by date ↔ by kind), chips
 * per season or per dub language, and the tab's list — or, while the page is searched, the
 * songs and releases of every tab that match.
 */
internal fun LazyListScope.seriesItems(
    body: SeriesBody,
    query: String,
    palette: ArtworkPalette,
    currentSong: Song?,
    isPlaying: Boolean,
    downloadedTint: Color?,
    onSongClick: (List<Song>, Int) -> Unit,
    onSongLongPress: (Song) -> Unit,
    onSongSwipe: (Song) -> Unit,
) {
    val view = body.view
    val page = view.page
    val searching = query.isNotBlank()
    if (!searching) header(body, palette)
    // BitChord Audio: a page with no tab to show (its series has no songs yet): said so, instead of loading for ever.
    if (page.sections.isEmpty()) {
        item(key = "series-empty") { MessageState(stringResource(R.string.series_page_empty)) }
        if (!searching) item(key = "series-edit") { EditThemes(page) }
        return
    }
    val rows: List<SRow> = if (searching) searchRows(view, query) else {
        val state = view.content[view.tab]
        if (view.tab != DISCOGRAPHY && state !is UiState.Success) {
            when (state) {
                is UiState.Error -> item(key = "series-error") { MessageState(state.message) }
                else -> item(key = "series-loading") { Loading(palette) }
            }
            return
        }
        val all = (state as? UiState.Success)?.data.orEmpty()
        chips(body, all, palette)
        if (editable(view)) item(key = "series-edit") { EditThemes(page) }
        if (view.tab == DISCOGRAPHY) discographyRows(view, all) else tabRows(view, all)
    }
    if (searching && rows.isEmpty()) {
        item(key = "series-search-none") { MessageState(stringResource(R.string.nothing_matches, query)) }
        return
    }
    if (!searching && view.tab == DISCOGRAPHY && page.sections.any { view.content[it.id] == null || view.content[it.id] is UiState.Loading }) {
        item(key = "series-loading-more") { Loading(palette) }
    }
    // A song with no picture of its own shows its release's.
    val queue = rows.mapNotNull { (it as? SRow.Song)?.track?.let { t -> t.song?.let { s -> inherited(page, t, s) } } }
    val isCurrentRow = playingRowMatcher(queue, currentSong)
    itemsIndexed(rows, key = { _, r -> "series-${view.tab}-${r.key}" }) { _, row ->
        when (row) {
            is SRow.Heading -> HeadingRow(row, palette, onClick = row.kind?.let { k -> { body.onCollapse(k) } })
            is SRow.KindChips -> LazyRow(
                contentPadding = PaddingValues(horizontal = GUTTER),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
            ) {
                items(row.kinds) { (kind, label) ->
                    FilterChip(selected = kind !in view.collapsed, onClick = { body.onCollapse(kind) }, label = { Text(label) })
                }
            }
            is SRow.Card -> {
                val r = SeriesV3.Release(row.id, row.title, row.titleJp, row.cover, row.date, row.type)
                val cover = releaseCover(page, r, row.ytmBrowseId)
                AlbumCard(row, cover, palette, jp = row.id in view.jp, onPick = { pickCover(page, r, "", row.ytmBrowseId) }) {
                    body.onAlbum(Item.Album(row.id, row.title, row.line, cover, null, row.ytmBrowseId))
                }
            }
            is SRow.AlbumHead -> {
                val cover = releaseCover(page, row.release, null)
                AlbumHeader(
                    row, cover, palette, jp = row.release.id in view.jp,
                    onName = { body.onJp(row.release.id) },
                    onPick = { pickCover(page, row.release, row.line.substringBefore(" · "), null) },
                    onOpen = { body.onAlbum(Item.Album(row.release.id, row.release.title, row.line, cover, null)) },
                )
            }
            is SRow.Video -> InfoRow(row.video.thumb, row.video.title, row.video.subtitle, palette, Modifier, wide = true) { body.onVideo(row.video) }
            is SRow.Song -> {
                val t = row.track
                val jp = t.release?.id?.let { it in view.jp } == true && t.titleJp != null
                val name = if (jp) t.titleJp!! else t.title
                val title = t.slot?.let { "$it · $name" } ?: name
                val versions = if (t.versions > 0) stringResource(R.string.series_versions, t.versions + 1) else null
                val subtitle = listOfNotNull(t.subtitle.takeIf { it.isNotBlank() }, versions).joinToString(" · ")
                val song = t.song?.let { inherited(page, t, it) }
                if (song == null) {
                    // Neither in the library nor in YouTube Music: listed, dimmed, so the list is whole.
                    // An opening or ending: tapped, to say which song it is.
                    InfoRow(if (row.number == null) t.cover else null, title, subtitle, palette, Modifier.graphicsLayer { alpha = 0.42f }, onClick = t.place?.let { { SeriesEditor.replace(page, t) } })
                } else {
                    val current = isCurrentRow(song)
                    SongRow(
                        song = song.copy(title = title, artist = subtitle),
                        // Its cover goes by the song, not by the text of its row.
                        art = song,
                        onClick = { onSongClick(queue, queue.indexOf(song).coerceAtLeast(0)) },
                        onLongPress = { SeriesEditor.hold(page, t); onSongLongPress(song) },
                        onSwipeToQueue = { onSongSwipe(song) },
                        rowBackground = Color.Transparent,
                        trackNumber = row.number,
                        subtitleColor = palette.onBackgroundVariant,
                        downloadedTint = downloadedTint,
                        isCurrent = current,
                        isPlaying = current && isPlaying,
                        activeTint = palette.accent,
                        searchPlayingStyle = true,
                        trailing = {
                            com.music.bitchord.ui.components.LikeStar(song = song, tint = palette.accent, background = palette.background)
                        },
                    )
                }
            }
        }
    }
}

/** Where the song a page was opened on is, counted from the row under the tabs; -1 when not listed. */
internal fun seriesFocusOffset(view: SeriesView): Int {
    val f = view.focus ?: return -1
    val all = (view.content[view.tab] as? UiState.Success)?.data ?: return -1
    val rows = tabRows(view, all)
    val at = f.rec?.let { rec -> rows.indexOfFirst { it is SRow.Song && it.track.key == rec } }?.takeIf { it >= 0 }
        ?: f.slot?.let { slot -> rows.indexOfFirst { it is SRow.Song && it.track.slot == slot && (f.show == null || it.track.show == f.show) } }
        ?: -1
    if (at < 0) return -1
    return at + (if (hasChips(view, all)) 1 else 0) + (if (editable(view)) 1 else 0)
}

/** Whether the tab shown is one whose songs can be changed in the app. */
private fun editable(view: SeriesView): Boolean = view.tab in UNGROUPED || view.tab in PLACED

/** Opens the editor of the page's openings and endings. */
@Composable
private fun EditThemes(page: SeriesV3.Page) {
    AssistChip(
        onClick = { SeriesEditor.edit(page) },
        label = { Text(stringResource(R.string.series_edit_themes)) },
        leadingIcon = { Icon(Icons.Rounded.Edit, null, Modifier.size(18.dp)) },
        modifier = Modifier.padding(horizontal = GUTTER, vertical = 4.dp),
    )
}

// ── The header: names, related pages, tabs, chips ────────────────────────

private fun LazyListScope.header(body: SeriesBody, palette: ArtworkPalette) {
    val view = body.view
    val page = view.page
    val names = (page.otherNames + listOfNotNull(page.years)).joinToString(" · ")
    if (names.isNotBlank()) {
        item(key = "series-names") {
            Text(
                names,
                color = palette.onBackgroundVariant,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = GUTTER, vertical = 6.dp),
            )
        }
    }
    if (page.related.isNotEmpty()) {
        item(key = "series-related") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = GUTTER),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 12.dp),
            ) {
                items(page.related) { (kind, id) ->
                    val label = stringResource(if (kind == "games") R.string.series_related_games else R.string.series_related_anime)
                    AssistChip(
                        onClick = { body.onRelated(kind, id) },
                        label = { Text("$label · ${SeriesCatalog.entryOf(SeriesCatalog.PREFIX + kind + "/" + id)?.title ?: id}") },
                    )
                }
            }
        }
    }
    val tabs = page.sections.filter { view.content[it.id] !is UiState.Error || it.id == view.tab }
    // BitChord Audio: a tab row with no tabs crashes: its indicator is placed on the selected one.
    if (tabs.isEmpty()) return
    item(key = "series-tabs") {
        val selected = tabs.indexOfFirst { it.id == view.tab }.coerceAtLeast(0)
        ScrollableTabRow(
            selectedTabIndex = selected,
            edgePadding = GUTTER,
            containerColor = Color.Transparent,
            contentColor = palette.onBackground,
            modifier = Modifier.padding(top = 14.dp),
        ) {
            tabs.forEachIndexed { i, section ->
                Tab(
                    selected = i == selected,
                    onClick = { body.onTab(section.id) },
                    text = {
                        Text(
                            if (section.count > 0) "${section.title} ${section.count}" else section.title,
                            color = if (i == selected) palette.onBackground else palette.onBackgroundVariant,
                        )
                    },
                )
            }
        }
    }
}

/** Whether the tab shown lists its songs and nothing else ([SeriesV3.Section.plain]). */
private fun plain(view: SeriesView): Boolean = view.page.sections.firstOrNull { it.id == view.tab }?.plain == true

private fun hasChips(view: SeriesView, all: List<Item>): Boolean = !plain(view) && (
    SeriesV3.languages(all).size > 1 || (view.page.shows.isNotEmpty() && all.any { it.show != null }))

/** A chip per dub language, or per season ("All" first). */
private fun LazyListScope.chips(body: SeriesBody, all: List<Item>, palette: ArtworkPalette) {
    val view = body.view
    if (plain(view)) return
    val langs = SeriesV3.languages(all)
    if (langs.size > 1) {
        val chosen = view.lang?.takeIf { it in langs } ?: SeriesV3.defaultLang(all)
        item(key = "series-langs") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = GUTTER),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
            ) {
                items(langs) { l ->
                    FilterChip(selected = l == chosen, onClick = { body.onLang(l) }, label = { Text(SeriesV3.languageLabel(l)) })
                }
            }
        }
        return
    }
    if (view.page.shows.isEmpty() || all.none { it.show != null }) return
    item(key = "series-shows") {
        LazyRow(
            contentPadding = PaddingValues(horizontal = GUTTER),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
        ) {
            item {
                FilterChip(selected = view.show == null, onClick = { body.onShow(null) }, label = { Text(stringResource(R.string.series_all)) })
            }
            // A page in sagas has a chip for each, not for every one of its games and series.
            val chips = view.page.sagas.map { it.id to it.title }.ifEmpty { view.page.shows.map { it.id to it.title } }
            items(chips) { (id, title) ->
                FilterChip(
                    selected = view.show == id,
                    onClick = { body.onShow(id) },
                    label = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
}

// ── What a tab lists ─────────────────────────────────────────────────────

private fun yearOf(date: String?): String? = date?.take(4)?.takeIf { it.length == 4 && it.all(Char::isDigit) }

/**
 * A tab's rows: its songs; tapping the tab again shows a card per release instead (Spotify's
 * discography). The songs of one release come under its cover and name, except the openings
 * and endings, which are one plain list.
 */
private fun tabRows(view: SeriesView, all: List<Item>): List<SRow> {
    if (plain(view)) return all.filterIsInstance<Item.Track>().mapIndexed { i, t -> SRow.Song(t, null, "s$i") }
    val items = SeriesV3.filtered(all, view.chosen, view.lang)
    val tracks = items.filterIsInstance<Item.Track>()
    val releases = tracks.any { it.release != null } || items.any { it is Item.Album && it.songs != null }
    val asAlbums = releases && view.focus == null && view.tab in view.alt
    val out = ArrayList<SRow>()
    if (asAlbums) {
        val shown = HashSet<String>()
        items.forEachIndexed { i, item ->
            when (item) {
                is Item.Heading -> out += SRow.Heading(item.text, "h$i", level = item.level)
                is Item.Track -> {
                    val r = item.release
                    if (r == null) out += SRow.Song(item, null, "s$i")
                    else if (shown.add(r.id)) {
                        val count = tracks.count { it.release?.id == r.id }
                        val artist = item.subtitle.substringBefore(" · ")
                        out += SRow.Card(r.id, r.title, r.titleJp, listOfNotNull(artist.takeIf { it.isNotBlank() }, yearOf(r.date) ?: item.year?.toString(), "$count ♪").joinToString(" · "), r.cover, null, "c$i", r.type, r.date)
                    }
                }
                is Item.Album -> if (shown.add(item.id)) out += card(item, "c$i", item.subtitle)
                is Item.Video -> out += SRow.Video(item, "v$i")
            }
        }
    } else {
        // A dub language's tab is its openings and endings: no albums either, under each season's name.
        val grouped = view.tab !in UNGROUPED && !SeriesV3.isDubLanguage(view.tab)
        // The openings and endings have headings only when the series puts its seasons between them.
        val headed = when (view.tab) {
            "movies" -> false
            in UNGROUPED -> view.page.sections.firstOrNull { it.id == view.tab }?.separated == true
            else -> true
        }
        // Without headings, each song says its film, or its season when several are listed.
        val named = !headed && (view.tab == "movies" || tracks.mapNotNull { it.show }.distinct().size > 1)
        fun row(t: Item.Track): Item.Track {
            val show = t.show?.takeIf { named }?.let { view.page.showTitle(it) ?: it } ?: return t
            return t.copy(subtitle = listOf(t.subtitle, show).filter { it.isNotBlank() }.joinToString(" · "))
        }
        var i = 0
        while (i < items.size) {
            val item = items[i]
            when (item) {
                is Item.Heading -> { if (headed) out += SRow.Heading(item.text, "h$i", level = item.level); i++ }
                is Item.Album -> {
                    // Its songs under its cover once they are read, a card until then. Keys by its place
                    // here, so the list stays where it is while those above are read.
                    val songs = item.songs
                    val r = songs?.firstOrNull()?.release
                    if (songs == null || r == null) out += card(item, "c$i", item.subtitle)
                    else {
                        out += SRow.AlbumHead(r, headLine(songs.first(), r), "c$i")
                        songs.forEachIndexed { k, t -> out += SRow.Song(t, k + 1, "c$i-$k") }
                    }
                    i++
                }
                is Item.Video -> { out += SRow.Video(item, "v$i"); i++ }
                is Item.Track -> {
                    val r = item.release
                    var end = i + 1
                    while (grouped && r != null && end < items.size && (items[end] as? Item.Track)?.release?.id == r.id) end++
                    if (grouped && r != null && (end - i >= 2 || item.grouped)) {
                        out += SRow.AlbumHead(r, headLine(item, r), "a$i")
                        for (k in i until end) out += SRow.Song(row(items[k] as Item.Track), k - i + 1, "s$k")
                    } else {
                        out += SRow.Song(row(item), null, "s$i")
                    }
                    i = end
                }
            }
        }
    }
    // A heading with nothing under it left (its releases shown above) goes too.
    return Sagas.withoutEmpty(out) { (it as? SRow.Heading)?.level }
}

/** What goes under an album's name: the artist of its first song and its year. */
private fun headLine(first: Item.Track, r: SeriesV3.Release): String =
    listOfNotNull(first.subtitle.substringBefore(" · ").takeIf { it.isNotBlank() }, yearOf(r.date) ?: first.year?.toString()).joinToString(" · ")

private fun card(a: Item.Album, key: String, line: String) =
    SRow.Card(a.id, a.title, a.titleJp, line, a.cover, a.ytmBrowseId, key, a.type, a.date)

/** A release of the page and the kind it is listed under (a tab: "openings"; a discography group: "singles"). */
private class Entry(val album: Item.Album, val kind: String, val date: String?)

/**
 * Everything the page has come out on — every tab's releases and the discography's own —
 * once each, by date; tapped again, by kind (each kind a chip that folds it away).
 */
private fun discographyRows(view: SeriesView, own: List<Item>): List<SRow> {
    val byId = LinkedHashMap<String, Entry>()
    val ownAlbums = own.filterIsInstance<Item.Album>()
    ownAlbums.forEach { a -> byId[a.id] = Entry(a, a.group ?: a.type ?: "other", a.date) }
    for (section in view.page.sections) {
        if (section.id == DISCOGRAPHY) continue
        val items = (view.content[section.id] as? UiState.Success)?.data ?: continue
        for (t in items.filterIsInstance<Item.Track>()) {
            val r = t.release ?: continue
            val had = byId[r.id]
            // A release a tab lists (an opening's single) is filed under that tab, the discography's data kept.
            if (had == null) {
                byId[r.id] = Entry(Item.Album(r.id, r.title, "", r.cover, null, titleJp = r.titleJp, type = r.type, date = r.date), section.id, r.date ?: t.year?.toString())
            } else if (had.kind in DISCOGRAPHY_GROUPS && !SeriesV3.isDubs(section.id)) {
                byId[r.id] = Entry(had.album, section.id, had.date ?: r.date ?: t.year?.toString())
            }
        }
    }
    val entries = byId.values.toList()
    val label = { kind: String -> kindLabel(view, kind) }
    fun line(e: Entry) = listOfNotNull(label(e.kind), yearOf(e.date)).joinToString(" · ")
    val byDate = view.tab !in view.alt
    if (byDate) {
        return entries.sortedWith(compareBy<Entry> { it.date ?: "9999" }.thenBy { it.album.title.lowercase() })
            .mapIndexed { i, e -> card(e.album, "d$i", line(e)) }
    }
    val order = view.page.sections.map { it.id } + DISCOGRAPHY_GROUPS
    val kinds = entries.map { it.kind }.distinct().sortedBy { k -> order.indexOf(k).let { if (it < 0) Int.MAX_VALUE else it } }
    val out = ArrayList<SRow>()
    out += SRow.KindChips(kinds.map { it to label(it) }, "kinds")
    for (k in kinds) {
        val folded = k in view.collapsed
        out += SRow.Heading(label(k), "k-$k", kind = k, folded = folded)
        if (folded) continue
        entries.filter { it.kind == k }.sortedBy { it.date ?: "9999" }.forEachIndexed { i, e ->
            card(e.album, "k-$k-$i", listOfNotNull(yearOf(e.date)).joinToString()).let { out += it }
        }
    }
    return out
}

private val DISCOGRAPHY_GROUPS = listOf("singles", "albums", "compilations", "soundtracks", "other")

private fun kindLabel(view: SeriesView, kind: String): String =
    view.page.sections.firstOrNull { it.id == kind }?.title ?: when (kind) {
        "singles", "single" -> SeriesStrings.singles
        "albums", "album" -> SeriesStrings.albums
        "compilations", "compilation" -> SeriesStrings.compilations
        "soundtracks", "soundtrack" -> SeriesStrings.soundtracks
        else -> SeriesStrings.other
    }

/** Kind names read once from the resources (the lists are built outside composition). */
internal object SeriesStrings {
    var singles = "Singles"
    var albums = "Albums"
    var compilations = "Compilations"
    var soundtracks = "Soundtracks"
    var other = "Other"
}

/** The page searched: the songs (each once) and releases of every tab whose names match. */
private fun searchRows(view: SeriesView, query: String): List<SRow> {
    val q = fold(query)
    val qKey = com.music.bitchord.data.catalog.CatalogSearch.key(query)
    val qLoose = com.music.bitchord.data.catalog.CatalogSearch.loose(qKey)
    fun matches(text: String): Boolean {
        if (q.isNotEmpty() && q in fold(text)) return true
        if (qKey.isEmpty()) return false
        val k = com.music.bitchord.data.catalog.CatalogSearch.key(text)
        if (qKey in k) return true
        if (qLoose != null) {
            val l = com.music.bitchord.data.catalog.CatalogSearch.loose(k)
            if (l != null && qLoose in l) return true
        }
        return false
    }
    val seen = HashSet<String>()
    val songs = ArrayList<SRow>()
    val cards = ArrayList<SRow>()
    for (section in view.page.sections) {
        val items = (view.content[section.id] as? UiState.Success)?.data ?: continue
        items.forEachIndexed { i, item ->
            when (item) {
                is Item.Track -> if (listOfNotNull(item.title, item.titleJp, item.subtitle, item.release?.title, item.slot).any(::matches) && seen.add(item.key)) {
                    songs += SRow.Song(item, null, "q-${section.id}-$i")
                }
                is Item.Album -> if (listOfNotNull(item.title, item.titleJp).any(::matches) && seen.add(item.id)) {
                    cards += card(item, "q-${section.id}-$i", item.subtitle)
                }
                else -> Unit
            }
        }
    }
    return songs + cards
}

private fun fold(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
    .replace(NameText.MARKS, "").lowercase()

// ── Rows ─────────────────────────────────────────────────────────────────

@Composable
private fun Loading(palette: ArtworkPalette) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = palette.accent)
    }
}

@Composable
private fun HeadingRow(row: SRow.Heading, palette: ArtworkPalette, onClick: (() -> Unit)?) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(start = GUTTER, end = GUTTER, top = if (row.level == 1) 14.dp else 10.dp, bottom = if (row.level == 1) 8.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The game or series under its saga's name, and its season under that: each smaller.
        val style = when (row.level) {
            1 -> MaterialTheme.typography.headlineSmall
            2 -> MaterialTheme.typography.titleMedium
            else -> MaterialTheme.typography.titleSmall
        }
        Text(row.text, style = style, color = if (row.level < 3) palette.onBackground else palette.onBackgroundVariant, modifier = Modifier.weight(1f))
        if (onClick != null) {
            Icon(if (row.folded) Icons.Rounded.ExpandMore else Icons.Rounded.ExpandLess, contentDescription = null, tint = palette.onBackgroundVariant)
        }
    }
}

/** A release as Spotify lists a discography: a large cover, its name and what it is under it. */
@Composable
private fun AlbumCard(row: SRow.Card, cover: String?, palette: ArtworkPalette, jp: Boolean, onPick: () -> Unit, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().combinedClickable(onLongClick = onPick, onClick = onClick).padding(horizontal = GUTTER, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(cover, 96.dp, palette, onPick)
        Column(Modifier.padding(start = 16.dp).weight(1f)) {
            Text(
                if (jp && row.titleJp != null) row.titleJp else row.title,
                color = palette.onBackground, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (row.line.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(row.line, color = palette.onBackgroundVariant, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * The header of a release's songs in the songs view: its cover (opens it), its name — tapped,
 * it and its songs' names in Japanese script — and its artist and year.
 */
@Composable
private fun AlbumHeader(row: SRow.AlbumHead, cover: String?, palette: ArtworkPalette, jp: Boolean, onName: () -> Unit, onPick: () -> Unit, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = GUTTER, end = GUTTER, top = 16.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.combinedClickable(onLongClick = onPick, onClick = onOpen)) { Cover(cover, 64.dp, palette, onPick) }
        Column(
            Modifier
                .padding(start = 14.dp)
                .weight(1f)
                .clickable(enabled = row.release.titleJp != null, onClick = onName),
        ) {
            Text(
                if (jp && row.release.titleJp != null) row.release.titleJp else row.release.title,
                color = palette.onBackground, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (row.line.isNotBlank()) {
                Text(row.line, color = palette.onBackgroundVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun albumPage(page: SeriesV3.Page, r: SeriesV3.Release, ytmBrowseId: String?): String = ytmBrowseId ?: "${page.browseId}#album/${r.id}"

private fun refsOf(page: SeriesV3.Page, r: SeriesV3.Release, ytmBrowseId: String?): List<String> =
    ReleaseCovers.refs("${page.kind}/${page.id}", r.id, r.title, r.titleJp, r.type, r.date) + listOfNotNull(ytmBrowseId)

/** The cover of a release of the page: picked, the catalogue's, or found for it. */
@Composable
private fun releaseCover(page: SeriesV3.Page, r: SeriesV3.Release, ytmBrowseId: String?): String? {
    val refs = remember(page, r, ytmBrowseId) { refsOf(page, r, ytmBrowseId) }
    return rememberReleaseCover(albumPage(page, r, ytmBrowseId), refs, r.cover, emptyList(), ytmBrowseId)
}

private fun inherited(page: SeriesV3.Page, t: Item.Track, song: Song): Song {
    val r = t.release ?: return song
    if (!song.thumbnailUrl.isNullOrBlank()) return song
    return ReleaseCovers.inherit(song, ReleaseCovers.urlOf(refsOf(page, r, null)) ?: r.cover ?: FoundCovers.known(albumPage(page, r, null)))
}

private fun pickCover(page: SeriesV3.Page, r: SeriesV3.Release, artist: String, ytmBrowseId: String?) =
    CoverPicker.openRelease(CoverPicker.Release(albumPage(page, r, ytmBrowseId), r.title, refsOf(page, r, ytmBrowseId)), artist, emptyList())

/** With no [url], a button to pick one. */
@Composable
private fun Cover(url: String?, size: androidx.compose.ui.unit.Dp, palette: ArtworkPalette, onPick: () -> Unit) {
    Box(Modifier.size(size).clip(RoundedCornerShape(6.dp)).background(palette.elevated)) {
        if (url != null) {
            AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        } else {
            Box(Modifier.matchParentSize().clickable(onClick = onPick), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = stringResource(R.string.album_change_cover), tint = palette.onBackgroundVariant)
            }
        }
    }
}

/** A row that isn't a song to play: a video, a missing song. */
@Composable
private fun InfoRow(image: String?, title: String, subtitle: String, palette: ArtworkPalette, modifier: Modifier, wide: Boolean = false, onClick: (() -> Unit)?) {
    Row(
        modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = GUTTER, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(width = if (wide) 96.dp else 56.dp, height = if (wide) 54.dp else 56.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(palette.elevated),
        ) {
            if (image != null) AsyncImage(model = image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(title, color = palette.onBackground, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) {
                Text(subtitle, color = palette.onBackgroundVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    Spacer(Modifier.width(0.dp))
}
