package com.music.bitchord.data.catalog

/**
 * BitChord Audio: what the changes made in the app do to a list of openings or endings. The Mac's
 * generator applies the same rules, so both end up with the same list (SERIES_PAGES_SPEC.md §8).
 *
 * Applying them to a list that has them already changes nothing: the catalog may be published with
 * a change before the phone stops applying it.
 */
object ThemeEdits {

    /** Where a song is listed: its season, its place ("ED1") and the recording there. */
    data class Key(val show: String?, val slot: String?, val rec: String?)

    enum class Op { SET, ADD, REMOVE }

    /**
     * [key]: the entry changed or taken off (its own place, for one added); [entry]: what goes there.
     * [auto]: found by the app, not chosen by hand: it never takes the place of anything ([SeriesNews]).
     */
    class Step<E>(val op: Op, val key: Key, val entry: E?, val auto: Boolean = false)

    /**
     * [base] with [steps] applied in order. [shows]: the page's seasons, in its order. [exact]: a
     * place isn't its season and label alone (a film's songs are all "Theme"): only the entry with
     * that very recording is changed, and none when two have it.
     */
    fun <E> apply(base: List<E>, steps: List<Step<E>>, shows: List<String>, exact: Boolean = false, keyOf: (E) -> Key): List<E> {
        val out = base.toMutableList()
        for (step in steps) {
            if (exact && step.op != Op.ADD && out.count { keyOf(it) == step.key } != 1) continue
            when (step.op) {
                Op.REMOVE -> out.indexOfFirst { keyOf(it) == step.key }.takeIf { it >= 0 }?.let(out::removeAt)
                Op.ADD -> step.entry?.let { e ->
                    val to = keyOf(e)
                    val there = out.any { val k = keyOf(it); k == to || (step.auto && k.show == to.show && k.slot == to.slot) }
                    if (!there) insert(out, e, shows, keyOf)
                }
                Op.SET -> {
                    val e = step.entry ?: continue
                    val to = keyOf(e)
                    var at = out.indexOfFirst { keyOf(it) == step.key }
                    // Done already, or its place taken by another song since the change was made.
                    if (at < 0 && (step.auto || out.any { keyOf(it) == to })) continue
                    if (at < 0) at = out.indexOfFirst { val k = keyOf(it); k.show == step.key.show && k.slot == step.key.slot }
                    when {
                        at < 0 -> insert(out, e, shows, keyOf)
                        keyOf(out[at]).let { it.show == to.show && it.slot == to.slot } -> out[at] = e
                        else -> { out.removeAt(at); insert(out, e, shows, keyOf) }
                    }
                }
            }
        }
        return out
    }

    /** Puts [e] after the last one of its season with its number or a lower one; seasons keep the page's order. */
    private fun <E> insert(out: MutableList<E>, e: E, shows: List<String>, keyOf: (E) -> Key) {
        val key = keyOf(e)
        val season = out.indices.filter { keyOf(out[it]).show == key.show }
        if (season.isEmpty()) {
            val place = shows.indexOf(key.show)
            val next = if (place < 0) -1 else out.indexOfFirst { shows.indexOf(keyOf(it).show) > place }
            if (next < 0) out += e else out.add(next, e)
            return
        }
        val kind = kindOf(key.slot)
        val number = numberOf(key.slot)
        val same = season.filter { kindOf(keyOf(out[it]).slot) == kind }
        val before = same.lastOrNull { i -> number == null || (numberOf(keyOf(out[i]).slot) ?: 0) <= number }
        out.add(
            when {
                before != null -> before + 1
                same.isNotEmpty() -> same.first()
                else -> season.last() + 1
            },
            e,
        )
    }

    private val NUMBERED = Regex("^\\s*([A-Za-z]+)\\s*(\\d+)")

    /** "ED12" → "ED"; "Theme" → "THEME". */
    fun kindOf(slot: String?): String = (NUMBERED.find(slot.orEmpty())?.groupValues?.get(1) ?: slot.orEmpty().trim()).uppercase()

    /** "ED12" → 12; null for one without a number. */
    fun numberOf(slot: String?): Int? = NUMBERED.find(slot.orEmpty())?.groupValues?.get(2)?.toIntOrNull()

    /** The number the next song of [kind] ("OP") gets after [slots], those of its season. */
    fun nextNumber(kind: String, slots: List<String?>): Int =
        (slots.filter { kindOf(it) == kind }.mapNotNull(::numberOf).maxOrNull() ?: 0) + 1

    /**
     * The folder name of a new page called [title]: lower case letters, digits and hyphens, and none
     * of [taken]. A name with no Latin letter gives "serie", numbered.
     */
    fun slug(title: String, taken: Set<String>): String {
        val plain = java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFKD).lowercase(java.util.Locale.ROOT)
            .replace(Regex("\\p{M}+"), "").replace(Regex("['’]"), "")
            .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).trim('-').ifEmpty { "serie" }
        if (plain !in taken) return plain
        return generateSequence(2) { it + 1 }.map { "$plain-$it" }.first { it !in taken }
    }
}
