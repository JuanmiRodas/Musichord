package com.music.bitchord.data.innertube

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** BitChord Audio: the play count a search row states, in the languages the app asks in. */
class PlayCountTest {
    @Test
    fun readsWhatTheRowSays() {
        assertEquals(33_000_000L, InnertubeParser.playCount("33 M reproducciones"))
        assertEquals(5_900L, InnertubeParser.playCount("5,9 K reproducciones"))
        assertEquals(929L, InnertubeParser.playCount("929 reproducciones"))
        assertEquals(2_300_000_000L, InnertubeParser.playCount("2.3B plays"))
        assertEquals(1_200_000_000L, InnertubeParser.playCount("1,2 mil M reproducciones"))
        assertEquals(59_000L, InnertubeParser.playCount("5.9万 回再生"))
        assertNull(InnertubeParser.playCount("1989 (Taylor's Version)"))
        assertNull(InnertubeParser.playCount("Kylie"))
    }
}
