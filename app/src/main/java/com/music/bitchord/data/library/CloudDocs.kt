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

    /** A store kept as a document: what it holds now, and changes from elsewhere (null: removed). */
    interface Store {
        fun snapshot(): Map<String, String>
        fun apply(changes: Map<String, String?>)

        /** Its values carry their dates and it goes by them: it is given all of the server's, and sends what it ends with. */
        val dated: Boolean get() = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        for (batch in batches(outgoing.entries.map { it.key to it.value })) {
            send(doc, batch.map { (k, v) -> Entry(k, v, System.currentTimeMillis()) })
            for ((k, v) in batch) if (v == null) shadow.hashes.remove(k) else shadow.hashes[k] = DocMerge.hash(v)
            shadow.save(file)
        }
        if (received + outgoing.size > 0) TrackLog.d(TAG, "$doc: ${outgoing.size} sent, $received received")
    }

    internal class Entry(val key: String, val value: String?, val at: Long)

    internal fun send(doc: String, entries: List<Entry>) {
        val list = JSONArray()
        entries.forEach { list.put(JSONObject().put("key", it.key).put("at", it.at).put("value", it.value ?: JSONObject.NULL)) }
        val r = SyncServer.call("/v1/docs/$doc", JSONObject().put("entries", list))
        r.optInt("rejected").takeIf { it > 0 }?.let { TrackLog.w(TAG, "$doc: the server refused $it entries") }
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
    internal fun value(doc: String, key: String): Found {
        val o = SyncServer.call("/v1/docs/$doc?key=" + java.net.URLEncoder.encode(key, "UTF-8"), quick = true)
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
        send(doc, listOf(Entry("all", Base64.encodeToString(packed.toByteArray(), Base64.NO_WRAP), System.currentTimeMillis())))
        file.writeText(hash)
        true
    }.onFailure { TrackLog.w(TAG, "$doc: ${it.message}") }.getOrDefault(false)

    fun blob(doc: String): String? = runCatching {
        value(doc, "all").value?.let { v ->
            java.util.zip.GZIPInputStream(Base64.decode(v, Base64.NO_WRAP).inputStream()).use { String(it.readBytes()) }
        }
    }.getOrNull()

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
