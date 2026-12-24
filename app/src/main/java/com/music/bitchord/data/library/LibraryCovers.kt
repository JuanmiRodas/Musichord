package com.music.bitchord.data.library

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.covers.ReleaseCovers
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteArtworkStore
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.Normalizer

/**
 * BitChord Audio: the album covers the Mac chose for the library (`Biblioteca/.bitchord-library/
 * covers/covers.json`, macLibrary/COVERS_SPEC.md) — the release's own cover, for its page and
 * its card. A song shows the picture inside its file, the release it first came out on; its
 * folder's cover only when it has none ([ownFirst]), or first of all for a concert's ([coverOfLive]).
 *
 * Only what the phone needs is kept: each release's folder → its cover image
 * (`covers/img/<hash>.jpg`), a few hundred KB. The 6 MB file is read entry by entry when pCloud
 * says it changed (its folder is listed first; every 6 hours on Wi-Fi, a day on data), never
 * held whole.
 */
object LibraryCovers {

    private const val TAG = "BitChord"
    private const val DIR = ".bitchord-library/covers/"
    private const val FILE = "covers.json"
    private const val KEPT = "library_covers.tsv"
    private const val WIFI_EVERY_MS = 6L * 60 * 60 * 1000
    private const val METERED_EVERY_MS = 24L * 60 * 60 * 1000

