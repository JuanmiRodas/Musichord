package com.music.bitchord.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.ShuffleFilter
import com.music.bitchord.data.catalog.SeriesV3
import com.music.bitchord.data.model.UiState
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.components.PAGE_GUTTER

/** BitChord Audio: the kind names of a series page's discography, read for lists built outside composition. */
@Composable
internal fun SeriesStringsInit() {
    SeriesStrings.singles = stringResource(R.string.series_kind_singles)
    SeriesStrings.albums = stringResource(R.string.series_kind_albums)
    SeriesStrings.compilations = stringResource(R.string.series_kind_compilations)
    SeriesStrings.soundtracks = stringResource(R.string.series_kind_soundtracks)
    SeriesStrings.other = stringResource(R.string.series_kind_other)
}

/**
 * BitChord Audio: what Shuffle leaves out on an artist's or series' page (Shuffle held down):
 * kinds of version (instrumentals, off vocal and karaoke, TV size, remixes, live), and on a
 * series page its tabs and dub languages. Kept per page; only Shuffle leaves them out — the
 * page still lists them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShuffleOptionsSheet(viewModel: MainViewModel, browseId: String, onDismiss: () -> Unit) {
    val all by viewModel.shuffleExclusions.collectAsStateWithLifecycle()
    val out = all[browseId] ?: viewModel.shuffleExclusionsOf(browseId)
    val views by viewModel.seriesViews.collectAsStateWithLifecycle()
    val series = views[browseId]
    LaunchedEffect(browseId) { if (series != null) viewModel.loadAllSeriesSections(browseId) }
    fun toggle(key: String) = viewModel.setShuffleExclusions(browseId, if (key in out) out - key else out + key)

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Text(stringResource(R.string.shuffle_options_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = PAGE_GUTTER))
            Text(
                stringResource(R.string.shuffle_options_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 4.dp),
            )
            Group(stringResource(R.string.shuffle_options_versions))
            ShuffleFilter.CATEGORIES.forEach { c -> Option(versionLabel(c), "v:$c" !in out) { toggle("v:$c") } }
            if (series != null) {
                val sections = series.page.sections.filter { it.id != "videos" && it.id != "discography" }
                if (sections.isNotEmpty()) {
                    Group(stringResource(R.string.shuffle_options_sections))
                    sections.forEach { s -> Option(s.title, "s:${s.id}" !in out) { toggle("s:${s.id}") } }
                }
                val langs = series.page.sections.flatMap { s -> (series.content[s.id] as? UiState.Success)?.data?.let(SeriesV3::languages).orEmpty() }.distinct()
                if (langs.isNotEmpty()) {
                    Group(stringResource(R.string.shuffle_options_languages))
                    langs.forEach { l -> Option(SeriesV3.languageLabel(l), "l:$l" !in out) { toggle("l:$l") } }
                }
            }
        }
    }
}

@Composable
private fun versionLabel(c: String): String = stringResource(
    when (c) {
        "instrumental" -> R.string.version_kind_instrumental
        "karaoke" -> R.string.version_kind_karaoke
        "tv_size" -> R.string.version_kind_tv_size
        "remix" -> R.string.version_kind_remix
        else -> R.string.version_kind_live
    },
)

@Composable
private fun Group(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = PAGE_GUTTER, end = PAGE_GUTTER, top = 16.dp, bottom = 2.dp),
    )
}

@Composable
private fun Option(label: String, included: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = PAGE_GUTTER - 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = included, onCheckedChange = { onToggle() })
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}
