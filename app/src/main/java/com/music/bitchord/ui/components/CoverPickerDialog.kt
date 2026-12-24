package com.music.bitchord.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.catalog.SeriesV3
import com.music.bitchord.data.covers.CoverOverrides
import com.music.bitchord.data.covers.CoverSources
import com.music.bitchord.data.covers.CoverWriter
import com.music.bitchord.data.covers.ReleaseCovers
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.AlbumSources
import com.music.bitchord.data.sources.ArtistLinks
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.PreferredSource
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    var covers by remember(song.videoId) { mutableStateOf<List<CoverSources.Cover>?>(null) }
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
    // BitChord Audio: the search terms can be changed and searched again.
    var query by remember(song.videoId) { mutableStateOf(CoverSources.defaultQuery(song)) }
    var searched by remember(song.videoId) { mutableStateOf<String?>(null) }
    LaunchedEffect(song.videoId, searched) {
        covers = null
        covers = runCatching { CoverSources.find(app, song, searched) }.getOrDefault(emptyList())
    }
    // BitChord Audio: the covers in the album's other files, beside the search's.
    var albumCovers by remember(song.videoId) { mutableStateOf<List<CoverSources.Cover>>(emptyList()) }
    LaunchedEffect(albumSongs) {
        if (albumSongs.isNotEmpty()) albumCovers = runCatching { CoverSources.fromAlbumFiles(app, albumSongs) }.getOrDefault(emptyList())
    }
    // BitChord Audio: a web image search, when asked for.
    var webCovers by remember(song.videoId) { mutableStateOf<List<CoverSources.Cover>?>(emptyList()) }
    var webAsked by remember(song.videoId) { mutableStateOf<String?>(null) }
    LaunchedEffect(webAsked) {
        val q = webAsked ?: return@LaunchedEffect
        webCovers = null
        webCovers = runCatching { CoverSources.fromWeb(q) }.getOrDefault(emptyList())
    }
    // BitChord Audio: each picture's real size, read from its header (and its weight).
    val probes = remember(song.videoId) { androidx.compose.runtime.mutableStateMapOf<String, CoverSources.Probe>() }
    val allCovers = (covers.orEmpty() + albumCovers + webCovers.orEmpty()).distinctBy { it.url }
    LaunchedEffect(allCovers.size) {
        val todo = allCovers.map { it.url }.filter { it !in probes }
        todo.chunked(6).forEach { batch ->
            batch.map { u -> launch { CoverSources.probe(u)?.let { probes[u] = it } } }.forEach { it.join() }
        }
    }

    fun applyCover() {
        val url = picked ?: return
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
        val copies = targets.flatMap { t ->
            listOfNotNull(runCatching { CoverOverrides.pickedCopyOf(t) }.getOrNull()) +
                runCatching { com.music.bitchord.data.covers.CoverSources.filesOf(t).take(1) }.getOrDefault(emptyList())
        }
        CoverOverrides.set((targets + copies).distinctBy { it.videoId }, url)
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

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cover_title)) },
        text = {
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                Text(listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.padding(4.dp))
                SearchTermsField(
                    value = query,
                    onValueChange = { query = it },
                    onSearch = { searched = query.trim().takeIf { it.isNotEmpty() && it != CoverSources.defaultQuery(song) } },
                )
                Spacer(Modifier.padding(4.dp))
                // BitChord Audio: the web, searched by hand when the rest isn't enough.
                androidx.compose.material3.OutlinedButton(
                    onClick = { webAsked = query.trim().ifEmpty { CoverSources.defaultQuery(song) } },
                    enabled = webCovers != null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (webCovers == null) R.string.cover_web_searching else R.string.cover_web_search))
                }
                Spacer(Modifier.padding(4.dp))
                val list = covers?.let { found -> (found + albumCovers + webCovers.orEmpty()).distinctBy { it.url } }?.filter { it.url !in broken }
                when {
                    list == null -> Text(stringResource(R.string.cover_searching), style = MaterialTheme.typography.labelMedium)
                    list.isEmpty() -> Text(stringResource(R.string.cover_none), style = MaterialTheme.typography.labelMedium)
                    else -> list.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { c ->
                                Column(Modifier.weight(1f).padding(bottom = 6.dp)) {
                                    val selected = picked == c.url
                                    AsyncImage(
                                        // BitChord Audio: the picture itself, not a copy kept under its address.
                                        model = com.music.bitchord.data.covers.OfflineCovers.real(c.url),
                                        contentDescription = c.detail,
                                        contentScale = ContentScale.Crop,
                                        onError = { broken += c.url },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(1f)
                                            .clip(RoundedCornerShape(6.dp))
                                            .then(
                                                if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp))
                                                else Modifier,
                                            )
                                            .clickable { picked = c.url },
                                    )
                                    Text(c.source, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    probes[c.url]?.let { pr ->
                                        val dims = if (pr.width != null && pr.height != null) "${pr.width}×${pr.height}" else null
                                        val weight = pr.bytes?.let { b -> if (b >= 1_000_000) "%.1f MB".format(b / 1_000_000.0) else "${(b / 1000).coerceAtLeast(1)} KB" }
                                        listOfNotNull(dims, weight).joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
                                            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                                        }
                                    }
                                    if (c.detail.isNotBlank()) {
                                        Text(
                                            c.detail,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
                if (release != null && albumSongs.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 10.dp).clickable { forSongs = !forSongs },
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
                if (forSongs && albumSongs.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
                        Text(
                            stringResource(R.string.cover_album_songs, albumSongs.size),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            if (chosen.size == albumSongs.size) chosen.clear()
                            else { chosen.clear(); albumSongs.forEach { chosen += it.videoId } }
                        }) {
                            Text(stringResource(if (chosen.size == albumSongs.size) R.string.cover_none_of_them else R.string.cover_all_of_them))
                        }
                    }
                    Text(
                        stringResource(R.string.cover_album_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    albumSongs.forEach { s ->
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
                }
                if (forSongs) Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp).clickable { saveToFiles = !saveToFiles },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = saveToFiles, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.cover_save_pcloud), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { applyCover() }, enabled = picked != null) {
                Text(stringResource(R.string.cover_apply))
            }
        },
        dismissButton = {
            Row {
                if (current != null) {
                    TextButton(onClick = {
                        if (release != null) ReleaseCovers.clear(refs)
                        if (forSongs) CoverOverrides.clear(listOfNotNull(song.takeIf { release == null }) + albumSongs.filter { it.videoId in chosen })
                        onDismiss()
                    }) { Text(stringResource(R.string.cover_reset)) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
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


/** BitChord Audio: search terms you can change, and a button to search with them. */
@Composable
fun SearchTermsField(value: String, onValueChange: (String) -> Unit, onSearch: () -> Unit) {
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        label = { Text(stringResource(R.string.search_terms)) },
        trailingIcon = {
            androidx.compose.material3.TextButton(onClick = onSearch) { Text(stringResource(R.string.search_again)) }
        },
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { onSearch() }),
        modifier = Modifier.fillMaxWidth(),
    )
}
