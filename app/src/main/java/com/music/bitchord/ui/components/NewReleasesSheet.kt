package com.music.bitchord.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.library.NewReleasesFilter

/**
 * BitChord Audio: transparency, filter and cleanup sheet for the "New albums & singles" shelf.
 * Explains where YouTube Music's discovery feed comes from, shows live filter stats, toggles
 * unfollowed / AI filtering, and lets you inspect or restore dismissed albums and artists.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NewReleasesSheet(onDismiss: () -> Unit) {
    val cfg by NewReleasesFilter.config.collectAsStateWithLifecycle()
    val stats by NewReleasesFilter.stats.collectAsStateWithLifecycle()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.new_releases_filter_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.new_releases_source_heading),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.new_releases_source_body, stats.knownArtistCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(
                            R.string.new_releases_stats_line,
                            stats.fromYtm,
                            stats.kept,
                            stats.hiddenUnfollowed,
                            stats.hiddenAi,
                            stats.hiddenDismissed,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.new_releases_only_followed), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.new_releases_only_followed_sub),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = cfg.onlyFollowed, onCheckedChange = NewReleasesFilter::setOnlyFollowed)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(stringResource(R.string.new_releases_hide_ai), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.new_releases_hide_ai_sub),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = cfg.hideAi, onCheckedChange = NewReleasesFilter::setHideAi)
            }

            val hasBlocked = cfg.dismissedArtists.isNotEmpty() || cfg.aiArtists.isNotEmpty() || cfg.dismissedAlbums.isNotEmpty()
            if (hasBlocked) {
                HorizontalDivider()
                if (cfg.dismissedArtists.isNotEmpty()) {
                    Text(stringResource(R.string.new_releases_blocked_artists), style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        cfg.dismissedArtists.sorted().forEach { a ->
                            InputChip(
                                selected = false,
                                onClick = { NewReleasesFilter.restoreArtist(a) },
                                label = { Text("$a ×") },
                            )
                        }
                    }
                }
                if (cfg.aiArtists.isNotEmpty()) {
                    Text(stringResource(R.string.new_releases_blocked_ai), style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        cfg.aiArtists.sorted().forEach { a ->
                            InputChip(
                                selected = false,
                                onClick = { NewReleasesFilter.restoreAiArtist(a) },
                                label = { Text("$a ×") },
                            )
                        }
                    }
                }
                if (cfg.dismissedAlbums.isNotEmpty()) {
                    Text(stringResource(R.string.new_releases_blocked_albums, cfg.dismissedAlbums.size), style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        cfg.dismissedAlbums.sorted().forEach { alb ->
                            InputChip(
                                selected = false,
                                onClick = { NewReleasesFilter.restoreAlbum(alb) },
                                label = { Text("$alb ×") },
                            )
                        }
                    }
                }
                TextButton(
                    onClick = NewReleasesFilter::clearAll,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.new_releases_clear_blocked))
                }
            }
        }
    }
}
