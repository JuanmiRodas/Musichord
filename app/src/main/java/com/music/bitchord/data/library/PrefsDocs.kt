package com.music.bitchord.data.library

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.NightShift
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sync.SettingsSync
import com.music.bitchord.download.Downloads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * BitChord Audio: the settings and the small things learnt about your songs, on the sync server
 * key by key ([CloudDocs]) instead of whole files sent to pCloud at every change.
 *
 * What comes from another device waits for the next start ([applyPending], before anything has
 * read its settings), as with [SettingsSync]: the stores keep their own copy in memory. A key
 * changed here meanwhile keeps the change made here.
 *
 * Also [FILES], the small stores that are one file each. Until the server has a document, its
 * preferences go on being kept in pCloud ([SettingsSync], CloudBackup).
 */
object PrefsDocs {
    private const val TAG = "CloudDocs"
    private const val NOT_SAME = "bitchord_not_same"
    private const val WAITING_FILES = "cloud_docs_files"

    /** Whether the settings live on the server now. */
    val settingsThere: Boolean get() = CloudDocs.active(docOf("bitchord_settings"))

    private val PREFS = listOf(
        "bitchord_settings",
        "bitchord_library_folders",
        "bitchord_offline_playlists",
        "bitchord_original_versions",
        "bitchord_merged_choices",
        "bitchord_source_choices",
        "bitchord_song_origins",
        "bitchord_artist_links",
        "bitchord_lyric_offsets",
        "bitchord_bad_lyrics",
        "bitchord_video_mode",
        "bitchord_videos_found",
        "bitchord_youtube_twins",
        "bitchord_youtube_refused",
        "bitchord_verified_copies",
        com.music.bitchord.data.sources.HeardLinks.PREFS,
        NOT_SAME,
    )

    val FILES = SettingsSync.FILES + com.music.bitchord.playback.smart.VideoAligner.FILE + Downloads.COPY

    private fun docOf(name: String) = "prefs-" + name.removePrefix("bitchord_").replace('_', '-')
    private fun fileDocOf(name: String) = "file-" + name.substringBeforeLast('.').lowercase().replace(Regex("[^a-z0-9]+"), "-")

    /** Keys about this phone, or secret, never leave it; the per-song stores have none. */
    private fun kept(name: String, key: String) =
        (name != "bitchord_settings" && name != "bitchord_library_folders") || SettingsSync.synced(key)

    /** Whether [name] is on the server, so pCloud needn't have it. */
    fun has(name: String): Boolean = name in PREFS && CloudDocs.active(docOf(name))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("PrefsDocs"))
    private val stores = ArrayList<Kept>()

    /** What came for the next start is put in place. Before anything reads its settings. */
    fun applyPending(context: Context) {
        val dir = File(context.filesDir, "cloud_docs")
        for (name in PREFS) {
            val file = File(dir, docOf(name) + ".next")
            if (!file.isFile) continue
            runCatching {
                val waiting = Waiting.load(file)
                val sp = context.getSharedPreferences(name, Context.MODE_PRIVATE)
                val ready = waiting.stillGood(encode(name, sp))
                val edit = sp.edit()
                for ((k, v) in ready) if (v == null) edit.remove(k) else PrefText.put(edit, k, v)
                edit.commit()
                TrackLog.d(TAG, "${docOf(name)}: ${ready.size} changes from the server in place")
            }.onFailure { TrackLog.w(TAG, "${docOf(name)}: what came wasn't put in place: ${it.message}") }
            file.delete()
        }
        val waiting = File(context.filesDir, WAITING_FILES)
        waiting.listFiles().orEmpty().filter { it.name in FILES }.forEach { f ->
            // The list of downloads is joined to the one here, by Downloads.
            val to = File(context.filesDir, if (f.name == Downloads.COPY) Downloads.CAME else f.name)
            if (!f.renameTo(to)) runCatching { f.copyTo(to, overwrite = true) }
        }
        waiting.deleteRecursively()
    }

    fun start(context: Context) {
        val app = context.applicationContext
        scope.launch {
            // The start left in peace.
            delay(30_000)
            for (name in PREFS) {
                val k = Kept(app, name)
                stores += k
                CloudDocs.register(docOf(name), k)
                delay(1_500)
            }
            while (true) {
                if (AppSettings.meteredConnection.value == false) for (f in FILES) {
                    runCatching { keepFile(app, f) }.onFailure { TrackLog.w(TAG, "$f: ${it.javaClass.simpleName}: ${it.message}") }
                }
                delay(60 * 60_000L)
            }
        }
    }

    private fun keepFile(context: Context, name: String) {
        if (!CloudDocs.ready()) return
        val file = File(context.filesDir, name)
        val waiting = File(File(context.filesDir, WAITING_FILES).apply { mkdirs() }, name)
        // Taken already: it goes in on the next start, and nothing is sent over it until then.
        if (waiting.isFile) return
        val doc = fileDocOf(name)
        if (!CloudDocs.knowsFile(doc)) {
            // This phone's first time with it: the server's, when it has one.
            if (CloudDocs.fileFrom(doc, waiting)) {
                TrackLog.d(TAG, "$name: taken from the server, for the next start")
                return
            }
        }
        if (CloudDocs.sentToday(doc)) return
        if (name == Downloads.COPY) Downloads.writeCopy(context)
        if (file.isFile) CloudDocs.putFile(doc, file)
    }

    private fun encode(name: String, sp: SharedPreferences): Map<String, String> {
        val out = HashMap<String, String>()
        for ((k, v) in sp.all) if (kept(name, k)) PrefText.of(v)?.let { out[k] = it }
        return out
    }

    /** One preferences file as a document. */
    private class Kept(private val context: Context, private val name: String) : CloudDocs.Store {
        private val sp = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        private val file = File(File(context.filesDir, "cloud_docs"), docOf(name) + ".next")
        private val waiting = Waiting.load(file)

        // Held here: preferences keep their listeners weakly.
        private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || kept(name, key)) CloudDocs.changed(docOf(name), 20_000)
        }

        init { sp.registerOnSharedPreferenceChangeListener(listener) }

        @Synchronized
        override fun snapshot(): Map<String, String> = waiting.over(encode(name, sp))

        @Synchronized
        override fun apply(changes: Map<String, String?>) {
            var rest = changes
            // Pairs told apart by hand are only ever added to, and can go in at once.
            if (name == NOT_SAME) changes["pairs"]?.let { theirs ->
                val all = PrefText.set(theirs) + sp.getStringSet("pairs", emptySet()).orEmpty()
                sp.edit().putStringSet("pairs", all).commit()
                NotSame.reload(context)
                rest = changes - "pairs"
            }
            waiting.add(rest.filterKeys { kept(name, it) }, encode(name, sp))
            waiting.save(file)
        }
    }
}

