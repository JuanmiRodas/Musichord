package com.music.bitchord.data.innertube

import com.music.bitchord.data.model.VersionTimeMap
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VersionPairTest {

    /** One queue row, typed as YouTube types it on the row's watch endpoint. */
    private fun panel(videoId: String, title: String, type: String, byline: String): String = """
        {
          "playlistPanelVideoRenderer": {
            "videoId": "$videoId",
            "title": { "runs": [ { "text": "$title" } ] },
            "longBylineText": { "runs": [ { "text": "$byline" } ] },
            "navigationEndpoint": { "watchEndpoint": {
              "videoId": "$videoId",
              "watchEndpointMusicSupportedConfigs": { "watchEndpointMusicConfig": { "musicVideoType": "$type" } }
            } }
          }
        }"""

    private val video = panel("omv1", "Song (Official Video)", "MUSIC_VIDEO_TYPE_OMV", "Artist • 10M views")
    private val audio = panel("atv1", "Song", "MUSIC_VIDEO_TYPE_ATV", "Artist • Album • 2024")

    // The video opens on 12s of dialogue, then plays the song through; the
    // numbers come as strings, the way protobuf's JSON writes an int64.
    private val segments = """
        "segmentMap": { "segment": [
          { "primaryVideoStartTimeMilliseconds": "12000",
            "counterpartVideoStartTimeMilliseconds": "0",
            "durationMilliseconds": "180000" }
        ] }"""

    private fun wrapper(primary: String, counterpart: String, segmentMap: String = segments) = Json.parseToJsonElement(
        """
        { "contents": [ { "playlistPanelVideoWrapperRenderer": {
            "primaryRenderer": $primary,
            "counterpart": [ { "counterpartRenderer": $counterpart${if (segmentMap.isBlank()) "" else ",$segmentMap"} } ]
        } } ] }""",
    )

    @Test
    fun videoAsPrimary_givesTheSongAndItsMap() {
        val pair = InnertubeParser.parseVersionPair(wrapper(video, audio), "omv1", wantAudio = true)!!

        assertEquals("atv1", pair.song.videoId)
        assertFalse(pair.song.isVideo)
        assertEquals(30_000L, pair.timeMap!!.map(42_000L))
    }

    @Test
    fun trackAsCounterpart_readsTheMapBackwards() {
        // Same pair, asked about from the video's side while YouTube put the
        // song first — the map has to come back the video's way round.
        val songFirst = Json.parseToJsonElement(
            """
            { "contents": [ { "playlistPanelVideoWrapperRenderer": {
                "primaryRenderer": $audio,
                "counterpart": [ { "counterpartRenderer": $video, "segmentMap": { "segment": [
                  { "primaryVideoStartTimeMilliseconds": 0,
                    "counterpartVideoStartTimeMilliseconds": 12000,
                    "durationMilliseconds": 180000 } ] } } ]
            } } ] }""",
        )
        val pair = InnertubeParser.parseVersionPair(songFirst, "omv1", wantAudio = true)!!

        assertEquals("atv1", pair.song.videoId)
        assertEquals(30_000L, pair.timeMap!!.map(42_000L))
    }

    @Test
    fun songToVideo() {
        val pair = InnertubeParser.parseVersionPair(wrapper(video, audio), "atv1", wantAudio = false)!!

        assertEquals("omv1", pair.song.videoId)
        assertTrue(pair.song.isVideo)
        assertEquals(42_000L, pair.timeMap!!.map(30_000L))
    }

    @Test
    fun wrongKindIsNotOffered() {
        // Already the song: there is no other song to switch to.
        assertNull(InnertubeParser.parseVersionPair(wrapper(audio, video), "atv1", wantAudio = true))
    }

    @Test
    fun pairWithoutSegmentsStillPairs() {
        val pair = InnertubeParser.parseVersionPair(wrapper(video, audio, segmentMap = ""), "omv1", wantAudio = true)!!

        assertEquals("atv1", pair.song.videoId)
        assertNull(pair.timeMap)
    }

    @Test
    fun unpairedQueueGivesNothing() {
        val plain = Json.parseToJsonElement("""{ "contents": [ $video ] }""")
        assertNull(InnertubeParser.parseVersionPair(plain, "omv1", wantAudio = true))
    }

    /** BitChord Audio: every row's pair is kept, whichever way round it comes; "none" only for the song asked about. */
    @Test
    fun songVideos_fromAWholeQueue() {
        val lone = panel("atv2", "Other", "MUSIC_VIDEO_TYPE_ATV", "Artist • Album • 2024")
        val queue = Json.parseToJsonElement("""{ "a": ${wrapper(video, audio)}, "b": [ $lone ] }""")

        val asked = InnertubeParser.parseSongVideos(queue, "atv2")
        assertEquals(listOf("atv1" to "omv1", "atv2" to null), asked.map { it.songId to it.videoId })
        assertEquals(42_000L, asked.first().timeMap!!.map(30_000L))
        assertEquals(listOf("atv1"), InnertubeParser.parseSongVideos(queue, "atv1").map { it.songId })
        assertEquals(listOf("atv1"), InnertubeParser.parseSongVideos(queue, "missing").map { it.songId })
        assertEquals(emptyList(), InnertubeParser.parseSongVideos(Json.parseToJsonElement("""{ "c": [ $video ] }"""), "omv1"))
    }

    @Test
    fun timeMap_landsWhereTheMusicResumesOutsideAStretch() {
        val map = VersionTimeMap(
            listOf(
                VersionTimeMap.Segment(fromStartMs = 10_000, toStartMs = 0, durationMs = 60_000),
                // A 20s skit in the video between the two halves.
                VersionTimeMap.Segment(fromStartMs = 90_000, toStartMs = 60_000, durationMs = 60_000),
            ),
        )

        assertEquals(0L, map.map(3_000L))            // intro
        assertEquals(50_000L, map.map(60_000L))      // first half
        assertEquals(60_000L, map.map(80_000L))      // skit
        assertEquals(90_000L, map.map(120_000L))     // second half
        assertEquals(120_000L, map.map(200_000L))    // outro
        assertEquals(120_000L, map.inverted().map(90_000L))
    }

    /** "Time" (Hikaru Utada): the stretch both share begins at 2:20 of the song, 1:23 of the video. */
    @Test
    fun follow_neverStandsStillOutsideAStretch() {
        val length = 231_000L
        val maps = listOf(
            VersionTimeMap(listOf(VersionTimeMap.Segment(140_500, 83_111, 127_500))),
            // A song with a longer start, and one with a gap ("Stand By You", "Windy Summer").
            VersionTimeMap(listOf(VersionTimeMap.Segment(47_741, 0, 181_742))),
            VersionTimeMap(listOf(VersionTimeMap.Segment(37_989, 20_000, 121_000), VersionTimeMap.Segment(168_000, 141_001, 50_466))),
        )
        for (map in maps) {
            var jumps = 0
            for (at in 0L until 200_000L step 1_000L) {
                val step = map.follow(at + 1_000, length) - map.follow(at, length)
                if (step != 1_000L) jumps++
            }
            // Once round the video's end at most, and once across a gap.
            assertTrue(jumps <= map.segments.size, "$jumps jumps")
            for (s in map.segments) assertEquals(map.map(s.fromStartMs + 5_000), map.follow(s.fromStartMs + 5_000, length))
        }
        val time = maps.first()
        assertEquals(82_111L, time.follow(139_500, length))
        assertEquals(length + 83_111 - 140_500, time.follow(0, length))
        assertTrue(time.comesRound(10_000))
        assertFalse(time.comesRound(100_000))
        // Past the last stretch it runs to the video's end, where the cover comes back.
        assertEquals(83_111L + 127_500 + 10_000, time.follow(278_000, length))
        assertEquals(0L, time.follow(0, null))
        assertEquals(0.43f, time.coverage(298_200), 0.01f)
    }
}
