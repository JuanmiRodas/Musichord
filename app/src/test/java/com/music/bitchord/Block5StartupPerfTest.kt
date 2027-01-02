package com.music.bitchord

import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.sources.AlbumVersionContext
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.download.DownloadedCopies
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Block5StartupPerfTest {

    private fun track(album: String, title: String, sec: Int?): AlbumVersionContext.TrackInfo =
        AlbumVersionContext.TrackInfo(
            albumKey = OwnFileMatcher.key(album),
            albumName = album,
            title = title,
            baseTitleKeys = AlbumVersionContext.baseTitleKeys(title),
            durationSec = sec,
            kinds = OwnFileMatcher.kindsOf(title, album),
        )

    @Test
    fun sameArtistFastPathsAndCachedFileKey() {
        assertTrue(OwnFileMatcher.sameArtist("Taylor Swift", "Taylor Swift"))
        assertTrue(OwnFileMatcher.sameArtist("Taylor Swift", "taylor swift"))
        assertTrue(OwnFileMatcher.sameArtist("Porno Graffitti", "Porno Graffitti & Friends"))
        assertFalse(OwnFileMatcher.sameArtist("ZARD", "B'z"))
        // Repeated call exercises cached ArtistParsed
        assertFalse(OwnFileMatcher.sameArtist("ZARD", "B'z"))
    }

    @Test
    fun analyzeIndexedByTitleKeyMatchesReRecordAndCompilationBehavior() {
        val tracks = listOf(
            track("Original One", "Song Alpha", 200),
            track("Original Two", "Song Beta", 210),
            track("Greatest Hits", "Song Alpha", 200),
            track("Greatest Hits", "Song Beta", 211),
            track("Re-Recorded 2025", "Song Alpha", 230),
            track("Re-Recorded 2025", "Song Beta", 240),
        )
        val profile = AlbumVersionContext.analyze(tracks)
        val altKey = OwnFileMatcher.key("Re-Recorded 2025")
        val hitsKey = OwnFileMatcher.key("Greatest Hits")
        assertTrue(altKey in profile.alternateAlbums)
        assertFalse(hitsKey in profile.alternateAlbums)

        AlbumVersionContext.releaseCache()
        DownloadedCopies.releaseCaches()
    }

    @Test
    fun recsForBatchEmptyAndUninitializedSafe() {
        assertEquals(emptyMap<String, LibraryLinks.Rec>(), LibraryLinks.recsForBatch(emptyList()))
        assertEquals(emptyMap<String, LibraryLinks.Rec>(), LibraryLinks.recsForBatch(listOf("abc123")))
    }
}
