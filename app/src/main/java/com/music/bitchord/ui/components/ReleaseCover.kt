package com.music.bitchord.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.music.bitchord.data.covers.FoundCovers
import com.music.bitchord.data.covers.ReleaseCovers
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.DetailPage
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UiState

/**
 * BitChord Audio: a release's cover: the one you picked for it, else the one it was [assigned],
 * else one found for it ([FoundCovers]). [songs] null: not read yet, so nothing is looked for.
 */
@Composable
fun rememberReleaseCover(browseId: String, refs: List<String>, assigned: String?, songs: List<Song>?, ytmBrowseId: String? = null): String? {
    val version by ReleaseCovers.version.collectAsState()
    val given = remember(version, refs, assigned) { ReleaseCovers.urlOf(refs) ?: assigned?.takeIf { it.isNotBlank() } }
    var found by remember(browseId) { mutableStateOf(FoundCovers.known(browseId)) }
    val context = LocalContext.current
    LaunchedEffect(browseId, given == null, songs == null) {
        if (given == null && found == null && songs != null) found = FoundCovers.of(context, browseId, songs, ytmBrowseId)
    }
    return given ?: found
}

/** BitChord Audio: an album's [page] under its cover ([rememberReleaseCover]); any other as it is. */
@Composable
fun rememberWithReleaseCover(page: DetailPage): DetailPage {
    if (page.type != BrowseType.ALBUM) return page
    val refs = remember(page.browseId) { listOf(ReleaseCovers.idOf(page.browseId)) }
    val cover = rememberReleaseCover(page.browseId, refs, page.thumbnailUrl, (page.songs as? UiState.Success)?.data)
    return if (cover == page.thumbnailUrl) page else remember(page, cover) { page.copy(thumbnailUrl = cover) }
}
