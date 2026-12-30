package com.music.bitchord.data.innertube

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json

/** BitChord Audio: a playlist row that shows one version of a song and is kept under another. */
class RowIdsTest {
    @Test fun `every id of the row, once`() {
        val row = Json.parseToJsonElement(
            """{"playlistItemData":{"videoId":"zJwEMXlLOfY","playlistSetVideoId":"ABCDEF012345"},"menu":{"items":[
            {"likeEndpoint":{"target":{"videoId":"Zturi4WRpWM"}}},{"actions":[{"removedVideoId":"Zturi4WRpWM"}]},{"videoId":"short"}]}}""",
        )
        assertEquals(setOf("zJwEMXlLOfY", "Zturi4WRpWM"), InnertubeParser.rowIds(row))
        RowIds.note("zJwEMXlLOfY", InnertubeParser.rowIds(row))
        assertEquals(setOf("Zturi4WRpWM"), RowIds.of("zJwEMXlLOfY"))
        RowIds.note("zJwEMXlLOfY", setOf("zJwEMXlLOfY"))
        assertEquals(emptySet<String>(), RowIds.of("zJwEMXlLOfY"))
    }
}
