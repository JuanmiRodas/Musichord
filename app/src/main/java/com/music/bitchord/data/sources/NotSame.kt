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
            _version.value = _version.value + 1
        }
    }

    private fun pair(a: String, b: String) = if (a < b) "$a\u0001$b" else "$b\u0001$a"

    fun blocked(a: String?, b: String?): Boolean =
        a != null && b != null && a != b && pair(a, b) in pairs

    fun add(a: String, b: String) {
        if (a == b) return
        if (!pairs.add(pair(a, b))) return
        prefs?.edit()?.putStringSet(KEY, HashSet(pairs))?.apply()
        _version.value = _version.value + 1
        CloudBackup.soon(PREFS)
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
        _version.value = _version.value + 1
        CloudBackup.soon(PREFS)
    }

    /** Test helper: clears in-memory state. */
    internal fun clearForTest() {
        pairs.clear()
        prefs = null
        _version.value = _version.value + 1
    }
}
