package com.music.bitchord.download

/** BitChord Audio: which of the downloads of one recording go ([Downloads.deleteRepeatedRecordings]). */
internal object RepeatedDownloads {

    /** [kbps]: null when not even the file says it. */
    class Copy(val id: String, val uri: String, val fromLibrary: Boolean, val flac: Boolean, val kbps: Int?, val size: Long)

    private val best = compareBy<Copy>({ !it.flac }, { it.fromLibrary }, { it.kbps ?: 0 }, { it.size }).reversed()

    /**
     * The copies to delete, each to the one kept for it. [playsFor] (id, other): whether the
     * download of `other` is played for `id`; a copy nothing kept plays for stays. So does one
     * whose quality isn't known, unless your library's file is the one kept.
     */
    fun toDelete(copies: List<Copy>, playsFor: (id: String, other: String) -> Boolean): Map<String, String> {
        val kept = ArrayList<Copy>()
        val gone = LinkedHashMap<String, String>()
        for (copy in copies.sortedWith(best)) {
            // One file under two ids is one download.
            val by = if (kept.any { it.uri == copy.uri }) null else
                kept.firstOrNull { (copy.kbps != null || copy.flac || it.fromLibrary) && playsFor(copy.id, it.id) }
            if (by == null) kept += copy else gone[copy.id] = by.id
        }
        return gone
    }
}
