package com.music.bitchord.data.covers

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverOverrideScopingTest {

    private val parisUrl = "https://is1-ssl.mzstatic.com/image/thumb/Music124/v4/d9/ad/ca/d9adca49-6119-c775-479d-b57487887ccd/dj.xyubmmhi.jpg/1400x1400bb.jpg"
    private val elementalUrl = "https://example.com/elemental.jpg"
    private val soloHoneyUrl = "https://example.com/honey.jpg"
    private val soloGameUrl = "https://example.com/game.jpg"
    private val soloMyAllUrl = "https://example.com/myall.jpg"

    private fun hint(title: String, album: String?, sec: Int?): CoverOverrides.TrackHint =
        CoverOverrides.TrackHint(
            albumKey = album?.let(OwnFileMatcher::key)?.takeIf { it.isNotEmpty() },
            albumName = album,
            durationSec = sec,
            kinds = OwnFileMatcher.kindsOf(title, album),
        )

    private fun song(
        id: String,
        title: String,
        artist: String,
        album: String? = null,
        duration: String? = null,
    ) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        albumName = album,
        durationText = duration,
    )

    @Test
    fun peerUrlInferenceBlocksLegacyCoverOnDifferentAlbum() {
        val entries = mapOf(
            "lapazdetusojos|laorejadevangogh" to parisUrl,
            "bonustrack|laorejadevangogh" to parisUrl,
            "20deenero|laorejadevangogh" to parisUrl,
            "vestidoazul|laorejadevangogh" to parisUrl,
            "geografia|laorejadevangogh" to parisUrl,
            "perdóname|laorejadevangogh" to parisUrl,
        )
        val dormida = "Lo que te conté mientras te hacías la dormida"
        val tracksByBase = mapOf(
            "lapazdetusojos|laorejadevangogh" to listOf(
                hint("La Paz de Tus Ojos", dormida, 232),
                hint("La Paz de Tus Ojos", "Más Guapa", 242),
            ),
            "bonustrack|laorejadevangogh" to listOf(
                hint("Bonustrack", dormida, 185),
                hint("Bonustrack", "A las Cinco en el Astoria", 241),
            ),
            "20deenero|laorejadevangogh" to listOf(hint("20 de Enero", dormida, 223)),
            "vestidoazul|laorejadevangogh" to listOf(hint("Vestido Azul", dormida, 191)),
            "geografia|laorejadevangogh" to listOf(hint("Geografía", dormida, 196)),
            "perdóname|laorejadevangogh" to listOf(hint("Perdóname", dormida, 215)),
        )

        val inferred = CoverOverrides.inferLegacyUrlAlbums(entries, tracksByBase)[parisUrl]
        assertTrue(!inferred.isNullOrEmpty())

        assertTrue(
            CoverOverrides.allowsLegacy(
                song("y9bkDzV2pEI", "La Paz de Tus Ojos", "La Oreja de Van Gogh", dormida, "3:52"),
                dormida, 232, inferred, tracksByBase.getValue("lapazdetusojos|laorejadevangogh"), songIsLiked = true,
            ),
        )
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("mg1", "La Paz de Tus Ojos", "La Oreja de Van Gogh", "Más Guapa", "4:02"),
                "Más Guapa", 242, inferred, tracksByBase.getValue("lapazdetusojos|laorejadevangogh"), songIsLiked = false,
            ),
        )
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("ast1", "Bonustrack", "La Oreja de Van Gogh", "A las Cinco en el Astoria", "4:01"),
                "A las Cinco en el Astoria", 241, inferred, tracksByBase.getValue("bonustrack|laorejadevangogh"), songIsLiked = false,
            ),
        )
    }

    @Test
    fun peerUrlInferenceBlocksLegacyCoverWithoutAlbumWhenDurationDiffers() {
        val entries = mapOf(
            "lapazdetusojos|laorejadevangogh" to parisUrl,
            "20deenero|laorejadevangogh" to parisUrl,
            "vestidoazul|laorejadevangogh" to parisUrl,
        )
        val dormida = "Lo que te conté mientras te hacías la dormida"
        val tracksByBase = mapOf(
            "lapazdetusojos|laorejadevangogh" to listOf(
                hint("La Paz de Tus Ojos", dormida, 232),
                hint("La Paz de Tus Ojos", "Más Guapa", 242),
            ),
            "20deenero|laorejadevangogh" to listOf(hint("20 de Enero", dormida, 223)),
            "vestidoazul|laorejadevangogh" to listOf(hint("Vestido Azul", dormida, 191)),
        )
        val inferred = CoverOverrides.inferLegacyUrlAlbums(entries, tracksByBase)[parisUrl]

        // 4:02 maqueta without albumName must NOT inherit the Lo que te conté / Paris cover.
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("_N0z0827A5U", "La Paz de Tus Ojos", "La Oreja de Van Gogh", null, null),
                null, 242, inferred, tracksByBase.getValue("lapazdetusojos|laorejadevangogh"), songIsLiked = false,
            ),
        )
        // 3:53 studio cut without albumName IS allowed.
        assertTrue(
            CoverOverrides.allowsLegacy(
                song("y9bkDzV2pEI", "La Paz de Tus Ojos", "La Oreja de Van Gogh", null, null),
                null, 233, inferred, tracksByBase.getValue("lapazdetusojos|laorejadevangogh"), songIsLiked = true,
            ),
        )
    }

    @Test
    fun peerUrlInferenceIgnoresLiveAndUnofficialAlbumsWhenStudioExists() {
        val dormida = "Lo que te conté mientras te hacías la dormida"
        val lodvgEntries = mapOf(
            "lapazdetusojos|laorejadevangogh" to parisUrl,
            "bonustrack|laorejadevangogh" to parisUrl,
        )
        val lodvgTracks = mapOf(
            "lapazdetusojos|laorejadevangogh" to listOf(
                hint("La Paz de Tus Ojos", dormida, 232),
                hint("La Paz de Tus Ojos", "Rarezas", 232),
            ),
            "bonustrack|laorejadevangogh" to listOf(
                hint("Bonustrack", dormida, 185),
                hint("Bonustrack", "Rarezas", 185),
            ),
        )
        val lodvgInferred = CoverOverrides.inferLegacyUrlAlbums(lodvgEntries, lodvgTracks)[parisUrl]
        assertEquals(listOf(OwnFileMatcher.key(dormida)), lodvgInferred?.map { it.key })

        val fjEntries = mapOf(
            "eternalblue|fictionjunction" to elementalUrl,
            "yakusoku|fictionjunction" to elementalUrl,
        )
        val fjTracks = mapOf(
            "eternalblue|fictionjunction" to listOf(
                hint("Eternal Blue", "elemental", 273),
                hint("Eternal Blue", "Yuki Kajiura LIVE vol.#11 elemental Tour 2014", 278),
            ),
            "yakusoku|fictionjunction" to listOf(
                hint("Yakusoku", "elemental", 340),
                hint("Yakusoku", "Yuki Kajiura LIVE vol.#11 elemental Tour 2014", 367),
            ),
        )
        val fjInferred = CoverOverrides.inferLegacyUrlAlbums(fjEntries, fjTracks)[elementalUrl]
        assertEquals(listOf("elemental"), fjInferred?.map { it.key })
    }

    @Test
    fun soloUrlBlocksLiveAndClassicalVersionsWhenStudioExists() {
        val honeyTracks = listOf(
            hint("HONEY", "HONEY", 221),
            hint("HONEY", "1999 GRAND CROSS TOUR", 211),
            hint("HONEY", "RESET LIVE 000", 242),
        )
        assertTrue(
            CoverOverrides.allowsLegacy(
                song("h1", "HONEY", "L'Arc~en~Ciel", "HONEY", "3:41"),
                "HONEY", 221, null, honeyTracks, songIsLiked = true,
            ),
        )
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("h2", "HONEY", "L'Arc~en~Ciel", "1999 GRAND CROSS TOUR", "3:31"),
                "1999 GRAND CROSS TOUR", 211, null, honeyTracks, songIsLiked = false,
            ),
        )
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("h3", "HONEY", "L'Arc~en~Ciel", "RESET LIVE 000", "4:02"),
                "RESET LIVE 000", 242, null, honeyTracks, songIsLiked = false,
            ),
        )

        val myAllTracks = listOf(
            hint("MY ALL", "GUILTY", 326),
            hint("MY ALL", "ayumi hamasaki COUNTDOWN LIVE 2007-2008 Anniversary", 340),
        )
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("m2", "MY ALL", "ayumi hamasaki", "ayumi hamasaki COUNTDOWN LIVE 2007-2008 Anniversary", "5:40"),
                "ayumi hamasaki COUNTDOWN LIVE 2007-2008 Anniversary", 340, null, myAllTracks, songIsLiked = false,
            ),
        )

        val gameTracks = listOf(
            hint("GAME", "MY STORY", 256),
            hint("GAME", "MY STORY Classical", 280),
        )
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("g2", "GAME", "ayumi hamasaki", "MY STORY Classical", "4:40"),
                "MY STORY Classical", 280, null, gameTracks, songIsLiked = false,
            ),
        )
        assertTrue(
            CoverOverrides.allowsLegacy(
                song("g1", "GAME", "ayumi hamasaki", "MY STORY", "4:16"),
                "MY STORY", 256, null, gameTracks, songIsLiked = true,
            ),
        )

        // Ensure unused solo URL constants verify non-null sanity via inferLegacyUrlAlbums
        val soloEntries = mapOf(
            "honey|larcenciel" to soloHoneyUrl,
            "game|ayumihamasaki" to soloGameUrl,
            "myall|ayumihamasaki" to soloMyAllUrl,
        )
        val soloInferred = CoverOverrides.inferLegacyUrlAlbums(soloEntries, emptyMap())
        assertTrue(soloInferred.isEmpty())
    }

    @Test
    fun singleRecordingLegacyOverrideStillApplies() {
        val dormida = "Lo que te conté mientras te hacías la dormida"
        val tracks = listOf(hint("20 de Enero", dormida, 223))
        assertTrue(
            CoverOverrides.allowsLegacy(
                song("e1", "20 de Enero", "La Oreja de Van Gogh", dormida, "3:43"),
                dormida, 223, null, tracks, songIsLiked = true,
            ),
        )
    }

    @Test
    fun blindLookupWithoutAlbumOrDurationRejectsAmbiguousLegacyCover() {
        val entries = mapOf(
            "lapazdetusojos|laorejadevangogh" to parisUrl,
            "20deenero|laorejadevangogh" to parisUrl,
            "vestidoazul|laorejadevangogh" to parisUrl,
        )
        val dormida = "Lo que te conté mientras te hacías la dormida"
        val tracksByBase = mapOf(
            "lapazdetusojos|laorejadevangogh" to listOf(
                hint("La Paz de Tus Ojos", dormida, 232),
                hint("La Paz de Tus Ojos", "Más Guapa", 242),
            ),
            "20deenero|laorejadevangogh" to listOf(hint("20 de Enero", dormida, 223)),
            "vestidoazul|laorejadevangogh" to listOf(hint("Vestido Azul", dormida, 191)),
        )
        val inferred = CoverOverrides.inferLegacyUrlAlbums(entries, tracksByBase)[parisUrl]

        // Blind lookup (album == null, duration == null) must NOT guess Paris on an ambiguous title.
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("_N0z0827A5U", "La Paz de Tus Ojos", "La Oreja de Van Gogh", null, null),
                null, null, inferred, tracksByBase.getValue("lapazdetusojos|laorejadevangogh"), songIsLiked = false,
            ),
        )
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("_N0z0827A5U", "La Paz de Tus Ojos", "La Oreja de Van Gogh", null, null),
                null, null, inferred, tracksByBase.getValue("lapazdetusojos|laorejadevangogh"), songIsLiked = true,
            ),
        )
        // Once duration arrives: 233 s (studio cut) IS allowed; 242 s (Más Guapa maqueta) stays blocked.
        assertTrue(
            CoverOverrides.allowsLegacy(
                song("y9bkDzV2pEI", "La Paz de Tus Ojos", "La Oreja de Van Gogh", null, null),
                null, 233, inferred, tracksByBase.getValue("lapazdetusojos|laorejadevangogh"), songIsLiked = true,
            ),
        )
        assertFalse(
            CoverOverrides.allowsLegacy(
                song("_N0z0827A5U", "La Paz de Tus Ojos", "La Oreja de Van Gogh", null, null),
                null, 242, inferred, tracksByBase.getValue("lapazdetusojos|laorejadevangogh"), songIsLiked = false,
            ),
        )
    }

    @Test
    fun singleAlbumLikedTrackStillAllowsLegacyWhenMetadataSparse() {
        val entries = mapOf(
            "20deenero|laorejadevangogh" to parisUrl,
            "vestidoazul|laorejadevangogh" to parisUrl,
        )
        val dormida = "Lo que te conté mientras te hacías la dormida"
        val tracksByBase = mapOf(
            "20deenero|laorejadevangogh" to listOf(hint("20 de Enero", dormida, 223)),
            "vestidoazul|laorejadevangogh" to listOf(hint("Vestido Azul", dormida, 191)),
        )
        val inferred = CoverOverrides.inferLegacyUrlAlbums(entries, tracksByBase)[parisUrl]

        assertTrue(
            CoverOverrides.allowsLegacy(
                song("e1", "20 de Enero", "La Oreja de Van Gogh", null, null),
                null, null, inferred, tracksByBase.getValue("20deenero|laorejadevangogh"), songIsLiked = true,
            ),
        )
    }
}
