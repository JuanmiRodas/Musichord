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
     * [mine] among [list], each above the song that holds its place, the latest first. One whose
     * place is lost goes by when it was liked: above the first song liked before it. [timeOf] a
     * song of [list] is 0 when that isn't known; those were liked before [datedSince], when the
     * dates began to be kept.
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
        val present = list.mapTo(HashSet(list.size * 2)) { it.videoId }
        val above = HashMap<String, MutableList<Song>>()
        val lost = ArrayList<Song>()
        for (s in mine.sortedByDescending { likedAt(it.videoId) }) {
            val place = placeOf(s.videoId)
            val holder = if (place == TOP) TOP else holder(place, present)
            if (holder == null) lost += s else above.getOrPut(holder) { ArrayList(1) } += s
        }
        val out = ArrayList<Song>(list.size + mine.size)
        above[TOP]?.let(out::addAll)
        var i = 0
        for (s in list) {
            if (i < lost.size) {
                val t = timeOf(s.videoId)
                while (i < lost.size) {
                    val at = likedAt(lost[i].videoId)
                    if (at <= 0L || !(t in 1 until at || (t == 0L && datedSince in 1..at))) break
                    out += lost[i++]
                }
            }
            above[s.videoId]?.let(out::addAll)
            out += s
        }
        while (i < lost.size) out += lost[i++]
        return out
    }
}
