package com.music.bitchord.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.catalog.SeriesV3
import com.music.bitchord.data.covers.CoverOverrides
import com.music.bitchord.data.covers.CoverSearch
import com.music.bitchord.data.covers.CoverSources
import com.music.bitchord.data.covers.CoverWriter
import com.music.bitchord.data.covers.OfflineCovers
import com.music.bitchord.data.covers.ReleaseCovers
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.AlbumSources
import com.music.bitchord.data.sources.ArtistLinks
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.PreferredSource
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** BitChord Audio: raised from the player's cover button. */
object CoverPicker {
    private val _song = MutableStateFlow<Song?>(null)
    val song: StateFlow<Song?> = _song.asStateFlow()

    /** Set when opened for a chosen set of songs (an album page, a selection): those, all ticked. */
    @Volatile
    var songs: List<Song>? = null
        private set

    /**
     * Set when opened for a release (an album, a single): the cover picked is that release's
     * ([com.music.bitchord.data.covers.ReleaseCovers]), its songs' only when asked for.
     */
    class Release(val browseId: String, val title: String, val refs: List<String>)

    @Volatile
    var release: Release? = null
        private set

    fun open(song: Song) { release = null; songs = null; _song.value = song }

    /** For the release page [browseId], or an album of the phone with no page (null). */
    fun openRelease(browseId: String?, title: String, of: List<Song>) {
        val id = browseId ?: "local:$title"
        openRelease(Release(id, title, listOfNotNull(ReleaseCovers.idOf(id), ReleaseCovers.folderRef(title, of))), of.firstOrNull()?.artist.orEmpty(), of)
    }

    /** [of] empty: read from the catalogue when the release is one of a series page. */
    fun openRelease(which: Release, artist: String, of: List<Song>) {
        release = which
        songs = of
        // What the covers are searched by: the release, not one of its songs.
        _song.value = Song(videoId = "release:" + which.browseId, title = which.title, artist = artist, thumbnailUrl = null, albumName = which.title)
    }

    /** For several songs at once — the first one's covers are offered, all of them get the pick. */
    fun open(many: List<Song>) {
        val first = many.firstOrNull() ?: return
        release = null
        songs = many
        _song.value = first
    }

    fun close() { release = null; songs = null; _song.value = null }
}

/**
 * BitChord Audio: every cover on offer for a song ([CoverSources]) to pick
 * from; then which songs of its album get it too (none to start with: they keep
 * theirs), and whether it is also written into your pCloud files (ticked). For a
 * release, the cover is the release's, and its songs are left as they are unless
 * that is ticked.
 */
