package com.music.bitchord

import com.music.bitchord.ui.screens.isSvgUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: a series page's title logo that is a vector must decode large, not at its nominal size. */
class SvgLogoUrlTest {
    @Test
    fun vectorsAreToldByTheirFile() {
        assertTrue(isSvgUrl("https://example.com/catalog/assets/anime/digimon/logo.svg"))
        assertTrue(isSvgUrl("https://example.com/logo.SVG?v=dafde8d9"))
    }

    @Test
    fun picturesKeepTheirOwnSize() {
        assertFalse(isSvgUrl("https://example.com/catalog/assets/anime/naruto/logo.png"))
        assertFalse(isSvgUrl("https://example.com/logo.png?from=logo.svg"))
    }
}
