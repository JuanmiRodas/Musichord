package com.music.bitchord.data.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: on mobile data the song links wait for Wi-Fi. */
class LibraryLinksOnDataTest {
    private val hour = 60 * 60_000L
    private val now = 1_000 * hour

    private fun asks(wifi: Boolean, checked: Long = 0, matched: Long = now - hour, kept: Boolean = true) =
        LibraryLinks.asksNow(wifi, now, checked, matched, kept)

    @Test fun wifiAsksEveryHalfHour() {
        assertTrue(asks(wifi = true))
        assertFalse(asks(wifi = true, checked = now - hour / 4))
        assertTrue(asks(wifi = true, checked = now - hour))
    }

    @Test fun dataWaitsForWifi() {
        assertFalse(asks(wifi = false))
        assertFalse("nor after opening the app again", asks(wifi = false, matched = now - 71 * hour))
    }

    @Test fun dataIsUsedWithNoCopyOrThreeDaysWithoutWifi() {
        assertTrue(asks(wifi = false, kept = false))
        assertTrue(asks(wifi = false, matched = now - 72 * hour))
        assertFalse("not again at once if it failed", asks(wifi = false, checked = now - hour, matched = now - 72 * hour))
    }
}
