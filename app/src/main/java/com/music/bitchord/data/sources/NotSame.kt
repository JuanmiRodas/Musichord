package com.music.bitchord.data.sources

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.CloudBackup
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: songs you said are not the same song — a pair the matcher
 * took for one (same name, a similar length, the same compilation) and
 * played one in the other's place. Never matched again, either way round.
 */
object NotSame {

    private const val PREFS = "bitchord_not_same"
    private const val KEY = "pairs"

    private var prefs: SharedPreferences? = null
    private val pairs = ConcurrentHashMap.newKeySet<String>()

    private val _version = MutableStateFlow(0)

    /** Bumped whenever pairs are added or restored, so caches and UI drop unlinked pairs at once. */
    val version: StateFlow<Int> = _version.asStateFlow()

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { p ->
            pairs.addAll(p.getStringSet(KEY, emptySet()).orEmpty())
        }
    }

    /** Merges pairs restored from pCloud backup into memory and notifies observers. */
    fun reload(context: Context) {
        val p = prefs ?: context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { prefs = it }
        val loaded = p.getStringSet(KEY, emptySet()).orEmpty()
        if (pairs.addAll(loaded)) {
            widenAgain()
            _version.value = _version.value + 1
        }
    }

    private fun pair(a: String, b: String) = if (a < b) "$a\u0001$b" else "$b\u0001$a"

    fun blocked(a: String?, b: String?): Boolean =
        a != null && b != null && a != b && (pair(a, b) in pairs || wide.apart(a, b))

    /** What the song links know of an id: every id of its recording, and whether it is a file of it. */
    class Kin(val recording: String, val members: Set<String>, val isFile: Boolean)

    /** Set by the song links ([com.music.bitchord.data.library.LibraryLinks]). */
    @Volatile var kinOf: ((String) -> Kin?)? = null

    /**
     * BitChord Audio: the pairs, for every copy of the two recordings. You say it of two ids, and
     * the same recording has many: its file moves, JioSaavn has it on another album, the links
     * learn one more upload. Each new one was tied again to the song you had set apart.
     */
    @Volatile private var wide = Wide(emptyMap())

    internal class Wide(private val sides: Map<String, IntArray>) {
        /** Pair n has the sides 2n and 2n+1. */
        fun apart(a: String, b: String): Boolean {
            if (sides.isEmpty()) return false
            // An address takes decoding: the plain id first, which mostly settles it.
            val (first, then) = if (a.startsWith("webdav:")) b to a else a to b
            val x = sides[key(first)] ?: return false
            val y = sides[key(then)] ?: return false
            return x.any { it xor 1 in y }
        }
    }

    private fun key(id: String) = com.music.bitchord.data.webdav.WebDavConfig.pathKey(id)

    internal fun widen(pairs: Collection<Pair<String, String>>, kinOf: (String) -> Kin?): Wide {
        val kin = HashMap<String, Kin?>()
        fun of(id: String) = kin.getOrPut(id) { kinOf(id) }
        // An id told apart from its own recording's file isn't of that recording.
        val out = HashSet<String>()
        for ((a, b) in pairs) {
            val x = of(a) ?: continue
            val y = of(b) ?: continue
            if (x.recording == y.recording && x.isFile != y.isFile) out += key(if (x.isFile) b else a)
        }
        val sides = HashMap<String, MutableSet<Int>>()
        pairs.forEachIndexed { n, (a, b) ->
            val x = of(a)
            val y = of(b)
            // Two files, or two uploads, of one recording: only those two, nothing says which the others are.
            val alone = x != null && x.recording == y?.recording && x.isFile == y.isFile
            fun side(id: String, k: Kin?) = if (k == null || alone || key(id) in out) setOf(key(id))
                else k.members.mapTo(hashSetOf(key(id)), ::key).apply { removeAll(out) }
            side(a, x).forEach { sides.getOrPut(it) { HashSet() } += 2 * n }
            side(b, y).forEach { sides.getOrPut(it) { HashSet() } += 2 * n + 1 }
        }
        return Wide(sides.mapValues { it.value.toIntArray() })
    }

    private fun said(): List<Pair<String, String>> =
        pairs.mapNotNull { p -> p.split('\u0001').takeIf { it.size == 2 }?.let { it[0] to it[1] } }

    /** Every pair, as the Mac's mapping reads it ([CloudBackup.sendApart]). */
    internal fun export(): String {
        val out = org.json.JSONArray()
        for ((by, list) in listOf("hand" to said(), "ear" to HeardLinks.apart())) {
            for ((a, b) in list.sortedBy { it.first + it.second }) out.put(org.json.JSONObject().put("a", a).put("b", b).put("by", by))
        }
        return org.json.JSONObject().put("version", 1).put("pairs", out).toString()
    }

    /** The pairs for every copy, worked out again: they changed, or the song links did. */
    @Synchronized
    fun widenAgain() {
        wide = widen(said() + HeardLinks.apart()) { id -> runCatching { kinOf?.invoke(id) }.getOrNull() }
    }

    /** Two copies were heard to be two recordings ([HeardLinks]). */
    internal fun heardApart() {
        widenAgain()
        CloudBackup.sendApart()
        _version.value = _version.value + 1
    }

    fun add(a: String, b: String) {
        if (a == b) return
        if (!pairs.add(pair(a, b))) return
        prefs?.edit()?.putStringSet(KEY, HashSet(pairs))?.apply()
        widenAgain()
        _version.value = _version.value + 1
        CloudBackup.soon(PREFS)
        CloudBackup.sendApart()
    }

    /** Blocks [id] against every id in [others] in one write and one UI refresh. */
    fun addAll(id: String, others: Collection<String>) {
        var changed = false
        for (other in others) {
            if (other.isNotBlank() && other != id && pairs.add(pair(id, other))) {
                changed = true
            }
        }
        if (!changed) return
        prefs?.edit()?.putStringSet(KEY, HashSet(pairs))?.apply()
        widenAgain()
        _version.value = _version.value + 1
        CloudBackup.soon(PREFS)
        CloudBackup.sendApart()
    }

    /** Test helper: clears in-memory state. */
    internal fun clearForTest() {
        pairs.clear()
        kinOf = null
        wide = Wide(emptyMap())
        prefs = null
        _version.value = _version.value + 1
    }
}
