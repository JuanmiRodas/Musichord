package com.music.bitchord

import com.music.bitchord.data.ThumbnailBands
import com.music.bitchord.data.ThumbnailBands.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: the black YouTube adds round a thumbnail is taken off, a dark picture isn't touched. */
class ThumbnailBandsTest {
    private val black = 0xFF050505.toInt()
    private val lit = 0xFFC08040.toInt()

    private fun trim(w: Int = 480, h: Int = 360, pixel: (Int, Int) -> Int) = ThumbnailBands.picture(w, h) { row, at, from, to ->
        IntArray(to - from) { if (row) pixel(from + it, at) else pixel(at, from + it) }
    }

    private fun inside(b: Box) = trim { x, y -> if (x in b.left until b.right && y in b.top until b.bottom) lit else black }

    @Test
    fun `bands above and below, beside, and all round go`() {
        assertEquals(Box(0, 46, 480, 314), inside(Box(0, 45, 480, 315)))
        assertEquals(Box(101, 0, 379, 360), inside(Box(100, 0, 380, 360)))
        assertEquals(Box(157, 46, 323, 314), inside(Box(156, 45, 324, 315)))
    }

    @Test
    fun `a full, a black, a lopsided and a fading picture stay whole`() {
        val whole = Box(0, 0, 480, 360)
        assertEquals(whole, trim { _, _ -> lit })
        assertEquals(whole, trim { _, _ -> black })
        assertEquals(whole, inside(Box(150, 0, 480, 360)))
        assertEquals(whole, trim { x, _ -> val v = minOf(x, 479 - x) / 2; (0xFF shl 24) or (v shl 16) or (v shl 8) or v })
    }

    @Test
    fun `only thumbnails of videos`() {
        assertTrue(ThumbnailBands.isThumbnail("https://i.ytimg.com/vi/jklW6QUUf4k/hqdefault.jpg?sqp=x"))
        assertTrue(ThumbnailBands.isThumbnail("https://i.ytimg.com/vi_webp/jklW6QUUf4k/sddefault.webp"))
        assertFalse(ThumbnailBands.isThumbnail("https://lh3.googleusercontent.com/abc=w544-h544"))
    }
}
