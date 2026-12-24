package com.music.bitchord.data.library

import android.content.Context
import android.util.Base64
import com.music.bitchord.data.BackgroundHours
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the app's small data (covers picked, details corrected, names learnt, lyrics)
 * on the sync server instead of whole JSON files rewritten in pCloud. A document is a set of
 * keys, each with its value; only the keys that changed travel, and the latest change wins.
 *
 * What was last agreed with the server is remembered per key (a hash), so a change made with
 * no connection is found and sent later. Without a server set up, or until a document has been
 * there once, its store goes on using pCloud ([active]).
 */
object CloudDocs {
    private const val TAG = "CloudDocs"
    private const val EVERY_MS = 6 * 60 * 60_000L
    private const val RETRY_MS = 15 * 60_000L
    private const val BATCH_ENTRIES = 500
    private const val BATCH_CHARS = 1_000_000

    // What the server takes at most for one entry (server/cloudflare: DOC_VALUE_BYTES).
    private const val KEY_CHARS = 1024
    private const val VALUE_BYTES = 1_800_000

    /** A store kept as a document: what it holds now, and changes from elsewhere (null: removed). */
    interface Store {
        fun snapshot(): Map<String, String>
        fun apply(changes: Map<String, String?>)

        /** Its values carry their dates and it goes by them: it is given all of the server's, and sends what it ends with. */
        val dated: Boolean get() = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("CloudDocs"))
    private val stores = ConcurrentHashMap<String, Store>()
    private val files = ConcurrentHashMap<String, CloudFiles>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val nextAt = ConcurrentHashMap<String, Long>()
    @Volatile private var dir: File? = null

    fun init(context: Context) {
        if (dir == null) dir = File(context.filesDir, "cloud_docs").apply { mkdirs() }
    }

    fun ready(): Boolean = SyncServer.ready()

    /** Whether [doc] lives on the server now: pCloud isn't read or written for it. */
    fun active(doc: String): Boolean = ready() && shadowFile(doc)?.isFile == true

    /** [store] is loaded from the phone: kept with the server from now on. */
    fun register(doc: String, store: Store) {
        stores[doc] = store
        changed(doc, 1_000)
    }

    internal fun register(files: CloudFiles) { this.files[files.doc] = files }

    /** Something in [doc] changed here: sent shortly, several changes together. */
    fun changed(doc: String, afterMs: Long = 5_000) {
        if (!ready()) return
        jobs.put(doc, scope.launch {
            delay(afterMs)
            sync(doc)
        })?.cancel()
    }

    /** Called by the sync server's loop while it can be reached. */
    internal fun tick() {
        val now = System.currentTimeMillis()
        for (doc in stores.keys) if (now >= (nextAt[doc] ?: 0L)) {
            nextAt[doc] = now + RETRY_MS
            scope.launch { sync(doc) }
        }
        if (BackgroundHours.now()) for ((doc, f) in files) if (now >= (nextAt[doc] ?: 0L)) {
            nextAt[doc] = now + EVERY_MS
            scope.launch { com.music.bitchord.data.NightShift.work("$doc to the server", quiet = true) { f.catchUp() } }
        }
    }

