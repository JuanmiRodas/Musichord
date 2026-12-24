package com.music.bitchord.data

import android.content.Context
import android.media.AudioManager
import android.os.Debug
import android.os.PowerManager
import java.io.File
import java.io.InputStream

/**
 * BitChord Audio: what the app's memory is made of, measured: every object counted by its class
 * and by who holds it ([HeapOwners]), from Android's own picture of the memory. The census of
 * [MemoryWatch] only estimates the lists it knows about, and left some 250 MB without a name.
 *
 * Taking the picture stops the app for some seconds, so it waits for a moment nobody notices:
 * nothing playing and the screen off, at most once by day and once by night. The files are read
 * and deleted; the log gets the names of classes and stores and their sizes, never what they hold.
 */
object HeapCount {
    private const val TAG = "BitChord"
    private const val EVERY_MS = 20 * 60 * 60_000L
    private const val ROOM_NEEDED = 1_500L * 1024 * 1024
    private const val SHOWN = 30
    private const val OWNERS_SHOWN = 48
    /** By day, only when there is something to explain. */
    private const val DAY_FROM_MB = 260
    private const val DAY_AFTER_MS = 20 * 60_000L

    class Total(val name: String, var count: Long = 0, var bytes: Long = 0)

    private fun prefs(context: Context) = context.getSharedPreferences("memory_watch", Context.MODE_PRIVATE)

    private fun unnoticed(context: Context): Boolean =
        context.getSystemService(AudioManager::class.java)?.isMusicActive != true &&
            context.getSystemService(PowerManager::class.java)?.isInteractive != true

    /** By night, with the rest of the night's work. */
    suspend fun nightly(context: Context) {
        if (System.currentTimeMillis() - prefs(context).getLong("count_kept_at", 0L) < EVERY_MS) return
        NightShift.work("memory count", ready = { unnoticed(context) }) { count(context, "count_kept_at", "night") }
    }

    private val startedAt = System.currentTimeMillis()

    /** By day, after the app has been used a while: what it holds then is what matters. Asked each minute. */
    fun byDay(context: Context) {
        val now = System.currentTimeMillis()
        if (now - startedAt < DAY_AFTER_MS || BackgroundHours.hours() || MemoryWatch.usedMb() < DAY_FROM_MB) return
        if (now - prefs(context).getLong("day_count_at", 0L) < EVERY_MS || !unnoticed(context)) return
        count(context, "day_count_at", "day")
    }

    private fun count(context: Context, noted: String, moment: String) {
        val prefs = prefs(context)
        // Noted first: a count that ends the app isn't tried again the next minute.
        prefs.edit().putLong(noted, System.currentTimeMillis()).commit()
        val folder = File(context.cacheDir, "memory-count").apply { deleteRecursively(); mkdirs() }
        try {
            if (folder.usableSpace < ROOM_NEEDED) return
            // What nobody holds isn't of interest.
            Runtime.getRuntime().gc()
            val file = File(folder, "memory.hprof")
            val from = System.currentTimeMillis()
            Debug.dumpHprofData(file.path)
            val paused = System.currentTimeMillis() - from
            val all = file.inputStream().use(::read)
            val lines = ArrayList<String>()
            lines += "memory count ($moment): ${all.sumOf { it.bytes } / MB} MB in ${all.sumOf { it.count }} objects (the app stood still ${paused / 1000} s)"
            all.take(SHOWN).chunked(6).mapTo(lines) { some -> "memory count: " + some.joinToString(" · ") { "${it.name} ${it.count} = ${mb(it.bytes)}" } }
            runCatching { HeapOwners.read(file, folder) }
                .onSuccess { owners ->
                    owners.take(OWNERS_SHOWN).chunked(6).mapTo(lines) { some -> "memory held by: " + some.joinToString(" · ") { "${it.name} ${mb(it.bytes)}" } }
                    val rest = owners.drop(OWNERS_SHOWN)
                    if (rest.isNotEmpty()) lines += "memory held by: ${rest.size} others ${mb(rest.sumOf { it.bytes })}"
                }
                .onFailure { lines += "memory held by: not worked out (${it.javaClass.simpleName} ${it.message})" }
            lines.forEach { TrackLog.d(TAG, it) }
            prefs.edit().putString("last_count", lines.joinToString("\n")).apply()
        } catch (e: Throwable) {
            TrackLog.w(TAG, "memory count failed: ${e.message}")
            prefs.edit().putString("last_count", "memory count failed: ${e.message}").apply()
        } finally {
            folder.deleteRecursively()
        }
    }

    private const val MB = 1024L * 1024

    private fun mb(bytes: Long) = "%.1f MB".format(java.util.Locale.ROOT, bytes / MB.toDouble())

    /** The last count said again: the night writes so much that by morning the log had lost it. */
    fun sayLast(context: Context) {
        prefs(context).getString("last_count", null)?.lines()?.forEach { TrackLog.d(TAG, "last $it") }
    }

    /** The objects of an HPROF file by class, the biggest first. Android's own (shared) ones left out. */
    fun read(input: InputStream): List<Total> {
        val names = HashMap<Long, String>()
        val classNames = HashMap<Long, String>()
        val totals = HashMap<Any, Total>()
        object : Hprof(input) {
            // Only class names are wanted, and those come short.
            override fun wantsText(id: Long, length: Int) = true
            override fun text(id: Long, value: String) { names[id] = value }
            override fun className(cls: Long, nameId: Long) { classNames[cls] = names[nameId].orEmpty().replace('/', '.') }
            override fun part(nameId: Long) = names[nameId] in setOf("zygote", "image")
            private fun add(key: Any, name: String, bytes: Long) {
                if (shared) return
                val t = totals.getOrPut(key) { Total(name) }
                t.count++
                t.bytes += bytes
            }
            override fun instance(id: Long, cls: Long, data: ByteArray, length: Int) = add(cls, "", length.toLong() + OBJECT_HEADER)
            override fun objects(id: Long, cls: Long, data: ByteArray, length: Int) = add(cls, "", length.toLong() + ARRAY_HEADER)
            override fun primitives(id: Long, type: Int, count: Int) {
                val bytes = count.toLong() * sizeOf(type)
                val size = when {
                    bytes < 1024 -> "small"
                    bytes < 64 * 1024 -> "medium"
                    else -> "big"
                }
                val name = "$size ${TYPES[type] ?: "?"}[]"
                add(name, name, bytes + ARRAY_HEADER)
            }
        }.read()
        return totals.map { (k, t) -> if (k is Long) Total(classNames[k].orEmpty().ifEmpty { "?" }, t.count, t.bytes) else t }
            .sortedByDescending { it.bytes }
    }

    private val TYPES = mapOf(4 to "boolean", 5 to "char", 6 to "float", 7 to "double", 8 to "byte", 9 to "short", 10 to "int", 11 to "long")
}
