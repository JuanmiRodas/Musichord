package com.music.bitchord.data.innertube

import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the other ids YouTube's playlist rows name a song by, for the few rows that name
 * more than one: the version shown, and the one the row (and its like) is really kept under.
 */
object RowIds {
    private const val MOST = 5_000
    private val others = ConcurrentHashMap<String, Set<String>>()

    /** The row that shows [id] names [ids]. */
    fun note(id: String, ids: Set<String>) {
        val rest = ids - id
        if (rest.isEmpty()) others.remove(id) else if (others.size < MOST) others[id] = rest
    }

    /** The ids of the row that shows [id], but for its own. */
    fun of(id: String): Set<String> = others[id].orEmpty()
}
