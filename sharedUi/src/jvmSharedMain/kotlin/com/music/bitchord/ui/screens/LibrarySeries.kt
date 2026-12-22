package com.music.bitchord.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.music.bitchord.ui.components.LIBRARY_GRID_SPACING
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.ShelfRow
import com.music.bitchord.ui.components.thumbnailBorder
import com.music.bitchord.ui.icons.BitChordIcons
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** BitChord Audio: a series or game of the library's catalog, as the Library tab shows it. */
data class SeriesCard(
    /** Its page: "series:anime/pokemon". */
    val browseId: String,
    val title: String,
    val image: String?,
    /** The letter it is filed under, '#' for none. */
    val letter: Char,
    /** Liked songs of the series. */
    val likes: Int,
)

/** How many series the row on the Library tab has before "Show all". */
private const val ROW_MAX = 10
private val ROW_CARD_WIDTH = 108.dp
private val GRID_MIN_CARD_WIDTH = 96.dp
private val RAIL_WIDTH = 24.dp

/** BitChord Audio: the Library tab's row of series, in the order given: a round picture and a name each. */
@Composable
fun LibrarySeriesShelf(
    title: String,
    series: List<SeriesCard>,
    onClick: (SeriesCard) -> Unit,
    onShowAll: () -> Unit,
) {
    if (series.isEmpty()) return
    val shown = remember(series) { series.take(ROW_MAX) }
    Column(Modifier.padding(bottom = 26.dp)) {
        SectionHeader(title = title, onShowAll = onShowAll)
        ShelfRow(
            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
            horizontalArrangement = Arrangement.spacedBy(LIBRARY_GRID_SPACING),
        ) {
            items(shown, key = { it.browseId }) { SeriesCardView(it, Modifier.width(ROW_CARD_WIDTH)) { onClick(it) } }
        }
    }
}

@Composable
private fun SeriesCardView(card: SeriesCard, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            // Under the picture: what shows while it loads, or when there is none.
            Text(
                card.title.take(1).uppercase(),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .6f),
                modifier = Modifier.clearAndSetSemantics {},
            )
            if (card.image != null) {
                AsyncImage(model = card.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
            Box(Modifier.fillMaxSize().thumbnailBorder(CircleShape))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            card.title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        if (card.likes > 0) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                Icon(BitChordIcons.StarFilled, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(4.dp))
                Text(card.likes.toString(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * BitChord Audio: every series, in the order given (by name), with the alphabet down the right
 * side: a letter tapped, or the finger run along them, takes the page to it.
 */
@Composable
fun LibrarySeriesPage(
    series: List<SeriesCard>,
    gridState: LazyGridState,
    onClick: (SeriesCard) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val width = maxWidth - PAGE_GUTTER * 2
        val columns = ((width + LIBRARY_GRID_SPACING) / (GRID_MIN_CARD_WIDTH + LIBRARY_GRID_SPACING)).toInt().coerceIn(3, 8)
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = gridState,
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(LIBRARY_GRID_SPACING),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(start = PAGE_GUTTER, end = RAIL_WIDTH + 4.dp),
        ) {
            items(series, key = { it.browseId }) { SeriesCardView(it, Modifier.fillMaxWidth()) { onClick(it) } }
        }
        LetterRail(series, gridState, Modifier.align(Alignment.TopEnd).padding(contentPadding))
    }
}

@Composable
private fun LetterRail(series: List<SeriesCard>, gridState: LazyGridState, modifier: Modifier) {
    val letters = remember(series) { series.map { it.letter }.distinct() }
    if (letters.size < 2) return
    val firsts = remember(series) { letters.map { l -> series.indexOfFirst { it.letter == l } } }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    var touched by remember { mutableStateOf<Char?>(null) }
    val here by remember(series) { derivedStateOf { series.getOrNull(gridState.firstVisibleItemIndex)?.letter } }
    val jump by rememberUpdatedState { letter: Int -> scope.launch { gridState.scrollToItem(firsts[letter]) } }
    Box(modifier.fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
        Column(
            Modifier
                .width(RAIL_WIDTH)
                .pointerInput(letters) {
                    awaitEachGesture {
                        var going: Job? = null
                        fun at(y: Float) {
                            val i = (y / size.height * letters.size).toInt().coerceIn(0, letters.lastIndex)
                            if (letters[i] == touched) return
                            touched = letters[i]
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            going?.cancel()
                            going = jump(i)
                        }
                        val down = awaitFirstDown()
                        down.consume()
                        try {
                            at(down.position.y)
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                change.consume()
                                at(change.position.y)
                            }
                        } finally {
                            touched = null
                        }
                    }
                }
                // The names are read by a screen reader from the grid itself.
                .clearAndSetSemantics {},
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            letters.forEach { letter ->
                val current = letter == (touched ?: here)
                Box(Modifier.weight(1f, fill = false).heightIn(max = 20.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    Text(
                        letter.toString(),
                        fontSize = 11.sp,
                        lineHeight = 12.sp,
                        fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
                        color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        // The letter under the finger, large, beside it.
        var last by remember { mutableStateOf(' ') }
        touched?.let { last = it }
        AnimatedVisibility(visible = touched != null, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.padding(end = RAIL_WIDTH + 16.dp)) {
            Box(Modifier.size(64.dp).background(MaterialTheme.colorScheme.primary, CircleShape), contentAlignment = Alignment.Center) {
                Text(last.toString(), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onPrimary)
            }
        }
    }
}
