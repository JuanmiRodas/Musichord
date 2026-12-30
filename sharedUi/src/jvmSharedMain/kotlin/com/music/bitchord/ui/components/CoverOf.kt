package com.music.bitchord.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.artworkAt

/** BitChord Audio: which of its releases' covers a song shows where it is drawn. */
enum class CoverOf {
    /** The one whose turn it is: another each time the song is played. */
    THIS_TIME,

    /** Always its single's, or the first release's: Liked Music. */
    FIRST_RELEASE,

    /** That of the album whose page it is on. */
    ALBUM,
}

val LocalCoverOf = staticCompositionLocalOf { CoverOf.THIS_TIME }

/** BitChord Audio: [song]'s cover as it is shown here ([LocalCoverOf]), [px] wide. */
@Composable
fun rememberSongCover(song: Song, px: Int): String? =
    com.music.bitchord.ui.player.PlayerPlatform.host.rememberRemoteArtworkUrl(song)?.artworkAt(px)
