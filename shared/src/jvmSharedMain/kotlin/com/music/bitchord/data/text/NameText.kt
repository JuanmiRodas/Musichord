package com.music.bitchord.data.text

import java.text.Normalizer
import java.util.Locale

/**
 * BitChord Audio: names compared as text, for the places that go through the whole library.
 *
 * On Android a [Regex] is a native object: one built inside a function that runs for each of
 * 25,000 songs is 25,000 of them, freed only when the garbage collector gets round to it. A few
 * song look-ups at once took the app to 1.9 GB that way. So the patterns used everywhere are
 * built once, here, and what runs per song ([searchable]) uses none.
 */
object NameText {

    /** Everything between words: not a letter, not a number. */
    val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

    /** Accents and other combining marks, once a text is decomposed. */
    val MARKS = Regex("\\p{M}+")

    val SPACES = Regex("\\s+")

    /** [s] as lower-case words with one space between them, accents gone: what searches look in. */
    fun searchable(s: String): String {
        if (s.isEmpty()) return s
        val text = if (s.all { it.code < 128 }) s else Normalizer.normalize(s, Normalizer.Form.NFKD)
        val plain = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text.codePointAt(i)
            if (!isMark(c)) plain.appendCodePoint(c)
            i += Character.charCount(c)
        }
        val lower = plain.toString().lowercase(Locale.ROOT)
        val out = StringBuilder(lower.length)
        i = 0
        while (i < lower.length) {
            val c = lower.codePointAt(i)
            if (isWord(c)) out.appendCodePoint(c)
            else if (out.isNotEmpty() && out[out.length - 1] != ' ') out.append(' ')
            i += Character.charCount(c)
        }
        if (out.isNotEmpty() && out[out.length - 1] == ' ') out.setLength(out.length - 1)
        return out.toString()
    }

    private fun isMark(c: Int): Boolean = when (Character.getType(c)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> true
        else -> false
    }

    private fun isWord(c: Int): Boolean = Character.isLetter(c) || when (Character.getType(c)) {
        Character.DECIMAL_DIGIT_NUMBER.toInt(), Character.LETTER_NUMBER.toInt(), Character.OTHER_NUMBER.toInt() -> true
        else -> false
    }

    /**
     * Letters and digits only, lower case, accents taken off Latin letters only: "Así" and "Asi"
     * agree, while kana keep their dakuten.
     */
    fun key(s: String): String {
        if (s.all { it.code < 128 }) {
            val out = StringBuilder(s.length)
            for (c in s) if (c in 'a'..'z' || c in '0'..'9') out.append(c) else if (c in 'A'..'Z') out.append(c + 32)
            return out.toString()
        }
        val out = StringBuilder(s.length)
        for (ch in Normalizer.normalize(s, Normalizer.Form.NFKC)) {
            // Past the Latin, Greek and Cyrillic blocks and their marks nothing decomposes to a Latin letter.
            if (ch.code < 0xC0 || ch.code >= 0x2E80) {
                out.append(ch)
                continue
            }
            val d = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
            if (d[0].code < 0x250) d.forEach { if (Character.getType(it) != Character.NON_SPACING_MARK.toInt()) out.append(it) }
            else out.append(ch)
        }
        return out.toString().lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    }
}