@Composable
fun CoverPickerDialog(song: Song, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var covers by remember(song.videoId) { mutableStateOf<List<CoverSources.Cover>>(emptyList()) }
    val broken = remember(song.videoId) { mutableStateListOf<String>() }
    val release = remember(song.videoId) { CoverPicker.release }
    var refs by remember(song.videoId) { mutableStateOf(release?.refs.orEmpty()) }
    var forSongs by remember(song.videoId) { mutableStateOf(release == null) }
    val current = remember(song.videoId) { if (release != null) ReleaseCovers.sourceOf(release.refs) else CoverOverrides.get(song) }
    var picked by remember(song.videoId) { mutableStateOf(current) }
    var albumSongs by remember(song.videoId) { mutableStateOf<List<Song>>(emptyList()) }
    val chosen = remember(song.videoId) { mutableStateListOf<String>() }
    var saveToFiles by remember(song.videoId) { mutableStateOf(true) }

    LaunchedEffect(song.videoId) {
        val given = CoverPicker.songs
        // A release of a series page: its songs, and all it is known by, as the catalogue has them.
        val listed = release?.let { ReleaseCovers.seriesAlbum(it.browseId) }?.let { (kind, page, id) ->
            withContext(Dispatchers.IO) { runCatching { SeriesV3.album(kind, page, id) }.getOrNull() }?.also { (o, _) ->
                val (title, titleJp) = SeriesV3.names(o.optJSONObject("names"), o.optString("title").ifBlank { release.title })
                refs = (refs + ReleaseCovers.refs("$kind/$page", id, title, titleJp, o.optString("type"), o.optString("date"), o.optString("folder"))).distinct()
            }?.second
        }
        albumSongs = listed ?: given?.filter { it.videoId != song.videoId }
            ?: withContext(Dispatchers.Default) { albumOf(song) }
        chosen.clear()
        // Several songs chosen, or a release's once asked for: all of them. A song's album keeps its own.
        if (given != null) albumSongs.forEach { chosen += it.videoId }
    }
    // BitChord Audio: the names searched by, one spelling a line — romaji and Japanese each a
    // search of its own, as the lyrics search has them — changed and searched again at will.
    var titles by remember(song.videoId) { mutableStateOf("") }
    var artists by remember(song.videoId) { mutableStateOf("") }
    var touched by remember(song.videoId) { mutableStateOf(false) }
    // Another search each time, also with the same names: one that failed can be tried again.
    var round by remember(song.videoId) { mutableStateOf(0) }
    var searching by remember(song.videoId) { mutableStateOf(true) }
    var webCovers by remember(song.videoId) { mutableStateOf<List<CoverSources.Cover>>(emptyList()) }
    var failed by remember(song.videoId) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(song.videoId, round) {
        searching = true
        covers = emptyList()
        webCovers = emptyList()
        failed = emptyList()
        if (round == 0) {
            val own = CoverSources.namesOf(song)
            if (!touched) {
                titles = own.titles.joinToString("\n")
                artists = own.artists.joinToString("\n")
            }
        }
        val names = CoverSearch.Names(titles.lines(), artists.lines())
        coroutineScope {
            val screen = this
            // As each search answers, in the order they come: nothing moves under a finger.
            launch {
                CoverSources.find(
                    app, song, names,
                    onFailed = { place -> screen.launch(Dispatchers.Main) { failed = failed + place } },
                    onFound = { found -> screen.launch(Dispatchers.Main) { covers = (covers + found).distinctBy { it.url } } },
                )
            }
            launch {
                webCovers = CoverSources.fromWeb(names, onFailed = { place -> screen.launch(Dispatchers.Main) { failed = failed + place } })
            }
        }
        searching = false
    }
    // BitChord Audio: the covers in the album's other files, beside the search's.
    var albumCovers by remember(song.videoId) { mutableStateOf<List<CoverSources.Cover>>(emptyList()) }
    LaunchedEffect(albumSongs) {
        if (albumSongs.isNotEmpty()) albumCovers = runCatching { CoverSources.fromAlbumFiles(app, albumSongs) }.getOrDefault(emptyList())
    }
    // BitChord Audio: each picture's real size, read from its header (and its weight).
    val probes = remember(song.videoId) { mutableStateMapOf<String, CoverSources.Probe>() }
    val allCovers = (covers + albumCovers + webCovers).distinctBy { it.url }
    LaunchedEffect(allCovers.size) {
        val todo = allCovers.filter { it.width == null }.map { it.url }.filter { it !in probes }
        todo.chunked(6).forEach { batch ->
            batch.map { u -> launch { CoverSources.probe(u)?.let { probes[u] = it } } }.forEach { it.join() }
        }
    }

    // BitChord Audio: a shop's picture is often refused outside its own pages: what is then
    // used is the copy the image search keeps. Known before the cover can be applied.
    val usable = remember(song.videoId) { mutableStateMapOf<String, String>() }
    var checking by remember(song.videoId) { mutableStateOf<String?>(null) }
    fun pick(c: CoverSources.Cover) {
        picked = c.url
        val copy = c.thumb
        if (!c.web || copy == null || c.url in usable) return
        checking = c.url
        scope.launch {
            val answers = CoverSources.probe(c.url)?.width != null
            usable[c.url] = if (answers) c.url else copy
            if (checking == c.url) checking = null
        }
    }

    fun applyCover() {
        val url = picked?.let { usable[it] ?: it } ?: return
        if (release != null) {
            val known = refs
            CoroutineScope(Dispatchers.IO + com.music.bitchord.data.JobCost("CoverPickerDialog")).launch {
                val kept = ReleaseCovers.set(known, release.title, url)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(app, if (kept) R.string.cover_release_set else R.string.cover_release_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        val targets = listOfNotNull(song.takeIf { release == null }) + albumSongs.filter { forSongs && it.videoId in chosen }
        if (targets.isEmpty()) {
            onDismiss()
            return
        }
        // BitChord Audio: also on the copies the song is shown as — the file of yours that
        // plays in its place, on its own album ("Guapa" under a YouTube single). Set only on
        // the song, the cover never showed where that copy stands in for it, and came "back".
        CoverOverrides.set(withCopies(targets), url)
        if (saveToFiles && com.music.bitchord.data.settings.AppSettings.meteredConnection.value != false) {
            // On mobile data (or offline): written into the files later, on Wi-Fi.
            CoroutineScope(Dispatchers.IO + com.music.bitchord.data.JobCost("CoverPickerDialog")).launch {
                val files = targets.flatMap { CoverSources.filesOf(it).take(1) }.distinctBy { it.videoId }
                com.music.bitchord.data.covers.PendingCoverWrites.add(files.map { it.videoId }, url)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        app,
                        if (files.isEmpty()) app.getString(R.string.cover_no_files) else app.getString(R.string.cover_saved_later, files.size),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        } else if (saveToFiles) {
            CoroutineScope(Dispatchers.IO + com.music.bitchord.data.JobCost("CoverPickerDialog")).launch {
                val image = CoverWriter.fetch(url)
                val files = targets.flatMap { CoverSources.filesOf(it).take(1) }.distinctBy { it.videoId }
                var saved = 0
                val notes = ArrayList<String>()
                if (image != null) {
                    for (f in files) {
                        when (val r = runCatching { CoverWriter.saveInto(app, f, image) }.getOrElse { CoverWriter.Outcome.Failed(it.message ?: "error") }) {
                            CoverWriter.Outcome.Saved -> saved++
                            is CoverWriter.Outcome.Skipped -> notes += "${f.title}: ${r.why}"
                            is CoverWriter.Outcome.Failed -> notes += "${f.title}: ${r.why}"
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    val text = when {
                        image == null -> app.getString(R.string.cover_download_failed)
                        files.isEmpty() -> app.getString(R.string.cover_no_files)
                        else -> app.getString(R.string.cover_saved_files, saved, files.size) +
                            notes.firstOrNull()?.let { "\n$it" }.orEmpty()
                    }
                    android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        onDismiss()
    }

    val shown = allCovers.filter { it.url !in broken }
    val yours = shown.filter { !it.web && it.source in OWN_SOURCES }
    val catalogues = shown.filter { !it.web && it.source !in OWN_SOURCES }
    val web = shown.filter { it.web }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, stringResource(R.string.close)) }
                    Column(Modifier.weight(1f).padding(start = 4.dp, end = 12.dp)) {
                        Text(stringResource(R.string.cover_title), style = MaterialTheme.typography.titleLarge)
                        Text(
                            listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(104.dp),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "terms", span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            // BitChord Audio: first the songs it is for, to tick or untick before choosing. In
                            // the same item as the search: read a moment later, they'd open above the screen's top.
                            AlsoFor(
                                release = release != null,
                                songs = albumSongs,
                                chosen = chosen,
                                forSongs = forSongs,
                                onForSongs = { forSongs = it },
                            )
                            OutlinedTextField(
                                value = titles,
                                onValueChange = { titles = it; touched = true },
                                label = { Text(stringResource(R.string.lyric_aliases_titles)) },
                                textStyle = MaterialTheme.typography.bodyLarge,
                                minLines = 2,
                                maxLines = 6,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = artists,
                                onValueChange = { artists = it; touched = true },
                                label = { Text(stringResource(R.string.lyric_aliases_artists)) },
                                textStyle = MaterialTheme.typography.bodyLarge,
                                minLines = 1,
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                stringResource(R.string.cover_names_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                onClick = { focus.clearFocus(); round++ },
                                enabled = titles.isNotBlank(),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.search_again)) }
                            if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (failed.isNotEmpty()) {
                                Text(
                                    stringResource(R.string.cover_no_answer, failed.distinct().joinToString(", ")),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            if (shown.isEmpty()) {
                                Text(stringResource(if (searching) R.string.cover_searching else R.string.cover_none), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    for ((title, list) in listOf(R.string.cover_yours to yours, R.string.cover_catalogues to catalogues, R.string.cover_web to web)) {
                        if (list.isEmpty()) continue
                        item(key = "head:$title", span = { GridItemSpan(maxLineSpan) }) {
                            Text(stringResource(title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                        }
                        items(list, key = { it.url }) { c ->
                            CoverTile(
                                c = c,
                                probe = probes[c.url],
                                selected = picked == c.url,
                                onClick = { pick(c) },
                                onBroken = { broken += c.url },
                            )
                        }
                    }
                }
                HorizontalDivider()
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    if (forSongs) Row(
                        Modifier.fillMaxWidth().clickable { saveToFiles = !saveToFiles }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = saveToFiles, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.cover_save_pcloud), style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (current != null) {
                            TextButton(onClick = {
                                if (release != null) ReleaseCovers.clear(refs)
                                if (forSongs) CoverOverrides.clear(withCopies(listOfNotNull(song.takeIf { release == null }) + albumSongs.filter { it.videoId in chosen }))
                                onDismiss()
                            }) { Text(stringResource(R.string.cover_reset)) }
                        }
                        Spacer(Modifier.weight(1f))
                        Button(onClick = { applyCover() }, enabled = picked != null && checking == null) {
                            Text(stringResource(R.string.cover_apply))
                        }
                    }
                }
            }
        }
    }
}

/** What is yours among the places covers come from: the rest are catalogues. */
private val OWN_SOURCES = setOf("pCloud", "Album file", "Album song")

/** One cover on offer: the picture, where it is from, how big it is and what of. */
@Composable
private fun CoverTile(c: CoverSources.Cover, probe: CoverSources.Probe?, selected: Boolean, onClick: () -> Unit, onBroken: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick)) {
        AsyncImage(
            // BitChord Audio: the picture itself, not a copy kept under its address.
            model = OfflineCovers.real(c.thumb ?: c.url),
            contentDescription = c.detail,
            contentScale = ContentScale.Crop,
            onError = { onBroken() },
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)) else Modifier),
        )
        val width = c.width ?: probe?.width
        val height = c.height ?: probe?.height
        val weight = probe?.bytes?.let { b -> if (b >= 1_000_000) "%.1f MB".format(b / 1_000_000.0) else "${(b / 1000).coerceAtLeast(1)} KB" }
        Text(c.source, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        listOfNotNull(if (width != null && height != null) "$width×$height" else null, weight).joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
        }
        if (c.detail.isNotBlank()) {
            Text(c.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private const val SONGS_SHOWN = 6

/** [songs] and the copies they are shown as: a cover picked, or taken off, is on all of them. */
private fun withCopies(songs: List<Song>): List<Song> = (songs + songs.flatMap { t ->
    listOfNotNull(runCatching { CoverOverrides.pickedCopyOf(t) }.getOrNull()) +
        runCatching { CoverSources.filesOf(t).take(1) }.getOrDefault(emptyList())
}).distinctBy { it.videoId }

/** The songs of the album (or release) that get the cover too: which, ticked one by one. */
@Composable
private fun AlsoFor(release: Boolean, songs: List<Song>, chosen: MutableList<String>, forSongs: Boolean, onForSongs: (Boolean) -> Unit) {
    if (songs.isEmpty()) return
    Column {
        if (release) {
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp).clickable { onForSongs(!forSongs) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = forSongs, onCheckedChange = null)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(stringResource(R.string.cover_release_songs), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.cover_release_songs_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (forSongs) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
                Text(
                    stringResource(R.string.cover_album_songs, songs.size),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    if (chosen.size == songs.size) chosen.clear()
                    else { chosen.clear(); songs.forEach { chosen += it.videoId } }
                }) {
                    Text(stringResource(if (chosen.size == songs.size) R.string.cover_none_of_them else R.string.cover_all_of_them))
                }
            }
            Text(
                stringResource(R.string.cover_album_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // A long album folded, so the covers stay near.
            var all by remember(songs) { mutableStateOf(songs.size <= SONGS_SHOWN + 2) }
            (if (all) songs else songs.take(SONGS_SHOWN)).forEach { s ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        if (s.videoId in chosen) chosen -= s.videoId else chosen += s.videoId
                    }.padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = s.videoId in chosen, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    // The cover it shows now, then its title, album and artist.
                    AsyncImage(
                        model = rememberRemoteArtworkUrl(s),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .width(40.dp)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(4.dp)),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(s.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(s.albumName?.takeIf { it.isNotBlank() }, s.artist.takeIf { it.isNotBlank() }).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (!all) TextButton(onClick = { all = true }) { Text(stringResource(R.string.song_dna_show_all, songs.size)) }
        }
    }
}

/** The other songs of [song]'s album: in your likes and library, and among your pCloud files. */
private fun albumOf(song: Song): List<Song> {
    val album = song.albumName?.takeIf { it.isNotBlank() } ?: return emptyList()
    val ownKey = PreferredSource.keyOf(song.title, song.artist)
    val mates = runCatching { AlbumSources.albumMates(song) }.getOrDefault(emptyList())
    val names = WebDavRepository.albumCredits().keys.filterTo(HashSet()) { it.isNotBlank() && OwnFileMatcher.sameAlbum(album, it) }
    val files = WebDavRepository.findAll { f ->
        (f.albumName in names) &&
            (OwnFileMatcher.sameArtist(song.artist, f.artist) || ArtistLinks.linked(song.artist, f.artist))
    }
    return (mates + files)
        .filter { PreferredSource.keyOf(it.title, it.artist) != ownKey }
        .distinctBy { PreferredSource.keyOf(it.title, it.artist) ?: it.videoId }
}


/** BitChord Audio: search terms you can change — all of them in sight — and a button to search with them. */
@Composable
fun SearchTermsField(value: String, onValueChange: (String) -> Unit, onSearch: () -> Unit) {
    Column {
        OutlinedTextField(
            value = value,
            onValueChange = { onValueChange(it.replace('\n', ' ')) },
            minLines = 2,
            maxLines = 5,
            label = { Text(stringResource(R.string.search_terms)) },
            textStyle = MaterialTheme.typography.bodyLarge,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch() }),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = onSearch, enabled = value.isNotBlank(), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text(stringResource(R.string.search_again))
        }
    }
}
