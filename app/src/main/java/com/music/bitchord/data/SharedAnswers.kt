package com.music.bitchord.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * BitChord Audio: answers kept for [keptMs], the last [most] of them. Whoever asks for one being
 * looked for waits for it instead of asking too. A null answer (no connection) isn't kept.
 */
class SharedAnswers<K : Any, V : Any>(
    private val most: Int,
    private val keptMs: Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Slot<V> {
        val lock = Mutex()
        @Volatile var answer: V? = null
        @Volatile var at = 0L
    }

    private val slots = object : LinkedHashMap<K, Slot<V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Slot<V>>) = size > most
    }

    suspend fun get(key: K, ask: suspend () -> V?): V? {
        val slot = synchronized(slots) { slots.getOrPut(key) { Slot() } }
        fun kept() = slot.answer?.takeIf { now() - slot.at in 0 until keptMs }
        kept()?.let { return it }
        return slot.lock.withLock {
            kept() ?: ask()?.also {
                slot.answer = it
                slot.at = now()
            }
        }
    }
}
