package com.music.bitchord.data.library

import android.content.Context
import android.os.Build
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.CatalogStore
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: the songs this phone put in the library by itself ([StarredToLibrary]), one line
 * each in `Biblioteca/.bitchord-library/library-adds/<device>.jsonl`, for the Mac to do what
 * Android can't: a Finder alias in each folder of `alias` (the other artists credited, who had a
 * folder already), and the song's entry in song-links.json. Format: LIBRARY_ADDS.md.
 *
 * Kept here too, for good: until the Mac has mapped a song this is what says it is in the library.
 */
object LibraryAdds {
    private const val TAG = "BitChord"
    private const val DIR = ".bitchord-library/library-adds/"
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val PREFS = "bitchord_library_adds"
    private const val UNSENT = "unsent"

    @Volatile private var file: File? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null
    /** YouTube id → its file in the library. */
    private val paths = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lock = Mutex()

    private val device: String
        get() = "phone-" + (Build.MODEL ?: "android").lowercase().replace(Regex("[^a-z0-9_-]+"), "_")

    fun init(context: Context) {
        if (file != null) return
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val f = File(File(context.filesDir, "library_adds").apply { mkdirs() }, "$device.jsonl")
        file = f
        lines(runCatching { f.readText() }.getOrDefault("")).forEach(::learn)
    }

    private fun lines(text: String): List<JSONObject> =
        text.lineSequence().mapNotNull { l -> runCatching { JSONObject(l) }.getOrNull()?.takeIf { it.optString("id").isNotBlank() } }.toList()

    private fun learn(o: JSONObject) {
        val f = o.optString("f").takeIf { it.isNotBlank() } ?: return
        o.optJSONArray("y")?.let { y -> for (i in 0 until y.length()) paths[y.optString(i)] = f }
    }

    /** The file [videoId] was put in the library as, by this phone. */
    fun pathOf(videoId: String): String? = paths[videoId]

    /** One more, kept at once and sent with the next [send]. */
    fun add(videoId: String, path: String, title: String, artist: String, release: LibraryFiling.Release, seconds: Int?, aliases: List<String>, upload: com.music.bitchord.data.model.Upload? = null, alone: Boolean = false, use: String? = null) {
        val o = line("a-" + java.util.UUID.randomUUID(), System.currentTimeMillis(), videoId, path, title, artist, release, seconds, aliases)
        upload?.let { o.put("up", JSONObject().put("t", it.title).put("c", it.channel)) }
        // A recording of its own (a fan's edit, a dub, a cover): never one with the song released.
        if (alone) o.put("alone", true)
        use?.takeIf { it.isNotBlank() }?.let { o.put("use", it) }
        synchronized(this) {
            file?.appendText(o.toString() + "\n")
            learn(o)
        }
        prefs?.edit()?.putBoolean(UNSENT, true)?.apply()
    }

    private fun line(
        id: String, at: Long, videoId: String, path: String, title: String, artist: String, release: LibraryFiling.Release, seconds: Int?, aliases: List<String>,
    ): JSONObject = JSONObject().put("id", id).put("at", at).put("via", "phone").put("op", "add")
        .put("f", path).put("y", JSONArray().put(videoId)).put("t", title).put("a", artist).put("l", release.title)
        .apply { release.year?.let { put("year", it) }; seconds?.let { put("s", it) } }
        .put("alias", JSONArray(aliases))

    /** What was added here, into this device's own file in pCloud: what that has and the phone doesn't (the app installed again) is kept. */
    suspend fun send() = lock.withLock {
        val p = prefs ?: return@withLock
        val f = file ?: return@withLock
        if (!p.getBoolean(UNSENT, false)) return@withLock
        val lib = SeriesCatalog.libraryUrl() ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val dir = lib + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"
        val url = dir + SeriesCatalog.encodePath(f.name)
        val listed = WebDavClient.listFiles(dir, user, pass).getOrElse { e ->
            // No such folder yet: made with the first song. Anything else: nothing is known, nothing is written.
            if ("404" !in e.message.orEmpty()) throw e
            WebDavClient.ensureCollection(dir, user, pass).getOrThrow()
            emptyList()
        }
        val there = if (listed.none { it.displayName == f.name }) emptyList() else lines(WebDavClient.readText(url, user, pass, MAX_BYTES).getOrThrow())
        val all = synchronized(this) {
            val mine = lines(f.readText())
            val known = mine.mapTo(HashSet()) { it.optString("id") }
            val back = there.filter { it.optString("id") !in known }
            (back + mine).sortedBy { it.optLong("at") }.also { if (back.isNotEmpty()) { CatalogStore.replace(f, text(it)); back.forEach(::learn) } }
        }
        val bytes = text(all).toByteArray()
        WebDavClient.putFile(url, bytes.inputStream(), bytes.size.toLong(), "application/x-ndjson", user, pass, overwrite = true).getOrThrow()
        synchronized(this) { if (lines(f.readText()).size == all.size) p.edit().putBoolean(UNSENT, false).apply() }
        TrackLog.d(TAG, "library adds: ${all.size - there.size} sent for the Mac (${all.size} in all)")
    }

    private fun text(all: List<JSONObject>): String = all.joinToString("") { it.toString() + "\n" }
}
