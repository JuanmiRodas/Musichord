package com.music.bitchord.ui.components

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.session.MediaController
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.catalog.SeriesEdits
import com.music.bitchord.data.catalog.SeriesEdits.Use
import com.music.bitchord.data.catalog.SeriesShelf
import com.music.bitchord.data.catalog.SeriesV3
import com.music.bitchord.data.catalog.SeriesV3.Item
import com.music.bitchord.data.catalog.SongSeries
import com.music.bitchord.data.catalog.ThemeEdits
import com.music.bitchord.data.model.ROW_ART_PX
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** BitChord Audio: the windows of [SeriesEditor], one over another as they are opened. */
@Composable
fun SeriesEditorHost(controller: MediaController?) {
    val pick by SeriesEditor.pick.collectAsStateWithLifecycle()
    val edit by SeriesEditor.edit.collectAsStateWithLifecycle()
    val choose by SeriesEditor.choose.collectAsStateWithLifecycle()
    val notice by SeriesEditor.notice.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(notice) {
        val (text, what) = notice ?: return@LaunchedEffect
        Toast.makeText(context, context.getString(text, what), Toast.LENGTH_SHORT).show()
        SeriesEditor.notice.value = null
    }
    if (pick == null && edit == null && choose == null) return

    // The app's own music stops while a song is listened to here, and goes on when this is closed.
    val stopped = remember { mutableStateOf(false) }
    val preview = remember {
        SongPreview(context.applicationContext) {
            if (controller?.isPlaying == true) { controller.pause(); stopped.value = true }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            preview.release()
            if (stopped.value) controller?.play()
        }
    }
    LaunchedEffect(preview.playing) {
        while (preview.playing) { preview.tick(); delay(250) }
    }

    edit?.let { e ->
        androidx.compose.runtime.key(e) {
            ThemesEditor(e, preview, onOpenPage = { id, title -> SeriesEditor.edit.value = null; SeriesEditor.open?.invoke(id, title) }) { SeriesEditor.edit.value = null }
        }
    }
    choose?.let { p -> SeriesChooser(p, preview) { SeriesEditor.choose.value = null } }
    pick?.let { p -> androidx.compose.runtime.key(p) { SongPicker(p, preview) { preview.stop(); SeriesEditor.pick.value = null } } }
}

// ── A song searched, listened to and chosen ──────────────────────────────

