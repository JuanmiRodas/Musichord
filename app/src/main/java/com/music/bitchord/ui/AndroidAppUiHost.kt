package com.music.bitchord.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.AppleCatalogue
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.canvas.AppleArtistArtRepository
import com.music.bitchord.data.canvas.CanvasArtwork
import com.music.bitchord.data.canvas.CanvasRepository
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.DownloadedCopies
import com.music.bitchord.download.Downloads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The shared pages' settings and downloads, answered from the phone's own stores. */
object AndroidAppUiHost : AppUiHost {
    override val swipeToPlayNext = AppSettings.swipeToPlayNext
    override val pinnedPlaylists = AppSettings.pinnedPlaylists
    override val librarySort = AppSettings.librarySort

    /** BitChord Audio: the ids with a copy on the phone, worked out off the screen ([com.music.bitchord.download.DownloadedCopies]). */
    @Composable
    override fun downloadedIds(): Set<String> {
        val ids by com.music.bitchord.download.DownloadedCopies.ids.collectAsStateWithLifecycle()
        return ids
    }

    /** BitChord Audio: a copy under another id counts, by the rule of the star ([com.music.bitchord.download.DownloadedCopies.copyOf]). */
    @Composable
    override fun isDownloaded(song: Song): Boolean {
        val ids = downloadedIds()
        if (song.videoId in ids) return true
        val likes by AlbumAppearances.version.collectAsStateWithLifecycle()
        return key(song.videoId) {
            produceState(false, ids, likes) {
                value = withContext(Dispatchers.Default) { DownloadedCopies.copyOf(song) != null }
            }.value
        }
    }

    override suspend fun releaseMotion(album: String, artist: String): CanvasArtwork? {
        if (!AppSettings.canvasShown.value || album.isBlank() || artist.isBlank()) return null
        return CanvasRepository.canvasForAlbum(album, artist)
    }

    /**
     * The clip the artist page plays, off the same proven Apple lookup — so
     * opening the artist from the card costs nothing more, and a card never
     * moves with somebody else's face. The YouTube page it is proved against is
     * fetched only when that lookup hasn't settled already.
     */
    override suspend fun artistMotion(browseId: String, artistName: String): CanvasArtwork? {
        if (!AppSettings.canvasShown.value) return null
        val art = AppleArtistArtRepository.artFor(browseId, artistName) {
            YtMusicRepository.artistLanding(browseId).getOrNull()?.let(AppleCatalogue::titlesOf).orEmpty()
        }
        return art?.videoUrl?.let { CanvasArtwork(url = it) }
    }
}
