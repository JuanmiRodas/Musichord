package com.music.bitchord.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.covers.SongCovers
import com.music.bitchord.data.model.CARD_ART_PX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.webdav.PcloudAlbums
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * BitChord Audio: the player's album button for a song on several releases — its single, the
 * album, each compilation — with the cover and the whole title of each, to go to one.
 */
object ReleaseChoice {
    internal val asked = MutableStateFlow<Pair<Song, List<AlbumAppearances.Album>>?>(null)
    fun show(song: Song, releases: List<AlbumAppearances.Album>) { asked.value = song to releases }
}

@Composable
fun ReleaseChoiceHost() {
    val current by ReleaseChoice.asked.collectAsStateWithLifecycle()
    val (song, known) = current ?: return
    val close = { ReleaseChoice.asked.value = null }
    val releases by produceState(known, song.videoId, known) {
        value = runCatching { AlbumAppearances.destinations(song) }.getOrNull()?.takeIf { it.size >= known.size } ?: known
    }
    val now = remember(song) { SongCovers.of(song) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.release_choice_title)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(releases) { a ->
                    val shown = if (now != null) a.browseId == now.page else a.name.equals(song.albumName, ignoreCase = true)
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable {
                            close()
                            PcloudAlbums.open(a.browseId!!, song.copy(albumName = a.name, thumbnailUrl = a.cover ?: song.thumbnailUrl))
                        }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AsyncImage(
                            model = a.cover.artworkAt(CARD_ART_PX),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)).background(Color.Gray.copy(alpha = 0.2f)),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(a.name, style = MaterialTheme.typography.titleSmall)
                            Text(albumLine(a), style = MaterialTheme.typography.labelMedium)
                            if (shown) Text(stringResource(R.string.release_choice_now), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}
