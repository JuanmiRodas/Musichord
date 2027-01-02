package com.music.bitchord.ui.player

import com.music.bitchord.data.lyrics.LyricLine
import kotlin.test.Test
import kotlin.test.assertEquals

class ActiveLineIndexTest {
    private val lines = listOf(
        LyricLine(timeMs = 1_000L, text = ""),
        LyricLine(timeMs = 2_000L, text = "first"),
        LyricLine(timeMs = 4_000L, text = "second"),
        LyricLine(timeMs = 4_000L, text = "second-dup"),
        LyricLine(timeMs = 6_000L, text = ""),
        LyricLine(timeMs = 7_000L, text = "   "),
        LyricLine(timeMs = 9_000L, text = "third"),
    )

    @Test
    fun emptyListReturnsMinusOne() {
        assertEquals(-1, activeLineIndex(emptyList(), 5_000L))
        assertEquals(-1, activeLineIndex(emptyList(), 5_000L, requireSung = true))
    }

    @Test
    fun beforeFirstLineReturnsMinusOne() {
        assertEquals(-1, activeLineIndex(lines, 999L))
        assertEquals(-1, activeLineIndex(lines, 0L, requireSung = true))
    }

    @Test
    fun exactMatchAndDuplicateTimestampsReturnLastMatching() {
        assertEquals(0, activeLineIndex(lines, 1_000L))
        assertEquals(-1, activeLineIndex(lines, 1_000L, requireSung = true))
        assertEquals(1, activeLineIndex(lines, 2_000L))
        assertEquals(3, activeLineIndex(lines, 4_000L))
        assertEquals(3, activeLineIndex(lines, 5_500L))
        assertEquals(6, activeLineIndex(lines, 9_000L))
        assertEquals(6, activeLineIndex(lines, 20_000L))
    }

    @Test
    fun requireSungSkipsGapsAndBlankLines() {
        assertEquals(4, activeLineIndex(lines, 6_500L))
        assertEquals(3, activeLineIndex(lines, 6_500L, requireSung = true))
        assertEquals(5, activeLineIndex(lines, 7_500L))
        assertEquals(3, activeLineIndex(lines, 7_500L, requireSung = true))
    }
}
