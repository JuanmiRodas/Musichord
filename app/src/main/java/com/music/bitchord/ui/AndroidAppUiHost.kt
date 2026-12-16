package com.music.bitchord.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.AppleCatalogue
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.canvas.AppleArtistArtRepository
import com.music.bitchord.data.canvas.CanvasArtwork
import com.music.bitchord.data.canvas.CanvasRepository
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.Downloads

/** The shared pages' settings and downloads, answered from the phone's own stores. */
object AndroidAppUiHost : AppUiHost {
    override val swipeToPlayNext = AppSettings.swipeToPlayNext
    override val pinnedPlaylists = AppSettings.pinnedPlaylists
    override val librarySort = AppSettings.librarySort

    /**
     * BitChord Audio: a song shows as on the phone when any copy of its recording is: a
     * row of your file whose download was saved under its YouTube song (or the other way
     * round) showed no mark, so a downloaded list looked as if nothing was there.
     */
    @Composable
    override fun downloadedIds(): Set<String> {
        val saved by Downloads.saved.collectAsStateWithLifecycle()
        val links by com.music.bitchord.data.LocalLikes.links.collectAsStateWithLifecycle()
        return androidx.compose.runtime.remember(saved, links) { withCopies(saved.keys, links) }
    }

    private fun withCopies(keys: Set<String>, links: Map<String, String>): Set<String> {
        if (keys.isEmpty()) return keys
        val out = HashSet<String>(keys.size * 3)
        out.addAll(keys)
        runCatching {
            val ll = com.music.bitchord.data.library.LibraryLinks
            for (k in keys) {
                val rec = ll.recFor(k) ?: continue
                out.addAll(rec.ytm)
                ll.fileIdOf(rec.file)?.let(out::add)
            }
            for ((file, yt) in links) {
                if (file in keys) out.add(yt)
                if (yt in keys) out.add(file)
            }
        }
        return out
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
