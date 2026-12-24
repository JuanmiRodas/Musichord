package com.music.bitchord.data.library

/**
 * BitChord Audio: a cover for each of the library's 25,000 songs, in some 300 KB: the songs as sorted
 * numbers ([key]) and, for each, which of the covers is its.
 */
internal class TrackCovers(covers: Map<Long, String>) {

    private val keys: LongArray = covers.keys.toLongArray().apply { sort() }
    private val files: Array<String> = covers.values.distinct().toTypedArray()
    private val which: IntArray

    init {
        val at = HashMap<String, Int>(files.size * 2)
        files.forEachIndexed { i, f -> at[f] = i }
        which = IntArray(keys.size) { at.getValue(covers.getValue(keys[it])) }
    }

    val isEmpty: Boolean get() = keys.isEmpty()

    /** The cover of the song whose reference is [id]. */
    fun of(id: String): String? = keys.binarySearch(key(id)).let { if (it < 0) null else files[which[it]] }

    companion object {
        /** A song's reference as a number of 64 bits (FNV-1a). */
        fun key(id: String): Long {
            var h = -0x340d631b7bdddcdbL
            for (c in id) { h = h xor c.code.toLong(); h *= 0x100000001b3L }
            return h
        }
    }
}