    /** Album folder (relative to Biblioteca, NFC, no trailing slash) → cover path (relative to covers/). */
    @Volatile private var byFolder: Map<String, String> = emptyMap()
    @Volatile private var dir: File? = null
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("LibraryCovers"))

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    fun init(context: Context) {
        if (dir != null) return
        dir = context.filesDir
        scope.launch {
            runCatching {
                val f = File(context.filesDir, KEPT)
                if (f.isFile) {
                    val map = HashMap<String, String>()
                    f.forEachLine { line ->
                        val tab = line.indexOf('\t')
                        if (tab > 0) map[line.substring(0, tab)] = line.substring(tab + 1)
                    }
                    byFolder = map
                    checkedAt = f.lastModified()
                    _version.value++
                }
            }
            while (true) {
                if (AppSettings.meteredConnection.value != null) runCatching { sync() }
                    .onFailure { TrackLog.w(TAG, "library covers: ${it.message}") }
                delay(30 * 60_000L)
            }
        }
    }

    @Volatile private var lastStamp: String? = null

    /** The mapping has just changed, so its covers may have: asked now (on Wi-Fi), read only if they did. */
    fun mappingChanged() {
        if (dir == null || AppSettings.meteredConnection.value != false) return
        scope.launch { runCatching { sync(now = true) }.onFailure { TrackLog.w(TAG, "library covers: ${it.message}") } }
    }

    suspend fun sync(force: Boolean = false, now: Boolean = false) {
        val every = if (AppSettings.meteredConnection.value == false) WIFI_EVERY_MS else METERED_EVERY_MS
        if (!force && !now && checkedAt != 0L && System.currentTimeMillis() - checkedAt < every) return
        lock.withLock {
            val base = SeriesCatalog.libraryUrl() ?: return
            val folderUrl = base + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"
            val user = AppSettings.webdavUsername.value
            val pass = AppSettings.webdavPassword.value
            val stamp = WebDavClient.listFiles(folderUrl, user, pass).getOrNull()
                ?.firstOrNull { it.displayName == FILE }?.let { "${it.size}|${it.modified}" }
            val d = dir ?: return
            checkedAt = System.currentTimeMillis()
            val kept = File(d, KEPT)
            if (!force && stamp != null && stamp == lastStamp && kept.isFile) return
            val tmp = File(d, "library_covers.json.part")
            WebDavClient.download(folderUrl + FILE, user, pass, tmp)
                .onFailure { TrackLog.w(TAG, "library covers: reading $FILE failed: ${it.message}"); tmp.delete(); return }
            val map = HashMap<String, String>(8192)
            val ok = runCatching { readReleases(tmp) { folder, cover -> map[folder] = cover } }.isSuccess
            tmp.delete()
            if (!ok || map.isEmpty()) {
                TrackLog.w(TAG, "library covers: $FILE had no readable releases")
                return
            }
            runCatching {
                val out = File(d, "$KEPT.tmp")
                out.bufferedWriter().use { w -> map.forEach { (k, v) -> w.append(k).append('\t').append(v).append('\n') } }
                if (!out.renameTo(kept)) { kept.delete(); out.renameTo(kept) }
            }
            byFolder = map
            lastStamp = stamp
            _version.value++
            TrackLog.d(TAG, "library covers: ${map.size} album covers from the library")
        }
    }

    /** `releases` of covers.json, one at a time: each one's folder and its cover's file. */
    private fun readReleases(file: File, onRelease: (String, String) -> Unit) {
        file.bufferedReader(Charsets.UTF_8, 64 * 1024).use { input ->
            val r = JsonReader(input)
            r.isLenient = true
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() != "releases" || r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                r.beginObject()
                while (r.hasNext()) {
                    r.nextName()
                    if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                    var folder: String? = null
                    var cover: String? = null
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "folder" -> folder = if (r.peek() == JsonToken.STRING) r.nextString() else { r.skipValue(); null }
                            "cover" -> if (r.peek() == JsonToken.BEGIN_OBJECT) {
                                r.beginObject()
                                while (r.hasNext()) {
                                    if (r.nextName() == "file" && r.peek() == JsonToken.STRING) cover = r.nextString() else r.skipValue()
                                }
                                r.endObject()
                            } else r.skipValue()
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                    val f = folder?.let(::norm)
                    if (!f.isNullOrEmpty() && !cover.isNullOrBlank()) onRelease(f, cover!!)
                }
                r.endObject()
            }
            r.endObject()
        }
    }

    internal fun norm(path: String) = Normalizer.normalize(path.trim().trim('/'), Normalizer.Form.NFC)

    private val DISC = Regex("""(?i)^(disc|disk|cd|disco)\s*\d+$""")

    /** Whether [url] is one of the library's cover images. */
    fun isCover(url: String?): Boolean = url != null && "/${DIR}img/" in url

    /**
     * The cover [song] was given, unless it is only its folder's (as lists, queues and likes
     * saved before kept it): then its own, with the folder's for a file without a picture.
     */
    fun ownFirst(song: Song): String? {
        val given = song.thumbnailUrl
        if (!isCover(given) || !WebDavConfig.isWebDavId(song.videoId) || given != coverFor(song.videoId)) return given
        return RemoteArtworkStore.embeddedUrlFor(song.videoId, given)
    }

    /**
     * The library's cover for the song [id] (a pCloud file of Biblioteca): its album folder's
     * (or, for a "Disc 2" folder, the album's above it). Null when the library has none.
     */
    fun coverFor(id: String?): String? {
        var folder = folderOf(id) ?: return null
        val base = SeriesCatalog.libraryUrl() ?: return null
        // BitChord Audio: the cover you picked for the album comes first.
        ReleaseCovers.ofFolder(folder)?.let { return it }
        val cover = byFolder[folder] ?: run {
            if (DISC.matches(folder.substringAfterLast('/'))) {
                folder = folder.substringBeforeLast('/', "")
                ReleaseCovers.ofFolder(folder)?.let { return it }
                byFolder[folder]
            } else null
        } ?: return null
        return base + SeriesCatalog.encodePath(DIR + cover)
    }

    /** Whether [folder] is a concert's of its own ("Yuki Kajiura/Lives/…"). */
    internal fun isLive(folder: String): Boolean = "/Lives/" in "/$folder"

    /**
     * The library's cover of the concert the song [id] is from: a live take came out nowhere
     * before, so its picture is its concert's, not whatever its file carries. Null otherwise.
     */
    fun coverOfLive(id: String?): String? = if (folderOf(id)?.let(::isLive) == true) coverFor(id) else null

    /** The folder of the library the file [id] is in ("Garnet Crow/Singles/2000 - flying"). */
    fun folderOf(id: String?): String? {
        if (id.isNullOrBlank()) return null
        val url = WebDavConfig.fileUrlOf(id) ?: id.takeIf { it.startsWith("http") } ?: return null
        val base = SeriesCatalog.libraryUrl() ?: return null
        fun decode(u: String) = runCatching { java.net.URLDecoder.decode(u.replace("+", "%2B"), "UTF-8") }.getOrDefault(u)
        val file = decode(url.substringAfter("://").substringAfter('/'))
        val root = decode(base.substringAfter("://").substringAfter('/')).trimEnd('/') + "/"
        if (!file.startsWith(root)) return null
        return norm(file.removePrefix(root).substringBeforeLast('/', "")).takeIf { it.isNotEmpty() }
    }
}
