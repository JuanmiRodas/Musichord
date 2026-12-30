package com.music.bitchord.data.text

import java.text.Normalizer

/**
 * BitChord Audio: how long a file's name is on every disk it ends up on. The Mac's pCloud drive
 * writes names with their marks apart (NFD: "ガ" is カ and ゛, 6 bytes and not 3) and doesn't list a
 * file whose name passes 255 bytes so written, so a new name is measured that way.
 */
object FileNameBytes {
    fun of(name: String): Int = maxOf(name.toByteArray().size, Normalizer.normalize(name, Normalizer.Form.NFD).toByteArray().size)

    /** [name] cut, at a whole character, to at most [max] of those bytes. */
    fun fit(name: String, max: Int): String {
        val whole = Normalizer.normalize(name, Normalizer.Form.NFC)
        if (of(whole) <= max) return name
        var bytes = 0
        var end = 0
        while (end < whole.length) {
            val next = end + Character.charCount(whole.codePointAt(end))
            bytes += of(whole.substring(end, next))
            if (bytes > max) break
            end = next
        }
        return whole.substring(0, end).trimEnd()
    }
}
