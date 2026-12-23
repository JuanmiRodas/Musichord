package com.music.bitchord

import com.music.bitchord.data.SongLinks
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.AlbumVersionContext
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.OwnFileMatcher
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AlbumVersionContextTest {

    @Before
    fun setUp() {
        NotSame.clearForTest()
        AlbumVersionContext.clearForTest()
    }

    @After
    fun tearDown() {
        NotSame.clearForTest()
        AlbumVersionContext.clearForTest()
    }

    private fun track(album: String, title: String, sec: Int?): AlbumVersionContext.TrackInfo =
        AlbumVersionContext.TrackInfo(
            albumKey = OwnFileMatcher.key(album),
            albumName = album,
            title = title,
            baseTitleKeys = AlbumVersionContext.baseTitleKeys(title),
            durationSec = sec,
            kinds = OwnFileMatcher.kindsOf(title, album),
        )

    private fun song(id: String, title: String, artist: String, album: String?, duration: String?) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
        albumName = album,
        fromAutoplay = false,
    )

    @Test
    fun `career-spanning re-recording album is detected while compilation stays compatible`() {
        val artist = "Test Diva"
        val tracks = listOf(
            // Original studio albums
            track("Debut Album", "Alpha Song", 240),
            track("Debut Album", "Beta Song", 215),
            track("Second Album", "Gamma Song", 230),
            track("Second Album", "Delta Song", 200),
            track("Third Album", "Epsilon Song", 260),
            // Career-spanning re-recording (e.g. "4.0"): mostly different lengths + 1 coincidentally identical length
            track("4.0", "Alpha Song", 275),
            track("4.0", "Beta Song", 195),
            track("4.0", "Gamma Song", 252),
            track("4.0", "Delta Song", 200),
            // True compilation holding original studio recordings
            track("Grandes Éxitos", "Alpha Song", 240),
            track("Grandes Éxitos", "Beta Song", 216),
            track("Grandes Éxitos", "Gamma Song", 229),
            track("Grandes Éxitos", "Delta Song", 201),
            track("Grandes Éxitos", "Epsilon Song", 260),
        )

        val profile = AlbumVersionContext.analyze(tracks)
        AlbumVersionContext.setProfileForTest(artist, profile)

        assertTrue(AlbumVersionContext.isAlternateVersionAlbum(artist, "4.0"))
        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Grandes Éxitos"))
        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Debut Album"))

        // Alternate album blocked against originals, compilations, and null album
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "4.0", "Debut Album"))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "4.0", "Second Album"))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "4.0", "Grandes Éxitos"))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "4.0", null))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, null, "4.0"))

        // Same album remains compatible
        assertFalse(AlbumVersionContext.areIncompatibleAlbums(artist, "4.0", "4.0"))

        // Compilation remains compatible with originals
        assertFalse(AlbumVersionContext.areIncompatibleAlbums(artist, "Grandes Éxitos", "Debut Album"))
        assertFalse(AlbumVersionContext.areIncompatibleAlbums(artist, "Grandes Éxitos", "Second Album"))

        // Even the track with identical duration (200s) is rejected by OwnFileMatcher.sameRecording when artist is passed
        assertFalse(
            OwnFileMatcher.sameRecording(
                "Delta Song", "4.0", 200,
                "Delta Song", "Second Album", 200,
                artist = artist,
            ),
        )
    }

    @Test
    fun `anniversary re-recording album blocks untagged same-duration track via context and LibraryLinks`() {
        val artist = "Test Duo"
        val tracks = listOf(
            track("First LP", "Star Track", 210),
            track("First LP", "Moon Track", 198),
            track("Second LP", "Sun Track", 208),
            // Anniversary album: 2 explicit/drifted tracks + 1 untagged same-duration track
            track("20 Years Later", "Star Track", 138),
            track("20 Years Later", "Sun Track (Edición 20 aniversario)", 206),
            track("20 Years Later", "Moon Track", 198),
        )

        val profile = AlbumVersionContext.analyze(tracks)
        AlbumVersionContext.setProfileForTest(artist, profile)

        assertTrue(AlbumVersionContext.isAlternateVersionAlbum(artist, "20 Years Later"))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "20 Years Later", "First LP"))
        assertFalse(
            OwnFileMatcher.sameRecording(
                "Moon Track", "20 Years Later", 198,
                "Moon Track", "First LP", 198,
                artist = artist,
            ),
        )

        val origRec = LibraryLinks.Rec(
            id = "rec-moon",
            file = "Test Duo/First LP/02 - Moon Track.m4a",
            seconds = 198.0,
            kbps = 256,
            title = "Moon Track",
            artist = artist,
            album = "First LP",
            also = emptyList(),
            ytm = listOf("yt_orig", "yt_anniv"),
            old = emptyList(),
        )
        val annivSong = song("yt_anniv", "Moon Track", artist, "20 Years Later", "3:18")
        assertTrue(LibraryLinks.isOtherRecording(origRec, annivSong))

        val origSong = song("yt_orig", "Moon Track", artist, "First LP", "3:18")
        assertFalse(LibraryLinks.isOtherRecording(origRec, origSong))
    }

    @Test
    fun `untagged live album spanning multiple studio albums is detected as alternate`() {
        val artist = "Concert Band"
        val tracks = listOf(
            track("Studio One", "Opening Song", 200),
            track("Studio One", "Ballad Song", 240),
            track("Studio Two", "Anthem Song", 210),
            // No "Live" or "Directo" keywords anywhere
            track("Madison Square 2025", "Opening Song", 235),
            track("Madison Square 2025", "Ballad Song", 285),
            track("Madison Square 2025", "Anthem Song", 260),
        )

        val profile = AlbumVersionContext.analyze(tracks)
        AlbumVersionContext.setProfileForTest(artist, profile)

        assertTrue(AlbumVersionContext.isAlternateVersionAlbum(artist, "Madison Square 2025"))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "Madison Square 2025", "Studio One"))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "Madison Square 2025", "Studio Two"))
    }

    @Test
    fun `one-to-one re-recording between two albums marks pair incompatible without blaming album alone`() {
        val artist = "Pair Artist"
        val tracks = listOf(
            track("Original LP", "Track A", 200),
            track("Original LP", "Track B", 210),
            track("Original LP", "Track C", 220),
            track("Revisited LP", "Track A", 230),
            track("Revisited LP", "Track B", 245),
            track("Revisited LP", "Track C", 220),
        )

        val profile = AlbumVersionContext.analyze(tracks)
        AlbumVersionContext.setProfileForTest(artist, profile)

        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Original LP"))
        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Revisited LP"))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "Original LP", "Revisited LP"))
        assertTrue(AlbumVersionContext.areIncompatibleAlbums(artist, "Revisited LP", "Original LP"))
    }

    @Test
    fun `true compilation with one radio edit stays compatible with originals`() {
        val artist = "Pop Artist"
        val studioTracks = (1..10).map { i ->
            track("Album ${(i + 1) / 2}", "Hit Song $i", 200 + i * 5)
        }
        val bestOfTracks = (1..10).map { i ->
            val len = if (i == 5) 200 + i * 5 - 30 else 200 + i * 5 + (if (i % 2 == 0) 1 else 0)
            track("Best Collection", "Hit Song $i", len)
        }

        val profile = AlbumVersionContext.analyze(studioTracks + bestOfTracks)
        AlbumVersionContext.setProfileForTest(artist, profile)

        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Best Collection"))
        for (a in 1..5) {
            assertFalse(AlbumVersionContext.areIncompatibleAlbums(artist, "Best Collection", "Album $a"))
        }
    }

    @Test
    fun `an album whose songs have remixes and live takes elsewhere is no album of versions`() {
        val artist = "Night Singer"
        val tracks = listOf(
            track("Studio LP", "First - 1st", 347),
            track("Studio LP", "Second", 273),
            track("Studio LP", "Third", 284),
            track("Studio LP", "Fourth", 309),
            track("Studio LP", "Fifth", 359),
            track("Studio LP", "Sixth (Re-echoed by Somebody)", 350),
            track("First EP", "First", 347),
            track("First EP", "Sixth", 355),
            track("Remix EP", "Second (A Remix)", 225),
            track("Remix EP", "Fourth (B Remix)", 244),
            track("Other Single", "Third (Live at Hall)", 299),
            track("Other Single", "Fifth (Live at Hall)", 374),
        )
        AlbumVersionContext.setProfileForTest(artist, AlbumVersionContext.analyze(tracks))

        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Studio LP"))
        assertTrue(OwnFileMatcher.sameRecording("First", "First EP", 347, "First - 1st", "Studio LP", 346, artist = artist))
    }

    @Test
    fun `a single whose song has an album version keeps its other songs`() {
        val artist = "Quiet Singer"
        val tracks = listOf(
            track("The Single", "Model", 342),
            track("The Single", "Rain", 281),
            track("The Single", "Model (without Vocal)", 342),
            track("The Single", "Rain (without Vocal)", 281),
            track("The Album", "Model ～Album version", 387),
            track("The Album", "Rain", 285),
            track("Another Single", "Bird (without vocal)", 305),
        )
        AlbumVersionContext.setProfileForTest(artist, AlbumVersionContext.analyze(tracks))

        assertTrue(OwnFileMatcher.sameRecording("Rain", "The Single", 281, "Rain", "The Album", 285, artist = artist))
        assertFalse(OwnFileMatcher.sameRecording("Model", "The Single", 342, "Model ～Album version", "The Album", 387, artist = artist))
        assertFalse(OwnFileMatcher.sameRecording("Rain (without Vocal)", "The Single", 281, "Rain", "The Album", 285, artist = artist))
    }

    @Test
    fun `unlinkFrom blocks non-canonical pCloud file and bumps NotSame version`() {
        val before = NotSame.version.value
        val altFile = song(
            id = "webdav:https://webdav.pcloud.com/Biblioteca/Artist/4.0/01%20-%20Song.m4a",
            title = "Song",
            artist = "Artist",
            album = "4.0",
            duration = "4:00",
        )
        val origYtId = "yt_original_song"
        val canonicalFileId = "webdav:https://webdav.pcloud.com/Biblioteca/Artist/Original/01%20-%20Song.m4a"

        SongLinks.unlinkFrom(altFile, origYtId)

        assertTrue(NotSame.version.value > before)
        assertTrue(NotSame.blocked(altFile.videoId, origYtId))
        // Unrelated original file <-> YouTube ID stays unblocked
        assertFalse(NotSame.blocked(canonicalFileId, origYtId))
    }
}
