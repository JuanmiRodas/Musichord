package com.music.bitchord.data.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull

/**
 * BitChord Audio: how often YouTube Music was told of each like and un-like it hasn't taken, so none
 * is told for ever. Without Android, so it can be tested; [LikeBook] keeps its [text].
 *
 * - One it refuses, or doesn't answer: [WAITS] between one attempt and the next, then given up.
 * - One it says it took and still lists as before: told [MOST_TAKEN] times, [LISTED_MS] apart (its
 *   list takes a while to change), then given up.
 *
 * One given up stays as you left it here and is shown as pending, until you ask for it again.
 */
class LikeTries(text: String? = null) {
    data class Try(val failed: Int = 0, val taken: Int = 0, val at: Long = 0L, val gaveUp: Boolean = false)

    private val tries = LinkedHashMap<String, Try>()

    init {
        runCatching {
            (Json.parseToJsonElement(text.orEmpty()) as JsonObject).forEach { (k, v) ->
                val o = v as JsonObject
                fun num(n: String) = (o[n] as? JsonPrimitive)?.longOrNull ?: 0L
                tries[k] = Try(num("f").toInt(), num("t").toInt(), num("at"), num("up") == 1L)
            }
        }
    }

    private fun key(id: String, like: Boolean) = (if (like) "+" else "-") + id

    /** When [id] may be told next: 0 at once, null never (given up). */
    @Synchronized
    fun dueAt(id: String, like: Boolean): Long? {
        val t = tries[key(id, like)] ?: return 0L
        return when {
            t.gaveUp -> null
            t.failed > 0 -> t.at + WAITS[(t.failed - 1).coerceAtMost(WAITS.lastIndex)]
            else -> t.at + LISTED_MS
        }
    }

    /** How often YouTube said it took it, and listed it as before. */
    @Synchronized fun taken(id: String, like: Boolean): Int = tries[key(id, like)]?.taken ?: 0

    /** The songs YouTube took the un-like of these last days. */
    @Synchronized fun unliked(): List<String> = tries.filter { (k, t) -> k[0] == '-' && t.taken > 0 }.keys.map { it.drop(1) }

    /** @return whether that was the last attempt. */
    @Synchronized
    fun failed(id: String, like: Boolean, now: Long): Boolean {
        val t = tries[key(id, like)] ?: Try()
        val n = t.copy(failed = t.failed + 1, at = now, gaveUp = t.failed + 1 > WAITS.size)
        tries[key(id, like)] = n
        return n.gaveUp
    }

    @Synchronized
    fun took(id: String, like: Boolean, now: Long) {
        tries.remove(key(id, !like))
        tries[key(id, like)] = Try(taken = taken(id, like) + 1, at = now)
    }

    /** Told as often as it makes sense, and still as before. @return whether it is given up now, for the first time. */
    @Synchronized
    fun useless(id: String, like: Boolean): Boolean {
        val t = tries[key(id, like)] ?: return false
        if (t.gaveUp || t.taken < MOST_TAKEN) return false
        tries[key(id, like)] = t.copy(gaveUp = true)
        return true
    }

    /** Done again by you, or asked for again: from the start. */
    @Synchronized
    fun again(id: String) { tries.remove(key(id, true)); tries.remove(key(id, false)) }

    @Synchronized fun gaveUp(): List<Pair<String, Boolean>> = tries.filterValues { it.gaveUp }.keys.map { it.drop(1) to (it[0] == '+') }

    /**
     * [waiting]: all YouTube has yet to be told. What isn't among them any more is forgotten: at once
     * if it had failed; after [KEEP_MS] if YouTube took it, since its list may show it as before.
     */
    @Synchronized
    fun keep(waiting: Map<String, Boolean>, now: Long) {
        tries.entries.removeAll { (k, t) -> waiting[k.drop(1)] != (k[0] == '+') && (t.taken == 0 || t.gaveUp || now - t.at > KEEP_MS) }
    }

    @Synchronized
    fun text(): String = buildJsonObject {
        for ((k, t) in tries) put(k, buildJsonObject {
            put("f", JsonPrimitive(t.failed)); put("t", JsonPrimitive(t.taken)); put("at", JsonPrimitive(t.at)); put("up", JsonPrimitive(if (t.gaveUp) 1 else 0))
        })
    }.toString()

    companion object {
        private const val MIN = 60_000L
        /** After the first attempt (15 s after the change itself), until the fifth. */
        val WAITS = longArrayOf(30 * MIN, 2 * 60 * MIN, 12 * 60 * MIN, 24 * 60 * MIN)
        /** The list is read whole once a night, not always at the same hour. */
        const val LISTED_MS = 18 * 60 * MIN
        const val MOST_TAKEN = 2
        const val KEEP_MS = 7 * 24 * 60 * MIN
    }
}