    private suspend fun sync(doc: String) {
        val store = stores[doc] ?: return
        locks.getOrPut(doc) { Mutex() }.withLock {
            runCatching { exchange(doc, store) }
                .onSuccess { nextAt[doc] = System.currentTimeMillis() + EVERY_MS }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    nextAt[doc] = System.currentTimeMillis() + RETRY_MS
                    TrackLog.w(TAG, "$doc: ${it.javaClass.simpleName}: ${it.message}")
                }
        }
    }

    private fun exchange(doc: String, store: Store) {
        val file = shadowFile(doc) ?: return
        val shadow = Shadow.load(file)
        // Nothing here but plenty agreed before: the phone's file was lost, not emptied by you.
        // Taken again from the server instead of removing it all there.
        if (store.snapshot().isEmpty() && shadow.hashes.size > 1) {
            TrackLog.w(TAG, "$doc: empty here, ${shadow.hashes.size} known; taken again from the server")
            shadow.hashes.clear()
            shadow.cursor = 0L
        }
        var received = 0
        do {
            val page = SyncServer.call("/v1/docs/$doc?since=${shadow.cursor}")
            val remote = LinkedHashMap<String, String?>()
            val entries = page.getJSONArray("entries")
            for (i in 0 until entries.length()) {
                val e = entries.getJSONObject(i)
                remote[e.getString("key")] = if (e.isNull("value")) null else e.getString("value")
            }
            val here = store.snapshot()
            val take = if (store.dated) remote.filter { (k, v) -> v != null && here[k] != v } else DocMerge.incoming(here, shadow.hashes, remote)
            if (store.dated) for ((k, v) in remote) if (v != null) shadow.hashes[k] = DocMerge.hash(v)
            if (take.isNotEmpty()) store.apply(take)
            for ((k, v) in take) if (v == null) shadow.hashes.remove(k) else shadow.hashes[k] = DocMerge.hash(v)
            received += take.size
            shadow.cursor = page.getLong("seq")
            shadow.save(file)
        } while (page.optBoolean("more"))

        // A dated store never removes: a key joined to another stays there, older than it.
        val outgoing = DocMerge.outgoing(store.snapshot(), shadow.hashes).filter { !store.dated || it.value != null }
        var sent = 0
        for (batch in batches(outgoing.entries.map { it.key to it.value })) {
            val refused = send(doc, batch.map { (k, v) -> Entry(k, v, System.currentTimeMillis()) })
            // Only what the server took counts as agreed: the rest is still to be sent.
            for ((k, v) in batch) if (k !in refused) {
                if (v == null) shadow.hashes.remove(k) else shadow.hashes[k] = DocMerge.hash(v)
                sent++
            }
            shadow.save(file)
        }
        if (received + sent > 0) TrackLog.d(TAG, "$doc: $sent sent, $received received")
    }

    internal class Entry(val key: String, val value: String?, val at: Long)

    /** [entries] sent. Returns the keys the server doesn't take, which are not saved there. */
    internal fun send(doc: String, entries: List<Entry>): Set<String> {
        val (good, bad) = entries.partition { fits(it.key, it.value) }
        val refused = bad + if (good.isEmpty()) emptyList() else refusedOf(good) { some ->
            val list = JSONArray()
            some.forEach { list.put(JSONObject().put("key", it.key).put("at", it.at).put("value", it.value ?: JSONObject.NULL)) }
            SyncServer.call("/v1/docs/$doc", JSONObject().put("entries", list)).optInt("rejected")
        }
        for (e in refused) if (told.add("$doc/${e.key}")) {
            TrackLog.w(TAG, "$doc: '${e.key.take(80)}' is not saved on the server: refused (${(e.value?.length ?: 0) / 1024} K characters)")
        }
        return refused.mapTo(HashSet()) { it.key }
    }

    /** The refused keys already in the log, so each is there once a run. */
    private val told: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Whether the server takes an entry of this size. */
    internal fun fits(key: String, value: String?): Boolean =
        key.length in 1..KEY_CHARS &&
            (value == null || value.length <= VALUE_BYTES / 3 || value.toByteArray().size <= VALUE_BYTES)

    /**
     * Those of [all] that [post] refuses, when it only says how many: asked again by halves.
     * What was taken the first time is the same change again, and the server passes over it.
     */
    internal fun <T> refusedOf(all: List<T>, post: (List<T>) -> Int): List<T> {
        val n = post(all)
        if (n <= 0) return emptyList()
        if (n >= all.size) return all
        val half = all.size / 2
        return refusedOf(all.subList(0, half), post) + refusedOf(all.subList(half, all.size), post)
    }

    /** As [send], for what is of no use unless all of it is there. */
    private fun sendAll(doc: String, entries: List<Entry>) {
        if (send(doc, entries).isNotEmpty()) error("the server refused it")
    }

    internal fun batches(all: List<Pair<String, String?>>): List<List<Pair<String, String?>>> {
        val out = ArrayList<List<Pair<String, String?>>>()
        var now = ArrayList<Pair<String, String?>>()
        var chars = 0
        for (e in all) {
            val size = e.first.length + (e.second?.length ?: 0)
            if (now.isNotEmpty() && (now.size == BATCH_ENTRIES || chars + size > BATCH_CHARS)) {
                out += now
                now = ArrayList()
                chars = 0
            }
            now += e
            chars += size
        }
        if (now.isNotEmpty()) out += now
        return out
    }

    /** One value of [doc], asked for on its own. */
    internal fun value(doc: String, key: String, quick: Boolean = true): Found {
        val o = SyncServer.call("/v1/docs/$doc?key=" + java.net.URLEncoder.encode(key, "UTF-8"), quick = quick)
        val e = o.optJSONObject("entry") ?: return Found(false, null)
        return Found(true, if (e.isNull("value")) null else e.getString("value"))
    }

    /** [known]: the server has something to say about the key, if only that it was removed. */
    internal class Found(val known: Boolean, val value: String?)

    /** A whole text (one that can be worked out again) kept as a single compressed value. */
    fun putBlob(doc: String, text: String): Boolean = runCatching {
        val file = File(dir ?: return false, "$doc.blob")
        val hash = DocMerge.hash(text)
        if (file.isFile && file.readText() == hash) return true
        val packed = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(text.toByteArray()) } }
        sendAll(doc, listOf(Entry("all", Base64.encodeToString(packed.toByteArray(), Base64.NO_WRAP), System.currentTimeMillis())))
        file.writeText(hash)
        true
    }.onFailure { TrackLog.w(TAG, "$doc: ${it.message}") }.getOrDefault(false)

    fun blob(doc: String): String? = runCatching {
        value(doc, "all").value?.let { v ->
            java.util.zip.GZIPInputStream(Base64.decode(v, Base64.NO_WRAP).inputStream()).use { String(it.readBytes()) }
        }
    }.getOrNull()

    // ── A file kept whole, compressed and in parts ─────────────────────────

    private const val PART_BYTES = 900_000 // As base64, under the server's limit for one value.

    private fun sentFile(doc: String): File? = dir?.let { File(it, "$doc.sent") }

    /** Whether [doc]'s file was sent from here, or taken, before. */
    fun knowsFile(doc: String): Boolean = sentFile(doc)?.isFile == true

    /** BitChord Audio: whether [doc]'s file went less than a day ago: it goes whole, so once a day is enough. */
    fun sentToday(doc: String): Boolean = sentToday(sentFile(doc)?.takeIf { it.isFile }?.readText().orEmpty(), System.currentTimeMillis())

    internal fun sentToday(note: String, now: Long): Boolean =
        note.split('|').getOrNull(2)?.toLongOrNull()?.let { now - it in 0 until 24 * 60 * 60_000L } == true

    /** [file] sent if it changed since the last time. */
    fun putFile(doc: String, file: File): Boolean {
        val note = sentFile(doc) ?: return false
        val stamp = "${file.length()}:${file.lastModified()}"
        val last = note.takeIf { it.isFile }?.readText()?.split('|').orEmpty()
        if (last.firstOrNull() == stamp) return true
        val sum = java.util.zip.CRC32()
        val packed = File(note.parentFile, "$doc.gz")
        try {
            java.util.zip.GZIPOutputStream(packed.outputStream().buffered()).use { out ->
                java.util.zip.CheckedInputStream(file.inputStream(), sum).use { it.copyTo(out) }
            }
            // Written again just the same.
            if (last.getOrNull(1) != sum.value.toString()) {
                var n = 0
                packed.inputStream().use { input ->
                    while (true) {
                        val part = readPart(input) ?: break
                        sendAll(doc, listOf(Entry("part$n", Base64.encodeToString(part, Base64.NO_WRAP), System.currentTimeMillis())))
                        n++
                    }
                }
                // Last: until it is there, whoever asks gets parts that don't add up, and leaves them.
                sendAll(doc, listOf(Entry("file", JSONObject().put("parts", n).put("sum", sum.value).toString(), System.currentTimeMillis())))
                TrackLog.d(TAG, "$doc: ${file.length() / 1024} KB sent as ${packed.length() / 1024} KB")
            }
            // When it last went, not when it was last found to be the same.
            val sentNow = last.getOrNull(1) != sum.value.toString()
            note.writeText("$stamp|${sum.value}|${if (sentNow) System.currentTimeMillis() else last.getOrNull(2) ?: 0L}")
            return true
        } finally {
            packed.delete()
        }
    }

    private fun readPart(input: java.io.InputStream): ByteArray? {
        val buf = ByteArray(PART_BYTES)
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return if (n == 0) null else buf.copyOf(n)
    }

    /** [doc]'s file written to [into]; false when the server has none. Throws when it can't be had whole. */
    fun fileFrom(doc: String, into: File): Boolean {
        val about = JSONObject(value(doc, "file", quick = false).value ?: return false)
        val packed = File(into.parentFile, into.name + ".gz")
        val tmp = File(into.parentFile, into.name + ".tmp")
        try {
            packed.outputStream().use { out ->
                for (i in 0 until about.getInt("parts")) {
                    out.write(Base64.decode(value(doc, "part$i", quick = false).value ?: error("part $i missing"), Base64.NO_WRAP))
                }
            }
            val sum = java.util.zip.CRC32()
            tmp.outputStream().use { out ->
                java.util.zip.CheckedInputStream(java.util.zip.GZIPInputStream(packed.inputStream().buffered()), sum).use { it.copyTo(out) }
            }
            if (sum.value != about.getLong("sum")) error("the parts don't add up")
            if (!tmp.renameTo(into)) error("not written")
            sentFile(doc)?.writeText("taken|${sum.value}")
            return true
        } finally {
            packed.delete()
            tmp.delete()
        }
    }

    private fun shadowFile(doc: String): File? = dir?.let { File(it, "$doc.json") }

    /** What was last agreed with the server: how far its changes were read, and each value's hash. */
    private class Shadow(var cursor: Long, val hashes: MutableMap<String, String>) {
        fun save(file: File) {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(JSONObject().put("cursor", cursor).put("h", JSONObject(hashes as Map<*, *>)).toString())
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }

        companion object {
            fun load(file: File): Shadow = runCatching {
                val o = JSONObject(file.readText())
                val h = o.getJSONObject("h")
                Shadow(o.getLong("cursor"), h.keys().asSequence().associateWithTo(HashMap()) { h.getString(it) })
            }.getOrElse { Shadow(0L, HashMap()) }
        }
    }
}

/** BitChord Audio: which side each key of a [CloudDocs] document is taken from. */
internal object DocMerge {
    fun hash(v: String): String = v.hashCode().toString(36) + "." + v.length

    /**
     * What to take from [remote]. A key changed here since it was last agreed keeps the change
     * made here (it is sent next); one never agreed takes the server's.
     */
    fun incoming(local: Map<String, String>, agreed: Map<String, String>, remote: Map<String, String?>): Map<String, String?> =
        remote.filter { (k, v) ->
            val here = local[k]
            val before = agreed[k]
            when {
                here == v -> before != v?.let(::hash)
                before == null -> true
                else -> here?.let(::hash) == before
            }
        }

    /** What changed here since it was agreed (null: removed). */
    fun outgoing(local: Map<String, String>, agreed: Map<String, String>): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        for ((k, v) in local) if (agreed[k] != hash(v)) out[k] = v
        for (k in agreed.keys) if (k !in local) out[k] = null
        return out
    }
}
