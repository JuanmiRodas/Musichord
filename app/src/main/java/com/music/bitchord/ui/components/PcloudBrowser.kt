package com.music.bitchord.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.session.MediaController
import com.music.bitchord.R
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteTagStore
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.text.NameText
import com.music.bitchord.data.webdav.LibraryFolders
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import com.music.bitchord.playback.playSongs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.URLDecoder

/**
 * BitChord Audio: your pCloud music by folder — Artist, Album, files — read
 * live from the server. Opened from the Library to browse and play, or from
 * the player's source picker to choose the exact file a song plays from.
 */
object PcloudBrowser {
    /** What the browser is open for: [pickFor] set means "choose a file for this song". */
    data class Request(val pickFor: Song? = null, val startDir: String? = null)

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    fun browse() { _request.value = Request() }
    fun pickFor(song: Song) { _request.value = Request(pickFor = song) }

    /** BitChord Audio: the folder a pCloud file is in — its album, as you filed it. */
    fun openFolderOf(song: Song): Boolean {
        val url = com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(song.videoId) ?: return false
        _request.value = Request(startDir = url.substringBeforeLast('/') + "/")
        return true
    }
    fun close() { _request.value = null }

    const val LIBRARY_LINK = "app:pcloud-folders"
}

private data class Listing(val folders: List<WebDavClient.Entry>, val files: List<WebDavClient.Entry>)

