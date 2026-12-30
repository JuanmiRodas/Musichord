package com.music.bitchord.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.library.LikeBook
import com.music.bitchord.data.library.LikeHistory
import com.music.bitchord.download.PlaylistSync
import java.text.DateFormat
import java.util.Date

/**
 * BitChord Audio: «Historial de Me gusta» — the likes and un-likes the app made or saw, newest
 * first, each with where it came from (this phone, the Mac, its import, YouTube Music outside
 * the app…), so a song that comes back can be traced.
 */
@Composable
internal fun LikeHistoryDialog(onDismiss: () -> Unit) {
    LaunchedEffect(Unit) { LikeHistory.load() }
    val entries by LikeHistory.entries.collectAsStateWithLifecycle()
    val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.like_history_title)) },
        text = {
            if (entries.isEmpty()) {
                Text(stringResource(R.string.like_history_empty))
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                    items(entries) { e ->
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                            Text(
                                text = (if (e.op == LikeHistory.Op.LIKE) "♥ " else "♡ ") + e.title.ifBlank { "?" },
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = listOf(
                                    e.artist.takeIf { it.isNotBlank() },
                                    stringResource(if (e.op == LikeHistory.Op.LIKE) R.string.like_history_liked else R.string.like_history_unliked),
                                    stringResource(PlaylistSync.originLabel(e.from)),
                                    format.format(Date(e.at)),
                                ).filterNotNull().joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

/**
 * BitChord Audio: «Pendientes en YouTube» — likes and un-likes YouTube Music didn't take after
 * several attempts. Here they are as you left them; the button tries them all again.
 */
@Composable
internal fun LikesPendingDialog(pending: List<LikeBook.Pending>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.likes_pending_title)) },
        text = {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                items(pending) { p ->
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text(
                            text = (if (p.like) "♥ " else "♡ ") + p.title.ifBlank { p.id },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = listOf(p.artist, stringResource(if (p.like) R.string.likes_pending_like else R.string.likes_pending_unlike))
                                .filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { LikeBook.tryPendingAgain(); onDismiss() }) { Text(stringResource(R.string.likes_pending_retry)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}
