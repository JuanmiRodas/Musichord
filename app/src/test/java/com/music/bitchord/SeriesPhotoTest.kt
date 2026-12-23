package com.music.bitchord

import com.music.bitchord.data.catalog.SeriesDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BitChord Audio: the round picture of a series is found from its page's id. */
class SeriesPhotoTest {
    @Test
    fun aSeriesPageNamesItsSeries() {
        assertEquals("pokemon", SeriesDisplay.idOf("series:anime/pokemon"))
        assertEquals("puzzle-bobble", SeriesDisplay.idOf("series:games/puzzle-bobble#album/abc"))
    }

    @Test
    fun anArtistPageNamesNone() {
        assertNull(SeriesDisplay.idOf("UCabc/def"))
        assertNull(SeriesDisplay.idOf("series:anime/"))
        assertNull(SeriesDisplay.idOf("series:anime"))
    }
}
