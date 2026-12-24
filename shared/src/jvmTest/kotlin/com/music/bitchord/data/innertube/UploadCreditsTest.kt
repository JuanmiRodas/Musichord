package com.music.bitchord.data.innertube

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UploadCredits
import com.music.bitchord.data.model.byline
import com.music.bitchord.data.sources.TrackMatcher
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** BitChord Audio: a YouTube channel's name is never a song's artist, unless the channel is the artist's own. */
class UploadCreditsTest {

    @AfterTest
    fun reset() { UploadCredits.mapped = null }

    private fun run(text: String, page: String?) = if (page == null) """{"text":"$text"}""" else
        """{"text":"$text","navigationEndpoint":{"browseEndpoint":{"browseId":"UC1","browseEndpointContextSupportedConfigs":
           {"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_$page"}}}}}"""

    private fun watch(type: String) = """"watchEndpoint":{"videoId":"IbUuLxuOhkc","watchEndpointMusicSupportedConfigs":
        {"watchEndpointMusicConfig":{"musicVideoType":"MUSIC_VIDEO_TYPE_$type"}}}"""

    private fun parse(s: String) = Json.parseToJsonElement(s).jsonObject

    private fun row(title: String, credit: String, page: String?, type: String): Song = InnertubeParser.collectSongsDeep(parse(
        """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"IbUuLxuOhkc"},
            "overlay":{"playNavigationEndpoint":{${watch(type)}}},
            "flexColumns":[
              {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$title"}]}}},
              {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[${run(credit, page)},{"text":" • "},{"text":"326 views"},{"text":" • "},{"text":"2:55"}]}}}
            ]}}""",
    )).single()

    private fun queued(title: String, credit: String, page: String?, type: String): Song = InnertubeParser.parseWatchQueue(parse(
        """{"playlistPanelVideoRenderer":{"videoId":"IbUuLxuOhkc","title":{"runs":[{"text":"$title"}]},
            "longBylineText":{"runs":[${run(credit, page)},{"text":" • "},{"text":"326 views"}]},"navigationEndpoint":{${watch(type)}}}}""",
    )).single()

    private val ending = "One Piece - Ending 01 (Castellano)"

    @Test
    fun `an upload is by nobody known, wherever it is listed, and its channel is kept apart`() {
        val all = listOf(
            row(ending, "Desert La Spada", "USER_CHANNEL", "UGC"),
            row(ending, "Desert La Spada", null, "UGC"),
            queued(ending, "Desert La Spada", "USER_CHANNEL", "UGC"),
        )
        for (s in all) {
            assertEquals(UploadCredits.NO_ARTIST, s.artist)
            assertEquals("Desert La Spada", s.upload?.channel)
            assertEquals("Desert La Spada", s.byline)
            assertNull(s.artistId)
        }
    }

    @Test
    fun `the mapping says who sings it`() {
        UploadCredits.mapped = { id -> ("Memories" to "Diana Torres").takeIf { id == "IbUuLxuOhkc" } }
        val s = row(ending, "Desert La Spada", "USER_CHANNEL", "UGC")
        assertEquals("Memories" to "Diana Torres", s.title to s.artist)
        assertEquals(ending, s.upload?.title)
    }

    @Test
    fun `an artist's own page or official channel is the artist`() {
        UploadCredits.mapped = { "no" to "no" }
        for (s in listOf(row("New Rules", "Dua Lipa", "ARTIST", "OMV"), row("Live", "Dua Lipa", "ARTIST", "UGC"), queued("New Rules", "Dua Lipa", "ARTIST", "OMV"))) {
            assertEquals("Dua Lipa", s.artist)
            assertNull(s.upload)
        }
        UploadCredits.mapped = null
        assertEquals("Dua Lipa", row("New Rules", "DuaLipaVEVO", "USER_CHANNEL", "UGC").artist)
        assertEquals("ZARD", row("負けないで", "ZARD - Topic", "USER_CHANNEL", "UGC").artist)
        assertNull(UploadCredits.officialArtist("Ty Music Channel"))
        assertNull(UploadCredits.officialArtist("One Piece Official"))
    }

    @Test
    fun `a card on Home drops the channel too`() {
        fun card(page: String, type: String) = InnertubeParser.parseTwoRowItemsDeep(parse(
            """{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"$ending"}]},"navigationEndpoint":{${watch(type)}},
                "subtitle":{"runs":[${run("Desert La Spada", page)},{"text":" • "},{"text":"3.8K views"}]}}}""",
        )).single()
        val item = card("USER_CHANNEL", "UGC")
        assertEquals("Unknown artist • 3.8K views", item.subtitle)
        assertEquals(UploadCredits.NO_ARTIST, InnertubeParser.artistFromSubtitle(item.subtitle))
        assertEquals("Desert La Spada • 3.8K views", card("ARTIST", "OMV").subtitle)
    }

    @Test
    fun `a podcast episode keeps its show`() {
        assertEquals("Huberman Lab", queued("Sleep", "Huberman Lab", "USER_CHANNEL", "PODCAST_EPISODE").artist)
    }

    @Test
    fun `an upload is still matched by its channel`() {
        val cover = row("世界が終るまでは", "Ty Music Channel", "USER_CHANNEL", "UGC")
        assertEquals("Ty Music Channel", TrackMatcher.targetOf(cover).artist)
    }
}
