package com.music.bitchord.data.webdav

import com.music.bitchord.data.sources.JapaneseReading
import com.music.bitchord.data.text.NameText

/**
 * BitChord Audio: a name as it is looked for while it is being typed: its words, what else it goes
 * by ([more]: its artist, an official name) and how it all sounds in romaji, so that "akatsuki"
 * finds "暁の車" and the other way round.
 */
class TypedText private constructor(val words: String, val more: String, val sounds: String, val japanese: Boolean) {
    companion object {
        fun of(name: String, more: String = ""): TypedText = TypedText(
            NameText.searchable(name), NameText.searchable(more), "${sound(name)}|${sound(more)}",
            JapaneseReading.isJapanese(name) || JapaneseReading.isJapanese(more),
        )

        internal fun sound(s: String): String =
            if (s.isEmpty()) "" else JapaneseReading.romaji(s)?.let(JapaneseReading::soundKey).orEmpty()
    }
}

/**
 * BitChord Audio: what is typed, to look for among the [TypedText]s: in memory ([rank]) and, by the
 * same rules, in a database ([sql]).
 */
class TypedQuery(text: String) {

    val words: List<String> = NameText.searchable(text).split(' ').filter { it.isNotEmpty() }
    private val whole = words.joinToString(" ")
    private val japanese = JapaneseReading.isJapanese(text)
    private val sounds = words.map(TypedText::sound)

    // Typed as far as "akats", the "ts" isn't "tsu" yet: the vowel before it is what there is to go by.
    private fun begunOf(s: String) = s.trimEnd { it !in "aeioun0123456789" }.takeIf { it.length >= 3 } ?: s
    private val begun = sounds.dropLast(1) + sounds.takeLast(1).map(::begunOf)

    // All of it said in one go, as a title is read: "no uta" runs together into "nota".
    private val sound = begunOf(TypedText.sound(whole))

    val isEmpty: Boolean get() = words.isEmpty()

    /** How well [t] answers, the best being 0; null when it doesn't. */
    fun rank(t: TypedText): Int? {
        if (isEmpty) return null
        if (!saidWhole(t)) for (i in words.indices) if (words[i] !in t.words && words[i] !in t.more && !soundsIn(i, t)) return null
        return when {
            t.words == whole -> 0
            t.words.startsWith(whole) -> 1
            " $whole" in " ${t.words}" -> 2
            sound.length >= 3 && (japanese || t.japanese) && t.sounds.startsWith(sound) -> 3
            words.all { it in t.words } -> 4
            else -> 5
        }
    }

    private fun saidWhole(t: TypedText): Boolean = sound.length >= 4 && (japanese || t.japanese) && sound in t.sounds

    private fun soundsIn(i: Int, t: TypedText): Boolean =
        if (japanese || t.japanese) begun[i].length.let { if (it < 2) words.size > 1 else begun[i] in t.sounds }
        else sounds[i].length >= 4 && sounds[i] in t.sounds

    /** [rank] as SQL over columns `words`, `more`, `sounds` and `japanese`: the condition, the order, and what they are filled with. */
    class Sql(val where: String, val whereArgs: List<String>, val rank: String, val rankArgs: List<String>)

    fun sql(): Sql {
        val args = ArrayList<String>()
        val each = words.indices.joinToString(" AND ") { i ->
            args += words[i]; args += words[i]
            val either = when {
                begun[i].length >= 2 -> { args += begun[i]; "instr(sounds, ?) > 0" }
                words.size > 1 -> "1"
                else -> "0"
            }
            val latin = if (!japanese && sounds[i].length >= 4) { args += sounds[i]; "instr(sounds, ?) > 0" } else "0"
            "(instr(words, ?) > 0 OR instr(more, ?) > 0 OR " + (if (japanese) either else "(japanese = 1 AND $either) OR (japanese = 0 AND $latin)") + ")"
        }
        val where = if (sound.length < 4) each else {
            args += sound
            "(($each) OR ${if (japanese) "" else "japanese = 1 AND "}instr(sounds, ?) > 0)"
        }
        val order = ArrayList<String>()
        order += whole; order += whole; order += " $whole"
        val heard = if (sound.length >= 3) { order += sound; "WHEN ${if (japanese) "" else "japanese = 1 AND "}instr(sounds, ?) = 1 THEN 3 " } else ""
        val all = words.joinToString(" AND ") { order += it; "instr(words, ?) > 0" }
        val rank = "CASE WHEN words = ? THEN 0 WHEN instr(words, ?) = 1 THEN 1 WHEN instr(' ' || words, ?) > 0 THEN 2 ${heard}WHEN $all THEN 4 ELSE 5 END"
        return Sql(where, args, rank, order)
    }
}
