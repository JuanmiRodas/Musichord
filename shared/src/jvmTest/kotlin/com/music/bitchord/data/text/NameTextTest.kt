package com.music.bitchord.data.text

import java.text.Normalizer
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/** The quick versions say exactly what the ones made of patterns said, character by character. */
class NameTextTest {

    private val mark = Regex("\\p{M}+")
    private val notWord = Regex("[^\\p{L}\\p{N}]+")

    private fun searchableBefore(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKD).replace(mark, "").lowercase(Locale.ROOT).replace(notWord, " ").trim()

    private fun keyBefore(s: String): String {
        val out = StringBuilder()
        for (ch in Normalizer.normalize(s, Normalizer.Form.NFKC)) {
            val d = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
            if (d[0] < '\u0250') d.filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.forEach(out::append)
            else out.append(ch)
        }
        return out.toString().lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    }

    private fun everyCharacter() = (0..0xFFFF).asSequence().filter { it !in 0xD800..0xDFFF }.map { "a" + it.toChar() + "b" }

    @Test
    fun searchableIsTheSameForEveryCharacter() {
        val wrong = everyCharacter().filter { NameText.searchable(it) != searchableBefore(it) }.toList()
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun keyIsTheSameForEveryCharacter() {
        val wrong = everyCharacter().filter { NameText.key(it) != keyBefore(it) }.toList()
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun wholeNames() {
        for (s in listOf("", " ", "Así fue (Live)", "Llévame  ya", "ガンダム～UC～", "ｶﾞﾝﾀﾞﾑ", "Ⅷ ②", "東のエデン", "-x-", "A".repeat(5), "İstanbul", "𝒜 b")) {
            assertEquals(searchableBefore(s), NameText.searchable(s), s)
            assertEquals(keyBefore(s), NameText.key(s), s)
        }
    }
}
