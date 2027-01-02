package com.music.bitchord

import com.music.bitchord.data.ArtistTopTracks
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: external top-track ranking for artists mostly absent from YouTube Music. */
class ArtistTopTracksTest {

    private fun song(
        id: String,
        title: String,
        artist: String = "Tatsuro Yamashita (山下達郎)",
        album: String? = "Melodies",
        dur: String? = "4:15",
    ) = Song(videoId = id, title = title, artist = artist, thumbnailUrl = null, durationText = dur, albumName = album)

    @Test
    fun `nameVariants extracts primary and bilingual CJK names`() {
        assertEquals(listOf("Tatsuro Yamashita", "山下達郎"), ArtistTopTracks.nameVariants("Tatsuro Yamashita (山下達郎)"))
        assertEquals(listOf("Yuki Kajiura"), ArtistTopTracks.nameVariants("Yuki Kajiura"))
        assertEquals(listOf("Mariya Takeuchi", "竹内まりや"), ArtistTopTracks.nameVariants("Mariya Takeuchi（竹内まりや）"))
        assertTrue(ArtistTopTracks.nameVariants("   ").isEmpty())
    }

    @Test
    fun `needsExternalTopTracks activates for streaming-absent and local artists, skips full-YTM artists`() {
        assertTrue(ArtistTopTracks.needsExternalTopTracks(ytSongCount = 20, ytReleaseCount = 10, ownReleaseCount = 0, ownSongCount = 0, isLocalArtist = true))
        assertTrue(ArtistTopTracks.needsExternalTopTracks(ytSongCount = 0, ytReleaseCount = 1, ownReleaseCount = 19, ownSongCount = 176, isLocalArtist = false))
        assertTrue(ArtistTopTracks.needsExternalTopTracks(ytSongCount = 12, ytReleaseCount = 2, ownReleaseCount = 8, ownSongCount = 40, isLocalArtist = false))
        assertFalse(ArtistTopTracks.needsExternalTopTracks(ytSongCount = 20, ytReleaseCount = 12, ownReleaseCount = 3, ownSongCount = 15, isLocalArtist = false))
        assertFalse(ArtistTopTracks.needsExternalTopTracks(ytSongCount = 0, ytReleaseCount = 0, ownReleaseCount = 0, ownSongCount = 0, isLocalArtist = false))
    }

    @Test
    fun `parseLastFmTopTracks parses listeners or playcounts and ignores unknown entries`() {
        val json = """
            {"toptracks":{"track":[
              {"name":"Ride on Time","listeners":"180000","playcount":"900000"},
              {"name":"[unknown]","listeners":"999999"},
              {"name":"Sparkle","listeners":"250000","playcount":"1200000"},
              {"name":"Christmas Eve","playcount":"120000"}
            ]}}
        """.trimIndent()
        val parsed = ArtistTopTracks.parseLastFmTopTracks(json)
        assertEquals(
            listOf("Sparkle" to 250000L, "Ride on Time" to 180000L, "Christmas Eve" to 120000L),
            parsed,
        )
    }

    @Test
    fun `rankSongs orders by popularity, matches bilingual titles, prefers studio pCloud, deduplicates, and fills with liked studio`() {
        val pool = listOf(
            song("live_xmas", "CHRISTMAS EVE (Live)", album = "JOY", dur = "5:00"),
            song("yt_xmas", "CHRISTMAS EVE", album = "Melodies", dur = "4:16"),
            song("pc_xmas", "CHRISTMAS EVE (クリスマス・イブ)", album = "Melodies", dur = "4:16"),
            song("karaoke_kouki", "Koukiatsu Girl (Karaoke)", album = "Melodies", dur = "4:22"),
            song("pc_kouki", "Koukiatsu Girl (高気圧ガール)", album = "Melodies", dur = "4:22"),
            song("yt_sparkle", "Sparkle", album = "For You", dur = "4:13"),
            song("interlude", "Overture", album = "Go Ahead!", dur = "0:48"),
            song("liked_extra", "Blue Midnight", album = "Melodies", dur = "4:17"),
            song("plain_extra", "City Way", album = "Circus Town", dur = "3:39"),
        )
        val ranked = ArtistTopTracks.rankSongs(
            pool = pool,
            popularTitles = listOf("Sparkle", "Christmas Eve - 2013 Remaster", "Koukiatsu Girl"),
            isLiked = { it.videoId == "liked_extra" },
            isPcloud = { it.videoId.startsWith("pc_") || it.videoId in setOf("liked_extra", "plain_extra", "karaoke_kouki", "interlude") },
            limit = 5,
        )
        assertEquals(
            listOf("yt_sparkle", "pc_xmas", "pc_kouki", "liked_extra", "plain_extra"),
            ranked.map { it.videoId },
        )
    }

    @Test
    fun `pickPlayableCandidate matches plugin hits, allows artist in title when requested, and rejects junk or wrong runtime`() {
        val missing = song("missing:abc:1:1", "Onomatope ISLAND", artist = "Tatsuro Yamashita", album = "Onomatope Island / Move On", dur = "3:55")
        val karaoke = song("src:hq::k1", "Onomatope ISLAND (Karaoke)", artist = "Tatsuro Yamashita", dur = "3:55")
        val wrongLen = song("src:hq::w1", "Onomatope ISLAND", artist = "Tatsuro Yamashita", dur = "2:10")
        val wrongArtist = song("src:hq::a1", "Onomatope ISLAND", artist = "Random Cover", dur = "3:55")
        val saavnHit = song("src:jiosaavn::s1", "Onomatope ISLAND", artist = "Tatsuro Yamashita", dur = "3:53")
        val biliHit = song("src:bilibili::b1", "Onomatope ISLAND", artist = "uploader_99", album = "Tatsuro Yamashita 2025", dur = "3:55")

        assertEquals("src:jiosaavn::s1", com.music.bitchord.data.AlbumReference.pickPlayableCandidate(missing, listOf(karaoke, wrongLen, wrongArtist, saavnHit))?.videoId)
        assertEquals(null, com.music.bitchord.data.AlbumReference.pickPlayableCandidate(missing, listOf(biliHit), allowArtistInTitle = false))
        assertEquals("src:bilibili::b1", com.music.bitchord.data.AlbumReference.pickPlayableCandidate(missing, listOf(biliHit), allowArtistInTitle = true)?.videoId)
    }
}
