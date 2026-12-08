package com.music.bitchord.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.music.bitchord.data.model.Song

/**
 * BitChord Audio: the button at the top right of the player naming the series [song] belongs
 * to (Pokémon, …); a tap closes the player and opens the series' page. Nothing when the song
 * belongs to none. [onWidth] tells the strip how much room it takes, so the caption centred
 * beside it keeps clear of it.
 */
@Composable
internal fun SeriesButton(
    song: Song,
    alpha: () -> Float,
    onWidth: (Dp) -> Unit,
    modifier: Modifier = Modifier,
) {
    val series by produceState<Pair<String, String>?>(null, song.videoId) {
        value = null
        value = runCatching { PlayerPlatform.host.seriesOf(song) }.getOrNull()
    }
    val s = series
    if (s == null) {
        SideEffect { onWidth(0.dp) }
        return
    }
    val density = LocalDensity.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .graphicsLayer { this.alpha = alpha() }
            .onSizeChanged { onWidth(with(density) { it.width.toDp() }) }
            .clip(RoundedCornerShape(50))
            .background(Color.Black.copy(alpha = 0.35f))
            .clickable(role = Role.Button) { PlayerPlatform.host.openSeries(s.first, s.second) }
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Icon(Icons.Rounded.LiveTv, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(5.dp))
        Text(
            text = s.second,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 120.dp),
        )
    }
}
