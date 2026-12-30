package com.music.bitchord.data.covers

import coil3.intercept.Interceptor
import coil3.network.HttpException
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.size.Dimension
import com.music.bitchord.data.library.LibraryCovers
import com.music.bitchord.data.model.CARD_ART_PX
import com.music.bitchord.data.model.PLAYER_ART_PX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.remote.RemoteArtworkStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * BitChord Audio: the library's covers (`covers/img/<sha>.jpg`, 1200 px), which pCloud only serves
 * whole: a row or a card takes the small copy the Mac keeps of each (`covers/img/480/<sha>.jpg`),
 * and the large one when there is none.
 *
 * A cover that can't be had — no connection, or not on pCloud yet — gives way to the address it
 * came with after a '#' ([join]): YouTube Music's, whose copy may be kept on the phone, or the picture inside the song's file.
 */
class LibraryCoverLoad : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val data = request.data as? String ?: return chain.proceed()
        if (!LibraryCovers.isCover(data.substringBefore(OTHER))) return chain.proceed()
        val (cover, other) = split(data)
        suspend fun load(url: String) = chain.withRequest(request.newBuilder().data(url).build()).proceed()

        val little = isLittle(px(chain.size.width), px(chain.size.height))
        val small = if (little) smallOf(cover) else null
        if (small != null && small !in missing && (found || missed.get() < GIVE_UP)) {
            val result = load(small)
            if (result !is ErrorResult) {
                found = true
                return result
            }
            if ((result.throwable as? HttpException)?.response?.code == 404 && missing.add(small)) missed.incrementAndGet()
        }
        val result = load(cover)
        if (result !is ErrorResult || other == null) return result
        if (other.startsWith(RemoteArtworkStore.EMBEDDED)) {
            val song = Song(videoId = RemoteArtworkStore.embeddedId(other), title = "", artist = "", thumbnailUrl = null)
            return load(RemoteArtworkStore.ownPicture(request.context, song) ?: return result)
        }
        return load(other.artworkAt(if (little) CARD_ART_PX else PLAYER_ART_PX) ?: other)
    }

    private fun px(d: Dimension): Int? = (d as? Dimension.Pixels)?.px

    internal companion object {
        private const val OTHER = '#'
        private const val IMAGES = "/covers/img/"
        private const val SMALL = "480/"

        /** A card is some 500 px on a dense screen; the notification's 544 takes the large one. */
        private const val LITTLE_PX = 540

        /** So many small copies not there and none that is: the Mac hasn't made them, no more are asked for in this run. */
        private const val GIVE_UP = 6

        private val missing: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val missed = AtomicInteger()
        @Volatile private var found = false

        /** [cover], and [other] for when it can't be had, as one address. */
        fun join(cover: String?, other: String?): String? = when {
            cover == null -> other
            other == null || other == cover || !LibraryCovers.isCover(cover) -> cover
            else -> cover + OTHER + other
        }

        fun split(address: String): Pair<String, String?> =
            address.substringBefore(OTHER) to address.substringAfter(OTHER, "").takeIf { it.startsWith("http") || it.startsWith(RemoteArtworkStore.EMBEDDED) }

        /** The small copy of the library's cover [url]; null when it is that already. */
        fun smallOf(url: String): String? {
            val at = url.lastIndexOf(IMAGES).takeIf { it >= 0 }?.plus(IMAGES.length) ?: return null
            val name = url.substring(at)
            return if ('/' in name) null else url.substring(0, at) + SMALL + name
        }

        fun isLittle(width: Int?, height: Int?): Boolean {
            val side = maxOf(width ?: return false, height ?: return false)
            return side <= LITTLE_PX
        }
    }
}