/**
 * Changes from elsewhere waiting for the next start: each with what was here when it came, so
 * a key changed here since keeps that.
 */
internal class Waiting(private val changes: MutableMap<String, Pair<String?, String?>> = HashMap()) {
    fun add(new: Map<String, String?>, here: Map<String, String>) {
        for ((k, v) in new) if (here[k] == v) changes.remove(k) else changes[k] = v to here[k]
    }

    /** Those whose key is still as it was. */
    fun stillGood(here: Map<String, String>): Map<String, String?> =
        changes.filter { (k, c) -> here[k] == c.second }.mapValues { it.value.first }

    /** [here] as it will be after the next start. */
    fun over(here: Map<String, String>): Map<String, String> {
        if (changes.isEmpty()) return here
        val out = HashMap(here)
        for ((k, v) in stillGood(here)) if (v == null) out.remove(k) else out[k] = v
        return out
    }

    fun save(file: File) {
        if (changes.isEmpty()) { file.delete(); return }
        val o = JsonObject(changes.mapValues { (_, c) -> JsonArray(listOf(JsonPrimitive(c.first), JsonPrimitive(c.second))) })
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    companion object {
        fun load(file: File): Waiting = Waiting(
            runCatching {
                Json.parseToJsonElement(file.readText()).jsonObject.mapValuesTo(HashMap()) { (_, v) ->
                    v.jsonArray[0].jsonPrimitive.contentOrNull to v.jsonArray[1].jsonPrimitive.contentOrNull
                }
            }.getOrElse { HashMap() },
        )
    }
}

/** A preference's value as text, its type first; the same value is always the same text. */
internal object PrefText {
    fun of(v: Any?): String? = when (v) {
        is String -> "s:$v"
        is Boolean -> "b:$v"
        is Int -> "i:$v"
        is Long -> "l:$v"
        is Float -> "f:$v"
        is Set<*> -> "x:" + JsonArray(v.map { it.toString() }.sorted().map { JsonPrimitive(it) })
        else -> null
    }

    fun set(text: String): Set<String> {
        if (!text.startsWith("x:")) return emptySet()
        return Json.parseToJsonElement(text.substring(2)).jsonArray.mapTo(HashSet()) { it.jsonPrimitive.content }
    }

    /** The value [text] stands for; null when it isn't one. */
    fun value(text: String): Any? {
        val v = text.drop(2)
        return when (text.take(2)) {
            "s:" -> v
            "b:" -> v.toBooleanStrictOrNull()
            "i:" -> v.toIntOrNull()
            "l:" -> v.toLongOrNull()
            "f:" -> v.toFloatOrNull()
            "x:" -> runCatching { set(text) }.getOrNull()
            else -> null
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun put(edit: SharedPreferences.Editor, key: String, text: String) {
        when (val v = value(text)) {
            is String -> edit.putString(key, v)
            is Boolean -> edit.putBoolean(key, v)
            is Int -> edit.putInt(key, v)
            is Long -> edit.putLong(key, v)
            is Float -> edit.putFloat(key, v)
            is Set<*> -> edit.putStringSet(key, v as Set<String>)
            else -> Unit
        }
    }
}
