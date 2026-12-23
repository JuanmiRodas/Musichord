package com.music.bitchord.data

import android.graphics.Bitmap
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import coil3.request.transformations
import coil3.size.Size
import coil3.transform.Transformation

/**
 * BitChord Audio: YouTube's thumbnails without the black YouTube puts around a picture of another
 * shape — above and below a wide video, on both sides of a tall cover, or all round. The bands are
 * part of the picture, so filling a square with it still showed them.
 *
 * Only thumbnails of videos: an album's own cover may be black to the edge on purpose.
 */
class ThumbnailBands : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data as? String ?: return chain.proceed()
        if (!isThumbnail(url)) return chain.proceed()
        // As a transformation the trimmed picture is what the memory cache keeps: it is done once.
        return chain.withRequest(request.newBuilder().transformations(listOf(Trim) + request.transformations).build()).proceed()
    }

    private object Trim : Transformation() {
        override val cacheKey = "thumbnail-bands-1"

        override suspend fun transform(input: Bitmap, size: Size): Bitmap {
            val w = input.width
            val h = input.height
            val box = picture(w, h) { row, at, from, to ->
                IntArray(to - from).also { if (row) input.getPixels(it, 0, it.size, from, at, it.size, 1) else input.getPixels(it, 0, 1, at, from, 1, it.size) }
            }
            return if (box.width == w && box.height == h) input else Bitmap.createBitmap(input, box.left, box.top, box.width, box.height)
        }
    }

    internal data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    internal companion object {
        private val THUMBNAIL = Regex("""^https?://(i\d*\.ytimg\.com|img\.youtube\.com)/vi(_webp)?/""")

        fun isThumbnail(url: String) = THUMBNAIL.containsMatchIn(url)

        /** Black, as a JPEG leaves it. */
        private const val DARK = 26
        private const val LIT = 48

        private fun level(p: Int) = maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)

        /**
         * Where the picture is in one of [w] × [h]. [line] gives the pixels of a row (true) or a
         * column at an index, from one end to another.
         *
         * A pair of bands is taken off when both are black all along, about as wide as each other
         * and end at a clear edge; a dark picture, or one that only fades to black, is left whole.
         */
        fun picture(w: Int, h: Int, line: (row: Boolean, at: Int, from: Int, to: Int) -> IntArray): Box {
            var box = Box(0, 0, w, h)
            // Rows, columns, and rows again: above a tall cover there may be less black than beside it.
            for (rows in listOf(true, false, true)) {
                val start = if (rows) box.top else box.left
                val end = if (rows) box.bottom else box.right
                val from = if (rows) box.left else box.top
                val to = if (rows) box.right else box.bottom
                val length = end - start
                val most = length * 2 / 5
                fun black(at: Int) = line(rows, at, from, to).let { l -> l.count { level(it) > DARK } <= l.size / 100 }
                fun edge(at: Int) = (0..2).any { d -> line(rows, (at + if (at * 2 < start + end) d else -d).coerceIn(start, end - 1), from, to).let { l -> l.count { level(it) > LIT } >= l.size / 8 } }
                var a = 0
                while (a <= most && black(start + a)) a++
                if (a < length / 33 || a > most) continue
                var b = 0
                while (b <= most && black(end - 1 - b)) b++
                if (b < length / 33 || b > most || kotlin.math.abs(a - b) > maxOf(2, length / 25)) continue
                if (!edge(start + a) || !edge(end - 1 - b)) continue
                // One more line each side: the edge itself is half black.
                val s = start + a + 1
                val e = end - b - 1
                box = if (rows) box.copy(top = s, bottom = e) else box.copy(left = s, right = e)
            }
            return box
        }
    }
}
