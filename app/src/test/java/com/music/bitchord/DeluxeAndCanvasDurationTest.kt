package com.music.bitchord

import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.canvas.AppleMusicCanvas
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.AlbumVersionContext
import com.music.bitchord.data.sources.HeardLinks
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.webdav.PcloudAlbums
import com.music.bitchord.playback.LiveTrackDuration
import com.music.bitchord.playback.smart.AudioCheck
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeluxeAndCanvasDurationTest {

    @Before
    fun setUp() {
        AlbumVersionContext.clearForTest()
    }

    @After
    fun tearDown() {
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

    private fun song(
        id: String,
        title: String,
        artist: String,
        album: String? = null,
        duration: String? = null,
        isVideo: Boolean = false,
    ) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
        albumName = album,
        isVideo = isVideo,
    )

    @Test
    fun symphonicReRecordingDoesNotPoisonGuapaOrBlockMasGuapaLikes() {
        val artist = "La Oreja de Van Gogh"
        val tracks = listOf(
            // Guapa (original studio cuts)
            track("Guapa", "Muñeca de Trapo", 236),
            track("Guapa", "Escapar", 214),
            track("Guapa", "Irreversible", 208),
            track("Guapa", "A Diez Centimetros de Ti", 230),
            track("Guapa", "V.O.S.", 139),
            track("Guapa", "Manhattan", 179),
            track("Guapa", "Mi Vida Sin Ti", 243),
            track("Guapa", "Cuantos Cuentos Cuento", 220),
            track("Guapa", "Escalera a la Luna", 343),
            track("Guapa", "Dolce Follia", 222),
            // Lo que te conté mientras te hacías la dormida
            track("Lo que te conté mientras te hacías la dormida", "Puedes Contar Conmigo", 237),
            track("Lo que te conté mientras te hacías la dormida", "20 de Enero", 223),
            track("Lo que te conté mientras te hacías la dormida", "Rosas", 236),
            track("Lo que te conté mientras te hacías la dormida", "Deseos de Cosas Imposibles", 189),
            track("Lo que te conté mientras te hacías la dormida", "Vestido Azul", 191),
            track("Lo que te conté mientras te hacías la dormida", "La Paz de Tus Ojos", 232),
            // Más Guapa (CD1 studio cuts + CD2 demo cuts properly labeled)
            track("Más Guapa", "Noche", 269),
            track("Más Guapa", "Dulce Locura", 230),
            track("Más Guapa", "Perdida", 261),
            track("Más Guapa", "Vuelve", 217),
            track("Más Guapa", "Apareces Tu", 274),
            track("Más Guapa", "V.O.S. (Maqueta)", 198),
            track("Más Guapa", "Cuantos Cuentos Cuento (Maqueta)", 208),
            track("Más Guapa", "La Paz de Tus Ojos (Maqueta)", 242),
            // Symphonic re-recording spanning earlier studio albums (untagged durations)
            track("Nuestra casa a la izquierda del tiempo", "Muñeca de Trapo", 260),
            track("Nuestra casa a la izquierda del tiempo", "Escapar", 235),
            track("Nuestra casa a la izquierda del tiempo", "Manhattan", 205),
            track("Nuestra casa a la izquierda del tiempo", "Puedes Contar Conmigo", 262),
            track("Nuestra casa a la izquierda del tiempo", "Rosas", 258),
            track("Nuestra casa a la izquierda del tiempo", "Vestido Azul", 215),
        )
        val profile = AlbumVersionContext.analyze(tracks)
        AlbumVersionContext.setProfileForTest(artist, profile)

        assertTrue(AlbumVersionContext.isAlternateVersionAlbum(artist, "Nuestra casa a la izquierda del tiempo"))
        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Guapa"))
        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Más Guapa"))
        assertFalse(AlbumVersionContext.areIncompatibleAlbums(artist, "Guapa", "Más Guapa"))
        assertTrue(
            OwnFileMatcher.sameRecording(
                "A Diez Centimetros de Ti", "Guapa", 230,
                "A Diez Centimetros de Ti", "Más Guapa", 231,
                artist = artist,
            ),
        )
    }

    @Test
    fun untaggedDemosDoNotLetSymphonicAlbumPoisonOriginalStudioAlbum() {
        val artist = "La Oreja de Van Gogh"
        val tracks = listOf(
            // Guapa
            track("Guapa", "Muñeca de Trapo", 236),
            track("Guapa", "Escapar", 214),
            track("Guapa", "Irreversible", 208),
            track("Guapa", "V.O.S.", 139),
            track("Guapa", "Manhattan", 179),
            track("Guapa", "Cuantos Cuentos Cuento", 220),
            // Earlier album
            track("Lo que te conté", "Puedes Contar Conmigo", 237),
            track("Lo que te conté", "Rosas", 236),
            track("Lo que te conté", "Vestido Azul", 191),
            // Another album with untagged demos (e.g. raw tags before LibraryLinks)
            track("Bonus Edition", "V.O.S.", 198),
            track("Bonus Edition", "Cuantos Cuentos Cuento", 208),
            track("Bonus Edition", "Unique Track 1", 210),
            track("Bonus Edition", "Unique Track 2", 220),
            track("Bonus Edition", "Unique Track 3", 230),
            track("Bonus Edition", "Unique Track 4", 240),
            track("Bonus Edition", "Unique Track 5", 250),
            track("Bonus Edition", "Unique Track 6", 260),
            // Symphonic re-recording
            track("Nuestra casa", "Muñeca de Trapo", 260),
            track("Nuestra casa", "Escapar", 235),
            track("Nuestra casa", "Manhattan", 205),
            track("Nuestra casa", "Puedes Contar Conmigo", 262),
            track("Nuestra casa", "Rosas", 258),
            track("Nuestra casa", "Vestido Azul", 215),
        )
        val profile = AlbumVersionContext.analyze(tracks)
        AlbumVersionContext.setProfileForTest(artist, profile)

        assertTrue(AlbumVersionContext.isAlternateVersionAlbum(artist, "Nuestra casa"))
        assertFalse(AlbumVersionContext.isAlternateVersionAlbum(artist, "Guapa"))
    }

    @Test
    fun pcloudAlbumsIsTakeChecksDurationForYouTubeAudioButSkipsVideos() {
        val demoYt = song("_N0z0827A5U", "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = null, duration = "4:02")
        val albumCut = song("y9bkDzV2pEI", "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = "Lo que te conté mientras te hacías la dormida", duration = "3:53")
        val sameLen = song("demoMatch12", "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = "Más Guapa", duration = "4:02")
        val musicVideo = song("vid12345678", "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = null, duration = "4:02", isVideo = true)

        assertFalse(PcloudAlbums.isTake(demoYt, albumCut))
        assertTrue(PcloudAlbums.isTake(demoYt, sameLen))
        assertTrue(PcloudAlbums.isTake(musicVideo, albumCut))
    }

    @Test
    fun appleMusicCanvasScoreRejectsWrongDurationWithoutAlbum() {
        fun hit(durationMs: Long) = buildJsonObject {
            put(
                "attributes",
                buildJsonObject {
                    put("name", "La Paz de Tus Ojos")
                    put("artistName", "La Oreja de Van Gogh")
                    put("albumName", "Lo que te conté mientras te hacías la dormida")
                    put("durationInMillis", durationMs)
                },
            )
        }

        // 4:02 demo (242 s) without album must NOT match 3:52 studio cut (232 s)
        assertNull(AppleMusicCanvas.score(hit(232_000L), "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = null, durationSec = 242))
        // Matching 4:02 cut (242 s) IS accepted
        assertNotNull(AppleMusicCanvas.score(hit(242_000L), "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = null, durationSec = 242))
    }

    @Test
    fun liveTrackDurationPreventsBlindStudioMatchForStandIn() {
        val standInId = "src:fe776e40-900e-4c24-9550-d6bae18f675e::RH__8u9e"
        val standIn = song(standInId, "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = null, duration = null)
        val albumCut = song("y9bkDzV2pEI", "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = "Lo que te conté mientras te hacías la dormida", duration = "3:53")
        val demoCut = song("demoMatch12", "La Paz de Tus Ojos", "La Oreja de Van Gogh", album = "Más Guapa", duration = "4:02")
        try {
            LiveTrackDuration.record(standInId, 242_000L)
            assertFalse(PcloudAlbums.isTake(standIn, albumCut))
            assertTrue(PcloudAlbums.isTake(standIn, demoCut))
        } finally {
            LiveTrackDuration.clear()
        }
    }

    @Test
    fun audioCheckLengthPairMatchesTrailingSilenceAndHiddenTracksOnly() {
        // Trailing silence: Cuantos Cuentos Cuento (3:46 vs 3:41 = 5 s)
        assertTrue(AlbumAppearances.isAudioCheckLengthPair(226, 221))
        // CD hidden track: Mi Vida Sin Ti (7:45 vs 4:03 = +222 s)
        assertTrue(AlbumAppearances.isAudioCheckLengthPair(465, 243))
        // Reverse (shorter song) is NOT a hidden-track splice
        assertFalse(AlbumAppearances.isAudioCheckLengthPair(243, 465))
        // Already matched by OwnFileMatcher.sameLength
        assertFalse(AlbumAppearances.isAudioCheckLengthPair(221, 222))
        // 13 s shorter maqueta is neither trailing silence nor hidden track
        assertFalse(AlbumAppearances.isAudioCheckLengthPair(208, 221))
        // Short cue (< 90 s)
        assertFalse(AlbumAppearances.isAudioCheckLengthPair(75, 65))
        // Shorter side < 120 s for hidden-track rule
        assertFalse(AlbumAppearances.isAudioCheckLengthPair(160, 80))
    }

    @Test
    fun heardLinksSameRecordingConnectsHiddenTrackAndTrailingSilenceInAlbumAppearances() {
        val guapaMiVida = song("qii03UQ-1Q4", "Mi Vida Sin Ti", "La Oreja de Van Gogh", album = "Guapa", duration = "4:03")
        val masGuapaMiVida = song("kB-t0-DN7Fs", "Mi Vida Sin Ti", "La Oreja de Van Gogh", album = "Más Guapa", duration = "7:45")
        val guapaCuantos = song("B9hphDQa6qw", "Cuantos Cuentos Cuento", "La Oreja de Van Gogh", album = "Guapa", duration = "3:41")
        val masGuapaCuantos = song("gwP8zNj7oh4", "Cuantos Cuentos Cuento", "La Oreja de Van Gogh", album = "Más Guapa", duration = "3:46")
        val masGuapaMaqueta = song("maqueta1234", "Cuantos Cuentos Cuento", "La Oreja de Van Gogh", album = "Más Guapa", duration = "3:28")
        try {
            HeardLinks.recordForTest("kB-t0-DN7Fs", "qii03UQ-1Q4", AudioCheck.Verdict.SAME)
            HeardLinks.recordForTest("gwP8zNj7oh4", "B9hphDQa6qw", AudioCheck.Verdict.SAME)
            assertTrue(AlbumAppearances.same(masGuapaMiVida, guapaMiVida))
            assertTrue(AlbumAppearances.same(masGuapaCuantos, guapaCuantos))
            assertFalse(AlbumAppearances.same(masGuapaMaqueta, guapaCuantos))
        } finally {
            HeardLinks.clearForTest()
        }
    }
}
