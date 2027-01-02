package com.music.bitchord

import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.dna.SongDna
import com.music.bitchord.data.model.Song
import com.music.bitchord.ui.components.originalReleaseOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OriginalReleaseTest {

    private fun song(album: String? = null, albumId: String? = null, thumb: String? = null) = Song(
        videoId = "_N0z0827A5U",
        title = "La Paz de Tus Ojos (Maqueta)",
        artist = "La Oreja de Van Gogh",
        thumbnailUrl = thumb,
        albumName = album,
        albumId = albumId,
    )

    private fun dna(
        album: String? = null,
        releaseDate: String? = null,
        stats: Map<String, String> = emptyMap(),
    ) = SongDna.Dna(
        key = "lapazdetusojos|laorejadevangogh",
        title = "La Paz de Tus Ojos",
        artist = "La Oreja de Van Gogh",
        fetchedAt = 1L,
        album = album,
        releaseDate = releaseDate,
        stats = stats,
    )

    @Test
    fun singleBeatsLaterAlbumAndCompilationAndMergesBrowseIdAndCover() {
        val result = originalReleaseOf(
            song = song(album = "Más Guapa"),
            dna = dna(
                album = "París",
                releaseDate = "2004-05-01",
                stats = mapOf(
                    "original_release" to "París",
                    "original_release_type" to "single",
                    "original_release_date" to "2004-05-01",
                ),
            ),
            yt = null,
            albums = listOf(
                AlbumAppearances.Album("Grandes Éxitos", "MPREb_comp", "YouTube Music", cover = "https://comp", type = "compilation", date = "2008"),
                AlbumAppearances.Album("Más Guapa", "MPREb_mg", "YouTube Music", cover = "https://mg", type = "album", date = "2006"),
                AlbumAppearances.Album("París", "MPREb_paris", "YouTube Music", cover = "https://paris", type = "single", date = "2004"),
            ),
        )
        assertEquals("París", result?.title)
        assertEquals("single", result?.type)
        assertEquals("2004", result?.year)
        assertEquals("MPREb_paris", result?.browseId)
        assertEquals("https://paris", result?.cover)
    }

    @Test
    fun compilationIgnoredWhenNonCompilationExistsAndUsedOnlyIfAlone() {
        val withStudio = originalReleaseOf(
            song = song(),
            dna = null,
            yt = null,
            albums = listOf(
                AlbumAppearances.Album("Best Of", "MPREb_best", "YouTube Music", type = "compilation", date = "2001"),
                AlbumAppearances.Album("Debut", "MPREb_debut", "YouTube Music", type = "album", date = "2003"),
            ),
        )
        assertEquals("Debut", withStudio?.title)
        assertEquals("album", withStudio?.type)

        val compOnly = originalReleaseOf(
            song = song(),
            dna = null,
            yt = null,
            albums = listOf(
                AlbumAppearances.Album("Best Of", "MPREb_best", "YouTube Music", type = "compilation", date = "2001"),
            ),
        )
        assertEquals("Best Of", compOnly?.title)
        assertEquals("compilation", compOnly?.type)
    }

    @Test
    fun fallsBackToSongAlbumOrNull() {
        val fallback = originalReleaseOf(
            song = song(album = "Más Guapa", albumId = "MPREb_mg", thumb = "https://thumb"),
            dna = null,
            yt = null,
            albums = emptyList(),
        )
        assertEquals("Más Guapa", fallback?.title)
        assertEquals("MPREb_mg", fallback?.browseId)
        assertEquals("https://thumb", fallback?.cover)

        assertNull(originalReleaseOf(song(), null, null, emptyList()))
    }
}