private enum class From(val label: Int) {
    ALL(R.string.series_source_all), LIBRARY(R.string.series_source_library),
    YOUTUBE(R.string.series_source_youtube), VIDEOS(R.string.series_source_videos),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SongPicker(request: SeriesEditor.Pick, preview: SongPreview, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf(request.query) }
    var from by remember { mutableStateOf(From.ALL) }
    var own by remember { mutableStateOf<List<Song>?>(null) }
    var songs by remember { mutableStateOf<List<Song>?>(null) }
    var videos by remember { mutableStateOf<List<Song>?>(null) }
    LaunchedEffect(query) {
        own = null; songs = null; videos = null
        val q = query.trim()
        if (q.isEmpty()) { own = emptyList(); songs = emptyList(); videos = emptyList(); return@LaunchedEffect }
        delay(450)
        own = withContext(Dispatchers.Default) {
            runCatching {
                ownFilesNamed(q).ifEmpty { if (q == request.query) ownFilesNamed(request.shorter) else emptyList() }.take(60)
            }.getOrDefault(emptyList())
        }
        songs = found(q, SearchFilter.SONGS)
    }
    LaunchedEffect(query, from) {
        if (from != From.VIDEOS || videos != null || query.isBlank()) return@LaunchedEffect
        delay(500)
        videos = found(query.trim(), SearchFilter.VIDEOS)
    }
    val shown = when (from) {
        From.ALL -> own.orEmpty().take(20) + songs.orEmpty()
        From.LIBRARY -> own.orEmpty()
        From.YOUTUBE -> songs.orEmpty()
        From.VIDEOS -> videos.orEmpty()
    }.distinctBy { it.videoId }
    val searching = when (from) {
        From.ALL -> own == null || songs == null
        From.LIBRARY -> own == null
        From.YOUTUBE -> songs == null
        From.VIDEOS -> videos == null
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).navigationBarsPadding().imePadding()) {
            Text(
                request.title?.let { stringResource(R.string.series_replace_title, it) } ?: stringResource(R.string.series_used_as_pick),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
            )
            val detail = if (request.title != null) request.detail?.let { stringResource(R.string.series_now_is, it) } else stringResource(R.string.series_used_as_pick_detail)
            detail?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            SearchField(query, stringResource(R.string.series_search_songs)) { query = it }
            Row(Modifier.padding(top = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                From.entries.forEach { f -> FilterChip(selected = from == f, onClick = { from = f }, label = { Text(stringResource(f.label)) }) }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 8.dp)) {
                itemsIndexed(shown, key = { _, s -> s.videoId }) { _, s ->
                    Column {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { preview.toggle(s) }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PreviewCover(s.artworkAt(ROW_ART_PX), s, preview)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(s.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                val mine = WebDavConfig.isWebDavId(s.videoId)
                                Text(
                                    listOfNotNull(
                                        s.artist.takeIf { it.isNotBlank() }, s.albumName?.takeIf { it.isNotBlank() }, s.durationText,
                                        if (mine) s.sourceQuality else null,
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    stringResource(if (mine) R.string.series_source_library else R.string.series_source_youtube),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            FilledTonalButton(onClick = { onDismiss(); request.onPick(s) }) { Text(stringResource(R.string.series_use_song)) }
                        }
                        PreviewBar(s, preview)
                    }
                }
                if (searching) item(key = "searching") { Working() }
                else if (shown.isEmpty()) item(key = "none") {
                    Text(stringResource(R.string.series_no_songs_found), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 20.dp))
                }
            }
        }
    }
}

private suspend fun found(query: String, filter: SearchFilter): List<Song> =
    YtMusicRepository.search(query, filter).getOrNull().orEmpty().mapNotNull {
        when (it) {
            is SearchResult.Track -> it.song
            is SearchResult.TopTrack -> it.song
            else -> null
        }
    }.distinctBy { it.videoId }

@Composable
private fun SearchField(value: String, hint: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        placeholder = { Text(hint) },
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = if (value.isEmpty()) null else ({ IconButton(onClick = { onChange("") }) { Icon(Icons.Rounded.Close, null) } }),
        shape = RoundedCornerShape(28.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    )
}

