package com.music.bitchord.data.dna

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * BitChord Audio: entries kept in memory as their JSON, compressed, and read back one at a
 * time when asked for, the last few kept whole. Song DNA held every song and every person
 * as objects — about 300 of the 512 MB Android gives the app — and the rest of the app ran
 * out (pages lagging, then a crash). Compressed, the same knowledge takes a few tens of MB.
 *
 * Each entry also keeps a small [slim] form for scans over everything (who worked on
 * what), and the time it stops being fresh, so the night's fill needn't open each one.
 */
internal class PackedMap<T : Any, S : Any>(
    private val encode: (T) -> JSONObject,
    private val decode: (JSONObject) -> T,
    private val slim: (T) -> S,
    private val freshUntil: (T) -> Long,
    private val recent: Int = 48,
) {
    private class Entry<S>(val blob: ByteArray, val slim: S, val until: Long)

    private val map = ConcurrentHashMap<String, Entry<S>>()
    private val lru = object : LinkedHashMap<String, T>(recent * 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>?): Boolean = size > recent
    }

    val size: Int get() = map.size

    operator fun get(key: String): T? {
        synchronized(lru) { lru[key]?.let { return it } }
        val e = map[key] ?: return null
        val v = runCatching { decode(JSONObject(inflate(e.blob))) }.getOrNull() ?: return null
        synchronized(lru) { lru[key] = v }
        return v
    }

    operator fun set(key: String, value: T) {
        map[key] = Entry(deflate(encode(value).toString()), slim(value), freshUntil(value))
        synchronized(lru) { lru[key] = value }
    }

    /** Read from the file: kept compressed, not as an object. */
    fun putJson(key: String, json: JSONObject) {
        val value = decode(json)
        map[key] = Entry(deflate(json.toString()), slim(value), freshUntil(value))
        synchronized(lru) { lru.remove(key) }
    }

    /** When [key]'s entry stops being fresh (0: unknown). */
    fun freshUntil(key: String): Long = map[key]?.until ?: 0L

    /** [key]'s slim form, without opening the entry. */
    fun slimOf(key: String): S? = map[key]?.slim

    fun containsKey(key: String): Boolean = map.containsKey(key)

    /** Every entry's key and slim form (a copy). */
    fun slimEntries(): List<Pair<String, S>> = map.entries.map { (k, e) -> k to e.slim }

    /** The slim form of every entry (a copy). */
    fun slims(): List<S> = map.values.map { it.slim }

    /** Every entry as JSON, one at a time (for writing the file). */
    fun jsonEntries(): Sequence<Pair<String, JSONObject>> =
        map.entries.asSequence().mapNotNull { (k, e) -> runCatching { k to JSONObject(inflate(e.blob)) }.getOrNull() }

    private fun deflate(s: String): ByteArray {
        val input = s.toByteArray(Charsets.UTF_8)
        val d = Deflater(Deflater.DEFAULT_COMPRESSION)
        return try {
            d.setInput(input)
            d.finish()
            val out = ByteArrayOutputStream(maxOf(64, input.size / 4))
            val buf = ByteArray(8 * 1024)
            while (!d.finished()) out.write(buf, 0, d.deflate(buf))
            out.toByteArray()
        } finally {
            d.end()
        }
    }

    private fun inflate(b: ByteArray): String {
        val i = Inflater()
        return try {
            i.setInput(b)
            val out = ByteArrayOutputStream(b.size * 4)
            val buf = ByteArray(8 * 1024)
            while (!i.finished()) {
                val n = i.inflate(buf)
                if (n == 0 && (i.needsInput() || i.needsDictionary())) break
                out.write(buf, 0, n)
            }
            out.toString(Charsets.UTF_8.name())
        } finally {
            i.end()
        }
    }
}
