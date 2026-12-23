package com.music.bitchord.data

import android.content.Context
import android.media.AudioManager
import android.os.Debug
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream

/**
 * BitChord Audio: what the app's memory is made of, measured: every object counted by its class,
 * from Android's own picture of the memory. The census of [MemoryWatch] only estimates the lists
 * it knows about, and left some 250 MB without a name.
 *
 * Taking the picture stops the app for some seconds, so it is a job of the night, with nothing
 * playing, every few days. The file is read once and deleted; the log gets class names and sizes,
 * never what the objects hold.
 */
object HeapCount {
    private const val TAG = "BitChord"
    private const val EVERY_MS = 3 * 24 * 60 * 60_000L
    private const val ROOM_NEEDED = 1_500L * 1024 * 1024
    private const val SHOWN = 30

    class Total(val name: String, var count: Long = 0, var bytes: Long = 0)

    suspend fun nightly(context: Context) {
        val prefs = context.getSharedPreferences("memory_watch", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("count_kept_at", 0L) < EVERY_MS) return
        val audio = context.getSystemService(AudioManager::class.java)
        NightShift.work("memory count", ready = { audio?.isMusicActive != true }) {
            // Noted first: a count that ends the app isn't tried again the next minute.
            prefs.edit().putLong("count_kept_at", System.currentTimeMillis()).commit()
            val file = File(context.cacheDir, "memory.hprof")
            try {
                if (context.cacheDir.usableSpace < ROOM_NEEDED) return@work
                Debug.dumpHprofData(file.path)
                val all = file.inputStream().buffered(256 * 1024).use(::read)
                val total = all.sumOf { it.bytes }
                val lines = listOf("memory count: ${total / MB} MB in ${all.sumOf { it.count }} objects") +
                    all.take(SHOWN).chunked(6).map { some ->
                    "memory count: " + some.joinToString(" · ") { "${it.name} ${it.count} = ${"%.1f".format(java.util.Locale.ROOT, it.bytes / MB.toDouble())} MB" }
                }
                lines.forEach { TrackLog.d(TAG, it) }
                prefs.edit().putString("last_count", lines.joinToString("\n")).apply()
            } catch (e: Exception) {
                TrackLog.w(TAG, "memory count failed: ${e.message}")
                prefs.edit().putString("last_count", "memory count failed: ${e.message}").apply()
            } finally {
                file.delete()
            }
        }
    }

    private const val MB = 1024L * 1024

    /** The last count said again: the night writes so much that by morning the log had lost it. */
    fun sayLast(context: Context) {
        context.getSharedPreferences("memory_watch", Context.MODE_PRIVATE).getString("last_count", null)
            ?.lines()?.forEach { TrackLog.d(TAG, "last $it") }
    }

    /** The objects of an HPROF file by class, the biggest first. Android's own (shared) ones left out. */
    fun read(input: InputStream): List<Total> = Reader(input).run()

    private class Reader(input: InputStream) {
        private val data = DataInputStream(input)
        private var idSize = 4
        private var left = 0L
        private val names = HashMap<Long, String>()
        private val classNames = HashMap<Long, String>()
        private val totals = HashMap<Any, Total>()
        private var shared = false

        fun run(): List<Total> {
            while (data.readByte().toInt() != 0) Unit // "JAVA PROFILE 1.0.x"
            idSize = data.readInt()
            data.readLong()
            while (true) {
                val tag = try { data.readUnsignedByte() } catch (_: EOFException) { break }
                data.readInt()
                left = data.readInt().toLong() and 0xffffffffL
                when (tag) {
                    0x01 -> {
                        val id = id()
                        // Only class names are wanted, and those come short.
                        if (left <= 300) names[id] = String(ByteArray(left.toInt()).also { data.readFully(it); left = 0 })
                    }
                    0x02 -> {
                        int()
                        val id = id()
                        int()
                        classNames[id] = names[id()].orEmpty().replace('/', '.')
                    }
                    0x0C, 0x1C -> while (left > 0) piece()
                }
                skip(left)
            }
            return totals.map { (k, t) -> if (k is Long) Total(classNames[k].orEmpty().ifEmpty { "?" }, t.count, t.bytes) else t }
                .sortedByDescending { it.bytes }
        }

        private fun add(key: Any, name: String, bytes: Long) {
            if (shared) return
            val t = totals.getOrPut(key) { Total(name) }
            t.count++
            t.bytes += bytes
        }

        private fun piece() {
            when (val kind = byte()) {
                0xFF, 0x05, 0x07, 0x89, 0x8A, 0x8B, 0x8C, 0x8D, 0x90 -> id()
                0x01 -> { id(); id() }
                0x02, 0x03, 0x08, 0x8E -> { id(); int(); int() }
                0x04, 0x06 -> { id(); int() }
                // Which part of the memory follows: the app's, or what every app shares.
                0xFE -> { int(); shared = names[id()] in setOf("zygote", "image") }
                0x20 -> classDump()
                0x21 -> {
                    id(); int()
                    val cls = id()
                    val bytes = int().toLong()
                    skip(bytes)
                    add(cls, "", bytes + OBJECT_HEADER)
                }
                0x22 -> {
                    id(); int()
                    val n = int().toLong()
                    val cls = id()
                    skip(n * idSize)
                    add(cls, "", n * idSize + ARRAY_HEADER)
                }
                0x23, 0xC3 -> {
                    id(); int()
                    val n = int().toLong()
                    val type = byte()
                    val bytes = n * sizeOf(type)
                    if (kind == 0x23) skip(bytes)
                    val size = when {
                        bytes < 1024 -> "small"
                        bytes < 64 * 1024 -> "medium"
                        else -> "big"
                    }
                    val name = "$size ${TYPES[type] ?: "?"}[]"
                    add(name, name, bytes + ARRAY_HEADER)
                }
                else -> throw IllegalStateException("unknown piece $kind")
            }
        }

        private fun classDump() {
            id(); int()
            repeat(6) { id() }
            int()
            repeat(short()) { short(); skip(sizeOf(byte()).toLong()) }
            repeat(short()) { id(); skip(sizeOf(byte()).toLong()) }
            repeat(short()) { id(); byte() }
        }

        private fun sizeOf(type: Int): Int = when (type) {
            2 -> idSize
            4, 8 -> 1
            5, 9 -> 2
            6, 10 -> 4
            7, 11 -> 8
            else -> throw IllegalStateException("unknown type $type")
        }

        private fun byte(): Int { left--; return data.readUnsignedByte() }
        private fun short(): Int { left -= 2; return data.readUnsignedShort() }
        private fun int(): Int { left -= 4; return data.readInt() }
        private fun id(): Long {
            left -= idSize
            return if (idSize == 8) data.readLong() else data.readInt().toLong() and 0xffffffffL
        }

        private fun skip(bytes: Long) {
            left -= bytes
            var n = bytes
            while (n > 0) {
                val s = data.skip(n)
                if (s > 0) n -= s else { data.readByte(); n-- }
            }
        }
    }

    private const val OBJECT_HEADER = 8L
    private const val ARRAY_HEADER = 12L
    private val TYPES = mapOf(4 to "boolean", 5 to "char", 6 to "float", 7 to "double", 8 to "byte", 9 to "short", 10 to "int", 11 to "long")
}