/** A song's cover with the button that plays it here. */
@Composable
private fun PreviewCover(cover: String?, song: Song?, preview: SongPreview) {
    Box(
        Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .then(if (song != null) Modifier.clickable { preview.toggle(song) } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (cover != null) AsyncImage(model = cover, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        if (song == null) {
            if (cover == null) Icon(Icons.Rounded.MusicNote, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Box
        }
        Box(Modifier.size(30.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
            val here = preview.id == song.videoId
            if (here && preview.loading) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
            else Icon(
                if (here && preview.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                stringResource(R.string.series_preview), tint = Color.White, modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** Under the song being listened to: where it is, to go to any part of it. */
@Composable
private fun PreviewBar(song: Song, preview: SongPreview) {
    if (preview.id != song.videoId) return
    if (preview.failed) {
        Text(stringResource(R.string.series_preview_failed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 64.dp, bottom = 6.dp))
        return
    }
    val total = preview.durationMs
    Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(clock(preview.positionMs), style = MaterialTheme.typography.labelSmall)
        Slider(
            value = if (total > 0) (preview.positionMs.toFloat() / total).coerceIn(0f, 1f) else 0f,
            onValueChange = { if (total > 0) preview.seekTo((it * total).toLong()) },
            enabled = total > 0,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp).height(32.dp),
        )
        Text(clock(total), style = MaterialTheme.typography.labelSmall)
    }
}

private fun clock(ms: Long): String = (ms / 1000).let { "${it / 60}:${"%02d".format(it % 60)}" }

@Composable
private fun Working() {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp) }
}

// ── "Used as…": the series ───────────────────────────────────────────────

private class SeriesRow(val series: String, val title: String, val detail: String?, val image: String?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeriesChooser(placing: SeriesEditor.Placing, preview: SongPreview, onDismiss: () -> Unit) {
    var query by remember(placing) { mutableStateOf("") }
    var creating by remember(placing) { mutableStateOf(false) }
    val shelf by SeriesShelf.shelf.collectAsStateWithLifecycle()
    var found by remember(placing) { mutableStateOf<List<SeriesRow>?>(null) }
    var own by remember(placing) { mutableStateOf<SeriesRow?>(null) }
    LaunchedEffect(placing) {
        own = runCatching { SongSeries.of(placing.song) }.getOrNull()?.let { t -> SeriesRow(t.page.removePrefix(SeriesCatalog.PREFIX), t.title, null, SeriesCatalog.entryOf(t.page)?.let { it.icon ?: it.image }) }
        SeriesShelf.refresh()
    }
    LaunchedEffect(query) {
        if (query.isBlank()) { found = null; return@LaunchedEffect }
        delay(150)
        found = SeriesCatalog.searchTyped(query, 40).filter { it.kind != "artists" }
            .map { SeriesRow("${it.kind}/${it.slug}", it.title, it.detail, it.icon ?: it.image) }.distinctBy { it.series }
    }
    val rows = found ?: (listOfNotNull(own) + shelf.all.map { SeriesRow(it.browseId.removePrefix(SeriesCatalog.PREFIX), it.title, null, it.image) }).distinctBy { it.series }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).navigationBarsPadding().imePadding()) {
            Text(stringResource(R.string.series_used_as_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text("${placing.song.title} · ${placing.song.artist}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            SearchField(query, stringResource(R.string.series_find)) { query = it }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 8.dp)) {
                item(key = "create") {
                    val name = query.trim()
                    ListRow(null, if (name.isEmpty()) stringResource(R.string.series_create) else stringResource(R.string.series_create_named, name), null, adds = true) { creating = true }
                }
                itemsIndexed(rows, key = { _, r -> r.series }) { _, r ->
                    ListRow(r.image, r.title, r.detail) { onDismiss(); SeriesEditor.edit.value = SeriesEditor.Edit(r.series, placing) }
                }
            }
        }
    }
    if (creating) NewPageDialog(query.trim(), placing, onDone = { creating = false; onDismiss() }) { creating = false }
}

@Composable
private fun ListRow(image: String?, title: String, detail: String?, adds: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            if (adds) Icon(Icons.Rounded.Add, null, tint = MaterialTheme.colorScheme.primary)
            else if (image != null) AsyncImage(model = image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (adds) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

/** A page that doesn't exist yet: its name and kind, then where the song goes in it. */
@Composable
private fun NewPageDialog(name: String, placing: SeriesEditor.Placing, onDone: () -> Unit, onDismiss: () -> Unit) {
    var title by remember { mutableStateOf(name) }
    var japanese by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("anime") }
    var placed by remember { mutableStateOf(false) }
    if (placed) {
        PlaceDialog(null, emptyList(), PlaceStart(Use.OPENING, show = null, slot = null, episodes = null), onDismiss = { placed = false }) { use, _, slot, episodes ->
            SeriesEditor.create(kind, title.trim(), japanese, placing, use, slot, episodes)
            onDone()
        }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.series_create_title)) },
        text = {
            Column {
                OutlinedTextField(title, { title = it }, label = { Text(stringResource(R.string.series_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(japanese, { japanese = it }, label = { Text(stringResource(R.string.series_name_japanese)) }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(kind == "anime", { kind = "anime" }, { Text(stringResource(R.string.series_kind_anime)) })
                    FilterChip(kind == "games", { kind = "games" }, { Text(stringResource(R.string.series_kind_game)) })
                }
            }
        },
        confirmButton = { TextButton(enabled = title.isNotBlank(), onClick = { placed = true }) { Text(stringResource(R.string.series_next)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

// ── Where a song goes ────────────────────────────────────────────────────

private class PlaceStart(val use: Use, val show: String?, val slot: String?, val episodes: String?)

/**
 * Opening, ending, insert song or main theme (a film's song stays one, with its label), its number, its season and its episodes. [tracks]: what the page has now, to
 * give the next number and to say when one is taken ([own]: the song being moved, which isn't).
 */
@Composable
private fun PlaceDialog(
    page: SeriesV3.Page?,
    tracks: List<Item.Track>,
    start: PlaceStart,
    own: Item.Track? = null,
    onDismiss: () -> Unit,
    onDone: (use: Use, show: String?, slot: String, episodes: String?) -> Unit,
) {
    var use by remember { mutableStateOf(start.use) }
    var show by remember { mutableStateOf(start.show) }
    var episodes by remember { mutableStateOf(start.episodes.orEmpty()) }
    // "OP-SNES", "Theme": a label that isn't a number is written as it is.
    val free = start.use == Use.MOVIE || start.slot != null && !Regex("(OP|ED|IN|MAIN)\\d+").matches(start.slot)
    var label by remember { mutableStateOf(start.slot.orEmpty()) }
    fun next(): String = ThemeEdits.nextNumber(use.prefix.orEmpty(), tracks.filter { it.place?.show == show && it.place?.section != SeriesEdits.MOVIES }.map { it.slot }).toString()
    var number by remember { mutableStateOf(start.slot?.takeIf { !free }?.dropWhile { !it.isDigit() } ?: next()) }
    var typed by remember { mutableStateOf(start.slot != null) }
    val slot = if (free) label.trim() else use.prefix.orEmpty() + (number.toIntOrNull() ?: 0)
    val valid = if (free) slot.isNotEmpty() else (number.toIntOrNull() ?: 0) > 0
    val taken = tracks.firstOrNull { it !== own && it.place?.show == show && it.slot == slot && (start.use == Use.MOVIE) == (it.place?.section == SeriesEdits.MOVIES) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (valid) SeriesEditor.labelOf(slot, page?.title.orEmpty()).trimEnd(' ', '·') else page?.title.orEmpty()) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (!free) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Use.entries.filter { it.prefix != null }.forEach { u ->
                        FilterChip(use == u, { use = u; if (!typed) number = next() }, { Text(stringResource(SeriesEditor.nameOf(u))) })
                    }
                }
                val shows = page?.shows.orEmpty()
                if (shows.size > 1 && start.use != Use.MOVIE) {
                    Text(stringResource(R.string.series_season), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 10.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        shows.forEach { s -> FilterChip(show == s.id, { show = s.id; if (!typed) number = next() }, { Text(s.title, maxLines = 1) }) }
                    }
                }
                if (free) OutlinedTextField(label, { label = it }, label = { Text(stringResource(R.string.series_label)) }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                else OutlinedTextField(
                    number, { v -> number = v.filter(Char::isDigit).take(3); typed = true },
                    label = { Text(stringResource(R.string.series_number)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                OutlinedTextField(episodes, { episodes = it }, label = { Text(stringResource(R.string.series_episodes)) }, placeholder = { Text("1-26") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                if (taken != null) Text(
                    stringResource(R.string.series_slot_taken, slot, taken.title),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = { onDone(use, show, slot, episodes.trim().ifEmpty { null }) }) { Text(stringResource(R.string.series_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

// ── The editor of a page ─────────────────────────────────────────────────

private class Themes(val page: SeriesV3.Page, val sections: List<Pair<String, List<Item.Track>>>) {
    val all = sections.flatMap { it.second }
}

/** A song to be added: as the catalog writes it, and as what. */
private class Adding(val json: org.json.JSONObject, val use: Use)

@Composable
private fun ThemesEditor(request: SeriesEditor.Edit, preview: SongPreview, onOpenPage: (String, String) -> Unit, onClose: () -> Unit) {
    val (kind, id) = remember(request) { request.series.split('/', limit = 2).let { it[0] to it.getOrElse(1) { "" } } }
    var version by remember { mutableIntStateOf(0) }
    var themes by remember { mutableStateOf<Themes?>(null) }
    var failed by remember { mutableStateOf(false) }
    var placing by remember { mutableStateOf(request.placing) }
    LaunchedEffect(Unit) { SeriesEdits.changed.collect { if (it == request.series) version++ } }
    LaunchedEffect(version) {
        val read = withContext(Dispatchers.IO) {
            runCatching { SeriesV3.page(kind, id)?.let { Themes(it, SeriesV3.placed(it).map { (id, list) -> id to list.filter { t -> t.place != null } }) } }.getOrNull()
        }
        if (read != null) themes = read else if (themes == null) failed = true
    }
    var adding by remember { mutableStateOf<Adding?>(null) }
    var moving by remember { mutableStateOf<Item.Track?>(null) }
    var replacing by remember { mutableStateOf<Item.Track?>(null) }
    val context = LocalContext.current

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                val t = themes
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(R.string.cancel)) }
                    Column(Modifier.weight(1f).padding(start = 4.dp)) {
                        Text(t?.page?.title.orEmpty(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(stringResource(R.string.series_edit_themes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (t != null && remember(t) { SeriesEdits.canUndo(request.series) }) {
                        TextButton(onClick = { SeriesEdits.undo(t.page) }) { Text(stringResource(R.string.series_undo)) }
                    }
                    if (t != null) TextButton(onClick = { onOpenPage(t.page.browseId, t.page.title) }) { Text(stringResource(R.string.series_open_page)) }
                }
                placing?.let { p ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer).padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.series_placing, p.song.title), color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        IconButton(onClick = { placing = null }) { Icon(Icons.Rounded.Close, stringResource(R.string.cancel), tint = MaterialTheme.colorScheme.onSecondaryContainer) }
                    }
                }
                when {
                    failed -> Text(stringResource(R.string.series_section_unavailable), modifier = Modifier.padding(24.dp))
                    t == null -> Working()
                    else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 8.dp, bottom = 32.dp)) {
                        // An ending of a page in sagas is among its openings: each goes under its own name.
                        for (use in Use.entries) {
                            val list = t.all.filter { SeriesEditor.useOf(it) == use }
                            // A film's songs are changed here; a new one is proposed by «Vincular con su serie», which knows the film.
                            if (use == Use.MOVIE && list.isEmpty()) continue
                            item(key = "head-$use") {
                                Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        stringResource(shelfOf(use)) + " · ${list.size}",
                                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                                    )
                                    if (use != Use.MOVIE) FilledTonalButton(onClick = {
                                        val p = placing
                                        if (p != null) adding = Adding(p.json, use)
                                        else SeriesEditor.pick.value = SeriesEditor.Pick(
                                            SeriesEditor.labelOf(context.getString(SeriesEditor.nameOf(use)), t.page.title), null, "", "",
                                        ) { song -> SeriesEditor.json(song, sameRecording = false) { adding = Adding(it, use) } }
                                    }) {
                                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(addOf(use)))
                                    }
                                }
                            }
                            if (list.isEmpty()) item(key = "none-$use") {
                                Text(stringResource(R.string.series_none_yet), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
                            }
                            val seasons = list.map { it.show }.distinct().size > 1
                            itemsIndexed(list, key = { i, track -> "$use-$i-${track.key}" }) { i, track ->
                                if (seasons && (i == 0 || list[i - 1].show != track.show)) {
                                    Text(t.page.showTitle(track.show).orEmpty(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
                                }
                                ThemeRow(
                                    track, preview,
                                    onTap = placing?.let { { replacing = track } },
                                    onReplace = { SeriesEditor.replace(t.page, track) },
                                    onMove = { moving = track },
                                    onRemove = {
                                        track.place?.let { SeriesEdits.remove(t.page, it) }
                                        SeriesEditor.notice.value = R.string.series_removed to SeriesEditor.labelOf(track.slot, track.title)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        // Within this window, so they come up over it.
        val t = themes
        if (t != null) {
            adding?.let { a ->
                val here = t.all.filter { SeriesEditor.useOf(it) == a.use }
                PlaceDialog(t.page, t.all, PlaceStart(a.use, SeriesEditor.seasonFor(t.page, here.ifEmpty { t.all.filter { it.place?.section != SeriesEdits.MOVIES } }), null, null), onDismiss = { adding = null }) { use, show, slot, episodes ->
                    SeriesEdits.add(t.page, SeriesEdits.sectionFor(t.page, use), show, slot, episodes, a.json)
                    SeriesEditor.done(slot, t.page.title)
                    adding = null
                    placing = null
                }
            }
            moving?.let { track ->
                val place = track.place
                if (place == null) moving = null
                else PlaceDialog(
                    t.page, t.all, PlaceStart(SeriesEditor.useOf(track), place.show, track.slot, place.entry.optString("episodes").takeIf { it != "null" }),
                    own = track, onDismiss = { moving = null },
                ) { use, show, slot, episodes ->
                    // A label of its own ("Theme") stays in the list it was in.
                    val section = if (use == SeriesEditor.useOf(track)) place.section else SeriesEdits.sectionFor(t.page, use)
                    SeriesEdits.move(t.page, place, section, show, slot, episodes)
                    moving = null
                }
            }
            replacing?.let { track ->
                val p = placing
                if (p == null) replacing = null
                else AlertDialog(
                    onDismissRequest = { replacing = null },
                    text = { Text(stringResource(R.string.series_replace_confirm, track.slot.orEmpty(), track.title, p.song.title)) },
                    confirmButton = {
                        TextButton(onClick = {
                            track.place?.let { SeriesEdits.replace(t.page, it, p.json) }
                            SeriesEditor.done(track.slot, t.page.title)
                            replacing = null
                            placing = null
                        }) { Text(stringResource(R.string.series_replace)) }
                    },
                    dismissButton = { TextButton(onClick = { replacing = null }) { Text(stringResource(R.string.cancel)) } },
                )
            }
        }
    }
}

private fun shelfOf(use: Use): Int = when (use) {
    Use.OPENING -> R.string.series_shelf_openings
    Use.ENDING -> R.string.series_shelf_endings
    Use.INSERT -> R.string.series_shelf_inserts
    Use.THEME -> R.string.series_shelf_main
    Use.MOVIE -> R.string.series_shelf_movies
}

private fun addOf(use: Use): Int = when (use) {
    Use.OPENING -> R.string.series_add_opening
    Use.ENDING -> R.string.series_add_ending
    else -> R.string.series_add_song
}

@Composable
private fun ThemeRow(track: Item.Track, preview: SongPreview, onTap: (() -> Unit)?, onReplace: () -> Unit, onMove: () -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { if (onTap != null) onTap() else track.song?.let(preview::toggle) ?: onReplace() }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                track.slot.orEmpty(), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(58.dp),
            )
            PreviewCover(track.cover, track.song, preview)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(
                    track.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (track.song != null) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    listOfNotNull(track.subtitle.takeIf { it.isNotBlank() }, track.song?.durationText).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (onTap != null) Icon(Icons.Rounded.SwapHoriz, stringResource(R.string.series_replace), tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(12.dp))
            else {
                IconButton(onClick = onReplace) { Icon(Icons.Rounded.SwapHoriz, stringResource(R.string.series_replace_song)) }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, null) }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem({ Text(stringResource(R.string.series_replace_song)) }, onClick = { menu = false; onReplace() })
                        DropdownMenuItem({ Text(stringResource(R.string.series_place_edit)) }, onClick = { menu = false; onMove() })
                        DropdownMenuItem({ Text(stringResource(R.string.series_place_remove)) }, onClick = { menu = false; onRemove() })
                    }
                }
            }
        }
        track.song?.let { PreviewBar(it, preview) }
    }
}
