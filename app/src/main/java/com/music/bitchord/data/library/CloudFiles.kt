package com.music.bitchord.data.library

import android.util.Base64
import com.music.bitchord.data.BackgroundHours
import com.music.bitchord.data.TrackLog
import java.io.File

/**
 * BitChord Audio: a folder of small files (kept lyrics, translations) as a document of the sync
 * server, a key per file. Each goes up as it is written; those that couldn't, at night. One
 * the phone doesn't have is asked for by name when it is needed, never the whole folder.
 *
 * [binary]: sent as base64. Files are told apart by their date, noted in [index] once sent.
 */
class CloudFiles(val doc: String, private val dir: File, private val binary: Boolean, private val mine: (String) -> Boolean) {
    private val index = File(dir, ".cloud")
    private val sent = HashMap<String, Long>()

    private companion object {
        /** In place of a date: removed here and the server not told yet, and told. */
        const val GONE = -1L
        const val TOLD = -2L
    }

    init {
        runCatching {
            if (index.isFile) index.forEachLine { l ->
                val at = l.substringAfterLast('\t').toLongOrNull() ?: return@forEachLine
                sent[l.substringBeforeLast('\t')] = at
            }
        }
        CloudDocs.register(this)
    }

    private fun note(files: List<Pair<String, Long>>) = synchronized(sent) {
        files.forEach { (n, at) -> sent[n] = at }
        runCatching { index.appendText(files.joinToString("") { (n, at) -> "$n\t$at\n" }) }
        Unit
    }

    private fun text(f: File): String = if (binary) Base64.encodeToString(f.readBytes(), Base64.NO_WRAP) else f.readText()

    /** [f] sent now; when it can't be, it goes up at night. */
    fun send(f: File): Boolean {
        if (!CloudDocs.ready()) return false
        val at = f.lastModified()
        return runCatching {
            if (CloudDocs.send(doc, listOf(CloudDocs.Entry(f.name, text(f), at))).isNotEmpty()) return false
            note(listOf(f.name to at))
        }.onFailure { TrackLog.w("CloudDocs", "$doc: ${it.message}") }.isSuccess
    }

    /** The file [name] is gone here on purpose: gone there too (at night, when it can't be told now). */
    fun remove(name: String) {
        if (!CloudDocs.ready()) return
        note(listOf(name to GONE))
        forget(listOf(name))
    }

    private fun forget(names: List<String>) = runCatching {
        val refused = CloudDocs.send(doc, names.map { CloudDocs.Entry(it, null, System.currentTimeMillis()) })
        note(names.filter { it !in refused }.map { it to TOLD })
    }.onFailure { TrackLog.w("CloudDocs", "$doc: ${it.message}") }

    /** Whether the server knows [name] — if so and it isn't removed, written [into]. Null: it couldn't be asked. */
    fun fetch(name: String, into: File): Boolean? {
        if (!CloudDocs.ready()) return null
        if (synchronized(sent) { sent[name] } == GONE) return true
        return runCatching {
            val found = CloudDocs.value(doc, name)
            found.value?.let { v ->
                val tmp = File(into.parentFile, into.name + ".part")
                if (binary) tmp.writeBytes(Base64.decode(v, Base64.NO_WRAP)) else tmp.writeText(v)
                if (!tmp.renameTo(into)) error("couldn't keep $name")
                note(listOf(name to into.lastModified()))
            }
            found.known
        }.getOrNull()
    }

    internal fun catchUp() {
        val gone = synchronized(sent) { sent.filterValues { it == GONE }.keys.toList() }.filter { !File(dir, it).exists() }
        gone.chunked(500).forEach { forget(it) }
        val todo = dir.listFiles { f -> f.isFile && mine(f.name) }.orEmpty()
            .filter { f -> synchronized(sent) { sent[f.name] } != f.lastModified() }
        if (todo.isEmpty()) return
        var done = 0
        runCatching {
            // A few at a time, read as they go: thousands of them don't fit in memory together.
            for (some in todo.chunked(50)) {
                if (!BackgroundHours.now()) break
                val stamps = some.associate { it.name to it.lastModified() }
                for (batch in CloudDocs.batches(some.map { it.name to text(it) })) {
                    val refused = CloudDocs.send(doc, batch.map { (n, v) -> CloudDocs.Entry(n, v, stamps.getValue(n)) })
                    val taken = batch.filter { (n, _) -> n !in refused }
                    note(taken.map { (n, _) -> n to stamps.getValue(n) })
                    done += taken.size
                }
            }
        }.onFailure { TrackLog.w("CloudDocs", "$doc: ${it.message}") }
        TrackLog.d("CloudDocs", "$doc: $done of ${todo.size} files sent")
    }
}