@Composable
fun PcloudBrowserDialog(request: PcloudBrowser.Request, controller: MediaController?, onPicked: (Song) -> Unit, onDismiss: () -> Unit) {
    val roots = remember {
        LibraryFolders.musicFolders().map { it.url }.ifEmpty { listOf(AppSettings.webdavUrl.value) }
            .map { WebDavConfig.normalizeUrl(it).trimEnd('/') + "/" }
    }
    // Several music folders start at a list of them; one starts inside it.
    var path by remember { mutableStateOf(request.startDir?.let { listOf(it) } ?: if (roots.size == 1) listOf(roots.first()) else emptyList()) }
    var listing by remember { mutableStateOf<Listing?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val dir = path.lastOrNull()

    LaunchedEffect(dir) {
        listing = null
        error = null
        if (dir == null) return@LaunchedEffect
        val u = AppSettings.webdavUsername.value
        val p = AppSettings.webdavPassword.value
        val folders = WebDavClient.listFolders(dir, u, p)
        val files = WebDavClient.listFiles(dir, u, p)
        if (folders.isFailure && files.isFailure) {
            error = (folders.exceptionOrNull() ?: files.exceptionOrNull())?.message
            return@LaunchedEffect
        }
        listing = Listing(
            folders = folders.getOrNull().orEmpty().filterNot { nameOf(it).startsWith(".") }.sortedBy { nameOf(it).lowercase() },
            files = files.getOrNull().orEmpty()
                .filter { WebDavConfig.isAudioFile(nameOf(it)) }
                .sortedBy { nameOf(it).lowercase() },
        )
    }

    // BitChord Audio: search every file of yours — title, artist, album, folder,
    // and the romaji of Japanese names — instead of walking the folders.
    var query by remember { mutableStateOf(request.pickFor?.title.orEmpty()) }
    var found by remember { mutableStateOf<List<Song>?>(null) }
    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isEmpty()) { found = null; return@LaunchedEffect }
        kotlinx.coroutines.delay(250)
        found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { searchLibrary(q) }
    }

    fun songOf(entry: WebDavClient.Entry): Song {
        val id = WebDavConfig.idFor(entry.url)
        return WebDavRepository.song(id)
            ?: with(WebDavRepository) { entry.toSong() }
    }

    fun play(songs: List<Song>, start: Int) {
        val c = controller ?: return
        if (songs.isEmpty()) return
        scope.launch { c.playSongs(songs, start) }
        onDismiss()
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(top = 24.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
                    IconButton(onClick = { if (path.size > (if (roots.size == 1) 1 else 0)) path = path.dropLast(1) else onDismiss() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.folder_up))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (request.pickFor != null) stringResource(R.string.source_browse_pcloud) else stringResource(R.string.pcloud_folders),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            request.pickFor?.let { "${it.title} · ${it.artist}" } ?: dir?.let(::decodedName).orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cancel)) }
                }
                androidx.compose.material3.OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.pcloud_search)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, contentDescription = null) }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                )
                val results = found
                if (results != null) {
                    if (results.isEmpty()) {
                        Text(stringResource(R.string.source_search_none), modifier = Modifier.padding(16.dp))
                    }
                    LazyColumn {
                        items(results.distinctBy { it.videoId }, key = { it.videoId }) { s ->
                            BrowserRow(
                                Icons.Rounded.MusicNote,
                                "${s.title} · ${s.artist}",
                                listOfNotNull(s.albumName, s.durationText, WebDavConfig.fileUrlOf(s.videoId)?.let { url ->
                                    decodedName(url.substringBeforeLast('/'))
                                }).joinToString(" · "),
                            ) {
                                if (request.pickFor != null) onPicked(s) else play(results, results.indexOf(s).coerceAtLeast(0))
                            }
                        }
                    }
                    return@Column
                }
                if (dir == null) {
                    LazyColumn {
                        items(roots) { root ->
                            BrowserRow(Icons.Rounded.Folder, decodedName(root), null) { path = listOf(root) }
                        }
                    }
                    return@Column
                }
                val l = listing
                when {
                    error != null -> Text(error.orEmpty(), modifier = Modifier.padding(16.dp))
                    l == null -> Text(stringResource(R.string.browser_loading), modifier = Modifier.padding(16.dp))
                    else -> {
                        if (request.pickFor == null) {
                            Row(Modifier.padding(horizontal = 8.dp)) {
                                if (l.files.isNotEmpty()) {
                                    TextButton(onClick = { play(l.files.map(::songOf), 0) }) { Text(stringResource(R.string.play_folder)) }
                                }
                                TextButton(onClick = {
                                    // Every file under this folder, from the library as last listed.
                                    val under = WebDavRepository.library()
                                        .filter { WebDavConfig.fileUrlOf(it.videoId)?.startsWith(dir) == true }
                                        .sortedBy { WebDavConfig.fileUrlOf(it.videoId) }
                                    play(under, 0)
                                }) { Text(stringResource(R.string.play_folder_deep)) }
                            }
                        }
                        LazyColumn {
                            items(l.folders.distinctBy { it.url }, key = { it.url }) { f ->
                                BrowserRow(Icons.Rounded.Folder, nameOf(f), null) { path = path + f.url }
                            }
                            items(l.files.distinctBy { it.url }, key = { it.url }) { f ->
                                val tags = RemoteTagStore.get(f.url, RemoteTagStore.Stamp(f.size, f.modified))
                                BrowserRow(Icons.Rounded.MusicNote, nameOf(f), tags?.qualityLabel) {
                                    if (request.pickFor != null) {
                                        onPicked(songOf(f))
                                    } else {
                                        val songs = l.files.map(::songOf)
                                        play(songs, l.files.indexOf(f).coerceAtLeast(0))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Files of yours whose title, artist, album, folder or romaji contain every word of [query]. */
private fun searchLibrary(query: String): List<Song> {
    fun norm(x: String) = java.text.Normalizer.normalize(x, java.text.Normalizer.Form.NFKD)
        .replace(NameText.MARKS, "").lowercase()
    val words = norm(query).split(NameText.SPACES).filter { it.isNotBlank() }
    if (words.isEmpty()) return emptyList()
    return WebDavRepository.library().asSequence().filter { s ->
        val url = WebDavConfig.fileUrlOf(s.videoId)
        val base = norm(listOfNotNull(s.title, s.artist, s.albumName, url?.let(::decodedName), url?.substringBeforeLast('/')?.let(::decodedName)).joinToString(" "))
        if (words.all { it in base }) return@filter true
        // "kimi no na wa" finds 君の名は: the romaji of Japanese names.
        if (!com.music.bitchord.data.sources.JapaneseReading.isJapanese(s.title + s.artist)) return@filter false
        val romaji = norm(listOfNotNull(
            com.music.bitchord.data.sources.JapaneseReading.romaji(s.title),
            com.music.bitchord.data.sources.JapaneseReading.romaji(s.artist),
        ).joinToString(" "))
        val joined = (base + " " + romaji).replace(" ", "")
        words.all { it in base || it in romaji || it.replace(" ", "") in joined }
    }.take(150).toList()
}

@Composable
private fun BrowserRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, detail: String?, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
        Column(Modifier.padding(start = 14.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrBlank()) {
                Text(detail, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun nameOf(e: WebDavClient.Entry): String = e.displayName.ifBlank { decodedName(e.url) }

private fun decodedName(url: String): String =
    runCatching { URLDecoder.decode(url.trimEnd('/').substringAfterLast('/'), "UTF-8") }
        .getOrDefault(url.trimEnd('/').substringAfterLast('/'))
