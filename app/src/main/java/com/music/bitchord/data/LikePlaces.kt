package com.music.bitchord.data

import com.music.bitchord.data.model.Song

/**
 * BitChord Audio: where a like that YouTube doesn't place itself belongs in Liked Music — a song
 * liked only here ([LocalLikes]) and one liked in place of its music video ([LikedMusicCache]).
 *
 * A place is the likes that followed it, nearest first ("a,b,c"): the first of them still liked
 * holds it. One alone was not enough: once that song was un-liked or replaced, a new like sank
 * to the end of the list, where nobody saw it.
 */
internal object LikePlaces {

    /** Liked before there was any other like. */
    const val TOP = "^"

    private const val KEPT = 8

    /** The place just above position [at] of [list], for [id]. */
    fun above(list: List<Song>, at: Int, id: String): String? =
        list.asSequence().drop(at).filter { it.videoId != id }.take(KEPT).joinToString(",") { it.videoId }.ifEmpty { null }

    /** The songs [place] names. */
    fun named(place: String?): List<String> = place?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    /** The song that holds [place]: the first it names that is in [present]. */
    fun holder(place: String?, present: Set<String>): String? = named(place).firstOrNull { it in present }

    /**
     * [mine] among [list] (newest first), the latest of those that share a place first:
     * - Liked since the dates are kept ([datedSince]): by its date, above the first song older than
     *   it, so nothing liked before stays over it.
     * - Else above the song that holds its place.
     * - One with [TOP] was only first when it was liked, or was liked before the list was read:
     *   among the songs from before the dates, never over what was liked after it.
     * - One whose place is lost: above the first song known to be older, else at the end.
     *
     * [timeOf] a song of [list] is 0 when that isn't known; those were liked before [datedSince].
     */
    fun among(
        mine: List<Song>,
        list: List<Song>,
        placeOf: (String) -> String?,
        likedAt: (String) -> Long,
        timeOf: (String) -> Long,
        datedSince: Long,
    ): List<Song> {
        if (mine.isEmpty()) return list
        val rowOf = HashMap<String, Int>(list.size * 2)
        list.forEachIndexed { i, s -> rowOf.putIfAbsent(s.videoId, i) }
        val times = LongArray(list.size) { timeOf(list[it].videoId) }
        fun first(older: (Long) -> Boolean): Int = times.indexOfFirst(older).let { if (it < 0) list.size else it }
        fun row(id: String): Int {
            val at = likedAt(id)
            if (datedSince in 1..at) return first { it < at }
            val place = placeOf(id)
            if (place == TOP) return first { it < maxOf(at, 1L) }
            holder(place, rowOf.keys)?.let { return rowOf.getValue(it) }
            return first { it in 1 until at }
        }
        val above = mine.sortedByDescending { likedAt(it.videoId) }.groupBy { row(it.videoId) }
        val out = ArrayList<Song>(list.size + mine.size)
        list.forEachIndexed { i, s ->
            above[i]?.let(out::addAll)
            out += s
        }
        above[list.size]?.let(out::addAll)
        return out
    }
}
