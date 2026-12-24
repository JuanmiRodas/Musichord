package com.music.bitchord

import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.OwnFileMatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecordingSeparationTest {

    @Before
    fun setUp() {
        NotSame.clearForTest()
    }

    @After
    fun tearDown() {
        NotSame.clearForTest()
    }

    @Test
    fun `separates anniversary editions, re-recordings, dated mixes, and length-drifted re-recordings`() {
        assertFalse(
            OwnFileMatcher.sameRecording(
                "Tenía Tanto Que Darte (Edición 20 aniversario)",
                "20 años buscando los zapatos",
                206,
                "Tenía tanto que darte",
                "Retales de carnaval",
                208,
            ),
        )
        assertFalse(
            OwnFileMatcher.sameRecording(
                "Idiota (Edición 20 aniversario)",
                "20 años buscando los zapatos",
                198,
                "Idiota",
                "He perdido los zapatos",
                198,
            ),
        )
        assertFalse(
            OwnFileMatcher.sameRecording(
                "En qué estrella estará",
                "20 años buscando los zapatos",
                138,
                "En qué estrella estará",
                "He perdido los zapatos",
                210,
            ),
        )
        assertFalse(
            OwnFileMatcher.sameRecording("Love Story (Taylor's Version)", "Fearless", 235, "Love Story", "Fearless", 235),
        )
        assertFalse(
            OwnFileMatcher.sameRecording("Song (Re-recorded)", "Album", 200, "Song", "Album", 200),
        )
        assertFalse(
            OwnFileMatcher.sameRecording("Song (Nueva versión)", "Album", 200, "Song", "Album", 200),
        )
        assertFalse(
            OwnFileMatcher.sameRecording("SAKURA ドロップス (2024 Mix)", "Best", 298, "SAKURA ドロップス", "DEEP RIVER", 298),
        )
        assertFalse(
            OwnFileMatcher.sameRecording("Antártida (Acústica)", "Album", 210, "Antártida", "Album", 210),
        )
        assertFalse(
            OwnFileMatcher.sameRecording("Canción (Maqueta)", "Album", 210, "Canción", "Album", 210),
        )
    }

    @Test
    fun `does not index shared anniversary or remaster notes as title keys`() {
        val k1 = OwnFileMatcher.titleKeys("Tenía Tanto Que Darte (Edición 20 aniversario)")
        val k2 = OwnFileMatcher.titleKeys("Idiota (Edición 20 aniversario)")
        assertTrue(k1.intersect(k2).isEmpty())

        val r1 = OwnFileMatcher.titleKeys("Song A (2020 Remaster)")
        val r2 = OwnFileMatcher.titleKeys("Song B (2020 Remaster)")
        assertTrue(r1.intersect(r2).isEmpty())
    }

    @Test
    fun `keeps remasters, original mixes, bilingual names, and anniversary compilations linked`() {
        assertTrue(
            OwnFileMatcher.sameRecording("Song (2020 Remaster)", "Greatest Hits", 210, "Song", "Original Album", 211),
        )
        assertTrue(
            OwnFileMatcher.sameRecording("Song (20th Anniversary Remaster)", "Deluxe", 210, "Song", "Original Album", 210),
        )
        assertTrue(
            OwnFileMatcher.sameRecording("Song (Original Mix)", "Single", 210, "Song", "Album", 210),
        )
        assertTrue(
            OwnFileMatcher.sameRecording("Song (Album Version)", "Album", 210, "Song", "Single", 210),
        )
        assertTrue(
            OwnFileMatcher.sameRecording("Makenaide", "ZARD Best Request ~35th Anniversary~", 210, "Makenaide", "HOLD ME", 210),
        )
        assertTrue(
            OwnFileMatcher.sameRecording("カーマイン - Carmine", "Single", 220, "Carmine", "Single", 220),
        )
    }

    private fun song(
        id: String,
        title: String,
        artist: String,
        album: String?,
        duration: String?,
    ) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
        albumName = album,
        fromAutoplay = false,
    )

    @Test
    fun `LibraryLinks isOtherRecording rejects version and duration mismatches but allows compilation albums`() {
        val originalRec = LibraryLinks.Rec(
            id = "rec-1",
            file = "Nena Daconte/He perdido los zapatos/01 - En qué estrella estará.m4a",
            seconds = 210.0,
            kbps = 256,
            title = "En qué estrella estará",
            artist = "Nena Daconte",
            album = "He perdido los zapatos",
            ytm = listOf("yt_old", "yt_new_2026"),
            also = emptyList(),
            old = emptyList(),
        )
        val epTrackShort = song(
            id = "yt_new_2026",
            title = "En qué estrella estará",
            artist = "Nena Daconte",
            album = "20 años buscando los zapatos",
            duration = "2:18",
        )
        val originalTrack = song(
            id = "yt_old",
            title = "En qué estrella estará",
            artist = "Nena Daconte",
            album = "Grandes Éxitos ~20th Anniversary~",
            duration = "3:30",
        )
        assertTrue(LibraryLinks.isOtherRecording(originalRec, epTrackShort))
        assertFalse(LibraryLinks.isOtherRecording(originalRec, originalTrack))

        val teniaRec = LibraryLinks.Rec(
            id = "rec-2",
            file = "Nena Daconte/Retales de carnaval/01 - Tenía tanto que darte.m4a",
            seconds = 208.0,
            kbps = 256,
            title = "Tenía tanto que darte",
            artist = "Nena Daconte",
            album = "Retales de carnaval",
            ytm = listOf("yt_orig_tenia", "yt_tenia_2026"),
            also = emptyList(),
            old = emptyList(),
        )
        val tenia2026 = song(
            id = "yt_tenia_2026",
            title = "Tenía Tanto Que Darte (Edición 20 aniversario)",
            artist = "Nena Daconte",
            album = "20 años buscando los zapatos",
            duration = "3:26",
        )
        assertTrue(LibraryLinks.isOtherRecording(teniaRec, tenia2026))
    }

    @Test
    fun `NotSame addAll blocks pairs reactively and prevents LocalLikes linking and lookup`() {
        val before = NotSame.version.value
        val epSong = song(
            id = "yt_new_tenia",
            title = "Tenía Tanto Que Darte (Edición 20 aniversario)",
            artist = "Nena Daconte",
            album = "20 años buscando los zapatos",
            duration = "3:26",
        )
        val origSong = song(
            id = "yt_orig_tenia",
            title = "Tenía tanto que darte",
            artist = "Nena Daconte",
            album = "Retales de carnaval",
            duration = "3:28",
        )

        // Even before explicit NotSame, incompatible versions are rejected by youTubeOf(..., song).
        LocalLikes.alias(epSong.videoId, origSong.videoId)
        LocalLikes.saw(origSong)
        assertNull(LocalLikes.youTubeOf(epSong.videoId, epSong))
        LocalLikes.unlink(epSong.videoId, origSong.videoId)

        // Blocking via NotSame.addAll bumps version, blocks symmetrically, and prevents re-linking.
        NotSame.addAll(epSong.videoId, listOf(origSong.videoId, "webdav:Nena Daconte/tenia.m4a"))
        assertTrue(NotSame.version.value > before)
        assertTrue(NotSame.blocked(epSong.videoId, origSong.videoId))
        assertTrue(NotSame.blocked("webdav:Nena Daconte/tenia.m4a", epSong.videoId))
        assertFalse(NotSame.blocked(origSong.videoId, "webdav:Nena Daconte/tenia.m4a"))

        LocalLikes.link(epSong, origSong)
        LocalLikes.alias(epSong.videoId, origSong.videoId)
        assertNull(LocalLikes.youTubeOf(epSong.videoId))
        assertEquals(setOf(epSong.videoId), LocalLikes.sameAs(epSong.videoId))
    }

    /** A single that ends in a little more silence than the best-of's cut. */
    @Test
    fun `a few seconds of silence at the end are the same recording`() {
        fun same(a: Int, b: Int, titleB: String = "Song", albumB: String = "Best Of") =
            OwnFileMatcher.sameRecording("Song", "Song", a, titleB, albumB, b, artist = "Someone")
        assertTrue(same(272, 269))
        assertTrue(same(262, 258))
        assertFalse(same(272, 267))
        // In a short cue they are music.
        assertFalse(same(73, 69))
        // Another version is one whatever it lasts.
        assertFalse(same(272, 269, titleB = "Song ~Instrumental~"))
        assertFalse(same(272, 269, titleB = "Song (Orchestra Version-Live)"))
        assertFalse(same(272, 269, albumB = "LIVE 2010 at the Hall"))
        assertFalse(same(272, 269, titleB = "Song -groove mix-"))
        assertFalse(same(272, 269, titleB = "Song (Less Vocal)"))
        assertFalse(same(272, 269, titleB = "Song (2)"))
        assertTrue(same(272, 269, titleB = "Song (ソング)"))
    }

    /** What is playing is marked in a list by the rule its star goes by. */
    @Test
    fun `the row marked as playing is the same recording`() {
        fun song(id: String, title: String, album: String, length: String?) =
            Song(videoId = id, title = title, artist = "Someone", thumbnailUrl = null, albumName = album, durationText = length)
        val playing = song("aaaaaaaaaaa", "Song", "Song", "4:32")
        assertTrue(AlbumAppearances.isPlaying(song("bbbbbbbbbbb", "Song", "Best Of", "4:29"), playing))
        assertFalse(AlbumAppearances.isPlaying(song("ccccccccccc", "Song", "LIVE 2010 at the Hall", "4:31"), playing))
        assertFalse(AlbumAppearances.isPlaying(song("ddddddddddd", "Song", "Best Of", "5:24"), playing))
        assertTrue(AlbumAppearances.isPlaying(song("eeeeeeeeeee", "Song", "Best Of", null), playing))
    }

    @Test
    fun `a title written twice after a dash is the same name, and its English version another song`() {
        val file = Song("a1", "RE:I AM", "Aimer", null, albumName = "RE:I AM EP", durationText = "5:47")
        val liked = Song("b2", "RE:I AM - Re: I Am", "Aimer", null, albumName = "Midnight Sun", durationText = "5:46")
        val english = Song("c3", "RE:I AM -English ver.- - RE:I AM -English Version-", "SawanoHiroyuki[nZk], Aimer", null, albumName = "UnChild", durationText = "5:48")
        assertTrue(AlbumAppearances.isPlaying(liked, file))
        assertTrue(AlbumAppearances.isPlaying(file, liked))
        assertFalse(AlbumAppearances.isPlaying(english, file))
        assertTrue(OwnFileMatcher.sameRecording("RE:I AM -English ver.-", "UnChild", 347, english.title, "UnChild", 348))
    }

    @Test
    fun `without vocal is no name of a song`() {
        assertFalse(OwnFileMatcher.titleKeys("Prototype (without Vocal)").any { it in OwnFileMatcher.titleKeys("Little Bird (without vocal)") })
    }

    @Test
    fun `a short artist name with its other script in brackets is that artist, and another version another song`() {
        assertTrue(OwnFileMatcher.sameArtist("AiM (前田愛)", "AiM"))
        assertTrue(OwnFileMatcher.sameArtist("Hiroshi Kamiya (神谷浩史)", "Trafalgar Law (Hiroshi Kamiya)"))
        assertFalse(OwnFileMatcher.sameArtist("AiM (前田愛)", "Aimer"))
        assertFalse(OwnFileMatcher.sameArtist("ABC (UK)", "XYZ (UK)"))
        val single = Song("a1", "Keep On", "AiM (前田愛)", null, albumName = "Keep On", durationText = "4:58")
        val bestOf = Song("b2", "keep on", "AiM", null, albumName = "All The Best", durationText = "4:56")
        val version = Song("c3", "keep on ~tri.Version~", "AiM", null, albumName = "All The Best 2", durationText = "4:56")
        assertEquals(AlbumAppearances.keyOf(single.title, single.artist), AlbumAppearances.keyOf(bestOf.title, bestOf.artist))
        assertTrue(AlbumAppearances.isPlaying(single, bestOf))
        assertFalse(AlbumAppearances.isPlaying(single, version))
    }
}
