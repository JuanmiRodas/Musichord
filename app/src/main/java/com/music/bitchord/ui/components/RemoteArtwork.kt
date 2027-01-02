package com.music.bitchord.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteArtworkStore

/**
 * A drawable art URL for [song]: its own thumbnail when it has one, else the
 * embedded picture pulled out of the remote file and cached — else null.
 *
 * The extraction only ever runs for remote-library tracks with no thumbnail;
 * every other row resolves synchronously to what it already had, so this is
 * safe to call from shared components like [SongRow] that draw every library
 * in the app.
 *
 * Keyed on the track id *and* the thumbnail it came with, so a recycled row
 * re-resolves instead of flashing a stranger's cover. The id alone is not
 * enough: a downloaded copy of a track is filed under the id of the one it was
 * downloaded from, so the same id turns up twice in a queue with a local
 * `content://` cover on one row and the streaming `https://` one on the other.
 * Keyed on the id alone, the cover of whichever came first stayed on screen
 * while the title and the audio moved on to the other.
 */
@Composable
fun rememberRemoteArtworkUrl(song: Song?): String? {
    val context = LocalContext.current
    // BitChord Audio: the cover picked for this song, wherever it plays from.
    val coversVersion by com.music.bitchord.data.covers.CoverOverrides.version.collectAsState()
    val picked = remember(song?.videoId, song?.title, song?.artist, song?.albumName, song?.durationText, coversVersion) {
        song?.let { com.music.bitchord.data.covers.CoverOverrides.get(it) }
            ?.let(com.music.bitchord.data.covers.OfflineCovers::fresh)
    }
    if (picked != null) return picked
    // BitChord Audio: the cover of the release it is shown with this time; in Liked Music, its first one's.
    val turns by com.music.bitchord.data.covers.SongCovers.version.collectAsState()
    val of = LocalCoverOf.current
    val turned = remember(song?.videoId, song?.isVideo, turns, coversVersion, of) {
        when {
            song == null || of == CoverOf.ALBUM -> null
            of == CoverOf.FIRST_RELEASE -> com.music.bitchord.data.covers.SongCovers.fixedOf(song)
            else -> com.music.bitchord.data.covers.SongCovers.of(song)?.url
        }
    }
    if (turned != null) return turned
    // BitChord Audio: self-heal a song whose thumbnailUrl was poisoned by a rejected legacy cover
    // (e.g. saved into LastPlayed by an older build before EXTRA_ORIG_ART preserved the original).
    val healed = remember(song?.videoId, song?.thumbnailUrl, song?.title, song?.artist, song?.albumName, song?.durationText, coversVersion) {
        if (song == null || !com.music.bitchord.data.covers.CoverOverrides.isRejectedLegacy(song, song.thumbnailUrl)) {
            null
        } else {
            val origin = runCatching { com.music.bitchord.data.sources.SongOrigins.originOf(song.videoId) }.getOrNull()
            origin?.thumbnailUrl?.takeUnless { com.music.bitchord.data.covers.CoverOverrides.isRejectedLegacy(song, it) }
                ?: song.videoId.takeIf(com.music.bitchord.data.LocalLikes::isYouTubeId)?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }
                ?: origin?.videoId?.takeIf(com.music.bitchord.data.LocalLikes::isYouTubeId)?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }
                ?: com.music.bitchord.data.library.LibraryCovers.ofSong(song.videoId)
                ?: com.music.bitchord.data.library.LibraryCovers.coverFor(song.videoId)
        }
    }
    if (healed != null) return healed
    val covers by com.music.bitchord.data.library.LibraryCovers.version.collectAsState()
    val key = song?.let { Triple(it.videoId, it.thumbnailUrl, covers) }
    // BitChord Audio: a folder's cover saved with the song gives way to the song's own.
    var resolved by remember(key) { mutableStateOf(song?.let(com.music.bitchord.data.library.LibraryCovers::ownFirst)) }
    LaunchedEffect(key) {
        if (song != null && song.thumbnailUrl == null &&
            (song.videoId.startsWith("webdav:") || song.videoId.startsWith("smb:"))
        ) {
            resolved = RemoteArtworkStore.resolveArt(context, song)
        }
    }
    return resolved
}
