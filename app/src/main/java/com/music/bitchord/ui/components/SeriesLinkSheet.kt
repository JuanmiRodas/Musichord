package com.music.bitchord.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.catalog.SeriesLinker
import com.music.bitchord.data.catalog.SeriesLinker.From
import com.music.bitchord.data.catalog.SeriesLinker.State
import com.music.bitchord.data.catalog.SeriesLinker.There
import com.music.bitchord.data.cleanup.Gemini

/**
 * BitChord Audio: «Vincular con su serie» — the place [SeriesLinker] proposes for a song, what is
 * there now, and what can be done with the two. Nothing changes until one of them is tapped.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeriesLinkHost() {
    val session by SeriesLinker.session.collectAsStateWithLifecycle()
    val s = session ?: return
    val asking by Gemini.activity.collectAsStateWithLifecycle()
    ModalBottomSheet(onDismissRequest = SeriesLinker::close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.series_link), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Dim("${s.song.title} · ${s.song.artist}")
            when (s.state) {
                State.LOOKING -> Row(Modifier.padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    Text(asking ?: stringResource(R.string.series_link_looking), style = MaterialTheme.typography.bodyMedium)
                }
                State.PROPOSED -> s.proposals.forEach { ProposalCard(it) }
                State.NOT_FOUND, State.NO_AI -> {
                    Text(stringResource(if (s.state == State.NO_AI) R.string.series_link_no_ai else R.string.series_link_not_found), style = MaterialTheme.typography.bodyLarge)
                    s.note?.let { Dim(it) }
                }
                State.DONE -> {
                    s.done?.let { Text(stringResource(R.string.series_link_done, placeOf(it)), style = MaterialTheme.typography.bodyLarge) }
                    if (s.changes > 1) Dim(stringResource(R.string.series_link_retired))
                    s.twins?.let { TwinsCard(it) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (s.state == State.DONE) TextButton(onClick = SeriesLinker::undo) { Text(stringResource(R.string.series_undo)) }
                else TextButton(onClick = {
                    val series = s.series
                    SeriesLinker.close()
                    SeriesEditor.byHand(s.song, s.json, series)
                }) { Text(stringResource(R.string.series_link_by_hand)) }
                TextButton(onClick = SeriesLinker::close) { Text(stringResource(R.string.series_link_close)) }
            }
        }
    }
}

@Composable
private fun placeOf(p: SeriesLinker.Proposal): String = listOfNotNull(
    p.page.title,
    p.movie,
    p.page.shows.takeIf { it.size > 1 && p.movie == null }?.let { p.page.showTitle(p.show ?: p.page.firstShow) },
    if (p.there == There.LISTED) stringResource(SeriesEditor.nameOf(p.use))
    else p.use.prefix?.let { Regex("$it(\\d+)").matchEntire(p.slot) }?.groupValues?.get(1)?.let { n -> stringResource(SeriesEditor.nameOf(p.use)) + " " + n } ?: p.slot,
).joinToString(" · ")

@Composable
private fun ProposalCard(p: SeriesLinker.Proposal) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(placeOf(p), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Dim(
            when (p.from) {
                From.CATALOG -> stringResource(R.string.series_link_from_catalog)
                From.THEMES -> stringResource(R.string.series_link_from_themes, p.reason.orEmpty())
                From.AI -> listOfNotNull(stringResource(R.string.series_link_from_ai), p.reason).joinToString(": ")
            },
        )
        if (!p.sure) Text(stringResource(R.string.series_link_unsure), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        p.track?.takeIf { p.there != There.ITSELF && p.there != There.LISTED }?.let { t ->
            Text(
                stringResource(R.string.series_link_now, listOfNotNull(t.title, t.subtitle.takeIf { it.isNotBlank() }, t.song?.durationText).joinToString(" · ")),
                style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            stringResource(
                when (p.there) {
                    There.NOTHING -> R.string.series_link_free
                    There.ITSELF -> if (p.asVersion != null) R.string.series_link_itself_version else R.string.series_link_itself
                    There.LISTED -> R.string.series_link_listed
                    There.SAME -> R.string.series_link_same
                    There.VERSION -> R.string.series_link_version
                    There.OTHER -> R.string.series_link_other
                },
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        when (p.there) {
            There.NOTHING -> Main(R.string.series_link_do_add) { SeriesLinker.add(p) }
            There.ITSELF -> Other(R.string.series_link_do_remove_this) { SeriesLinker.remove(p) }
            There.LISTED -> Unit
            There.SAME -> {
                Main(R.string.series_link_do_link) { SeriesLinker.link(p, MergeProposal::offer) }
                Other(R.string.series_link_do_version) { SeriesLinker.version(p) }
                Other(R.string.series_link_do_replace) { SeriesLinker.replace(p) }
            }
            There.VERSION -> {
                Main(R.string.series_link_do_version) { SeriesLinker.version(p) }
                Other(R.string.series_link_do_replace) { SeriesLinker.replace(p) }
            }
            There.OTHER -> {
                Main(R.string.series_link_do_replace) { SeriesLinker.replace(p) }
                Other(R.string.series_link_do_both) { SeriesLinker.add(p) }
            }
        }
        if (p.there == There.SAME || p.there == There.VERSION || p.there == There.OTHER) Other(R.string.series_link_do_remove) { SeriesLinker.remove(p) }
    }
}

/** Two files of the song in Biblioteca: which one stays, said before either is put away. */
@Composable
private fun TwinsCard(t: SeriesLinker.Twins) {
    var keep by remember(t) { mutableIntStateOf(0) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.series_link_twins), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        t.songs.indices.forEach { i ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).selectable(keep == i, role = Role.RadioButton) { keep = i }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(keep == i, onClick = null)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(t.pathOf(i), style = MaterialTheme.typography.bodyMedium)
                    t.kbpsOf(i)?.let { Dim("≈ $it kbps") }
                }
            }
        }
        Dim(stringResource(R.string.series_link_twins_what))
        Main(R.string.series_link_do_retire) { SeriesLinker.retire(keep) }
    }
}

@Composable
private fun Main(label: Int, onClick: () -> Unit) = Button(onClick, Modifier.fillMaxWidth()) { Text(stringResource(label)) }

@Composable
private fun Other(label: Int, onClick: () -> Unit) = OutlinedButton(onClick, Modifier.fillMaxWidth()) { Text(stringResource(label)) }

@Composable
private fun Dim(text: String) =
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
