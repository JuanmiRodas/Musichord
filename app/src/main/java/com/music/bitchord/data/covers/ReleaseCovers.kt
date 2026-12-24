package com.music.bitchord.data.covers

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.library.LibraryCovers
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteArtworkStore
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.LibraryIndex
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the cover you picked for a release (an album, a single), for it alone: its
 * songs keep theirs. The picture itself is kept, on the phone and in pCloud
 * (`.bitchord-audio/release-covers/<sha>.jpg`), and `.bitchord-audio/release-covers.json` says
 * whose it is:
 *
 *     { "version": 1, "covers": { "rel:641e6291f88d": {
 *         "at": 1766446000000, "file": "release-covers/<sha>.jpg", "source": "https://…",
 *         "title": "flying", "refs": ["rel:641e6291f88d", "anime/tales-of|flying|single|2000",
 *         "folder:Tales of/…"] } } }
 *
 * A release is known by any of its [refs]: its id in the catalogue changes when the Mac makes
 * the catalogue again, its page, name, kind and year don't. An entry with no `file` is a cover
 * taken off, so another install takes it off too; of two copies of an entry the later wins.
 */
object ReleaseCovers {

    private const val TAG = "BitChord"
    private const val FILE = "release-covers.json"
    private const val IMAGES = "release-covers"
    private const val REMOTE_DIR = ".bitchord-audio"

    internal data class Pick(val at: Long, val file: String?, val source: String?, val title: String, val refs: Set<String>)

    private val picks = ConcurrentHashMap<String, Pick>()

    /** Every ref of a release → its entry in [picks]; also refs learned since ([urlOf]). */
    private val byRef = ConcurrentHashMap<String, String>()
    private val _version = MutableStateFlow(0)

    /** Bumped on every change, for screens to draw again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile private var dir: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("ReleaseCovers"))
    private val syncing = Mutex()

    fun init(context: Context) {
        if (dir != null) return
        dir = context.filesDir
        scope.launch {
            runCatching { File(context.filesDir, FILE).takeIf { it.isFile }?.readText()?.let(::parse) }.getOrNull()?.let(::merge)
            runCatching { sync() }.onFailure { TrackLog.w(TAG, "release covers: ${it.message}") }
        }
    }

    // ── Which release ──────────────────────────────────────────────────────

    /** What a release of the series page [page] ("anime/tales-of") is known by. */
    fun refs(page: String, id: String, title: String, titleJp: String?, type: String?, date: String?, folder: String? = null): List<String> {
        val rest = "|${type.orEmpty().lowercase()}|${date.orEmpty().take(4)}"
        return (listOf(id) + listOfNotNull(title, titleJp).map(LibraryIndex::key).filter { it.isNotEmpty() }.map { "$page|$it$rest" } +
            listOfNotNull(folder?.takeIf { it.isNotBlank() && it != "null" }?.let { "folder:" + LibraryCovers.norm(it) })).distinct()
    }

    /** What the release page [browseId] is known by, from its address alone. */
    fun idOf(browseId: String): String = browseId.substringAfter("#album/")

    /** The folder of [songs], when it is this release's own: all of them in it, and named after it. */
    fun folderRef(title: String, songs: List<Song>): String? {
        val folder = songs.map { LibraryCovers.folderOf(it.videoId) }.distinct().singleOrNull() ?: return null
        val name = LibraryIndex.key(title).takeIf { it.isNotEmpty() } ?: return null
        return "folder:$folder".takeIf { name in LibraryIndex.key(folder.substringAfterLast('/')) }
    }

    private fun find(refs: List<String>): Pair<String, Pick>? {
        val key = refs.firstNotNullOfOrNull { byRef[it] } ?: return null
        val pick = picks[key] ?: return null
        // The release under a new id: known by it from here on (its own page only has the id).
        refs.forEach { byRef.putIfAbsent(it, key) }
        return key to pick
    }

    // ── Its cover ──────────────────────────────────────────────────────────

    /** The cover picked for the release known by [refs]: the copy on the phone, else pCloud's. */
    fun urlOf(refs: List<String>): String? {
        if (picks.isEmpty()) return null
        val file = find(refs)?.second?.file ?: return null
        val local = dir?.let { File(it, file) }?.takeIf { it.isFile }
        return local?.let { Uri.fromFile(it).toString() } ?: remoteDir()?.let { it + file }
    }

    fun ofFolder(folder: String): String? = urlOf(listOf("folder:$folder"))

    /** Where the picked cover came from, to show it ticked in the picker. */
    fun sourceOf(refs: List<String>): String? = find(refs)?.second?.takeIf { it.file != null }?.source

    /** [song] with its release's [cover], shown only when it has no picture of its own. */
    fun inherit(song: Song, cover: String?): Song = when {
        cover == null || !song.thumbnailUrl.isNullOrBlank() -> song
        WebDavConfig.isWebDavId(song.videoId) -> song.copy(thumbnailUrl = RemoteArtworkStore.embeddedUrlFor(song.videoId, cover))
        else -> song.copy(thumbnailUrl = cover)
    }

    /** Keeps the picture at [url] as the release's cover. False when it couldn't be read. */
    suspend fun set(refs: List<String>, title: String, url: String): Boolean = withContext(Dispatchers.IO) {
        val root = dir ?: return@withContext false
        val image = CoverWriter.fetch(url) ?: return@withContext false
        val sha = MessageDigest.getInstance("SHA-1").digest(image.bytes).joinToString("") { "%02x".format(it) }.take(16)
        val file = "$IMAGES/$sha.jpg"
        val kept = File(root, file)
        if (!kept.isFile) {
            kept.parentFile?.mkdirs()
            val part = File(root, "$file.part")
            if (runCatching { part.writeBytes(image.bytes) }.isFailure || !part.renameTo(kept)) {
                part.delete()
                return@withContext false
            }
        }
        put(refs, title, file, url)
        TrackLog.d(TAG, "release covers: '$title' (${refs.first()}) has $sha from ${url.take(160)}")
        true
    }

    fun clear(refs: List<String>) {
        val title = find(refs)?.second?.title ?: return
        put(refs, title, null, null)
    }

    private fun put(refs: List<String>, title: String, file: String?, source: String?) {
        val had = find(refs)
        val key = had?.first ?: refs.first()
        merge(mapOf(key to Pick(System.currentTimeMillis(), file, source, title, refs.toSet() + had?.second?.refs.orEmpty())))
        save()
        scope.launch { runCatching { sync() }.onFailure { TrackLog.w(TAG, "release covers: ${it.message}") } }
    }

    // ── Kept ───────────────────────────────────────────────────────────────

    private fun merge(other: Map<String, Pick>) {
        val now = later(picks, other)
        picks.putAll(now)
        now.forEach { (key, p) -> p.refs.forEach { byRef[it] = key } }
        _version.value++
    }

    /** [a] and [b] together, the later of each entry. */
    internal fun later(a: Map<String, Pick>, b: Map<String, Pick>): Map<String, Pick> {
        val out = HashMap(a)
        b.forEach { (key, p) -> if ((out[key]?.at ?: -1L) < p.at) out[key] = p }
        return out
    }

    internal fun parse(text: String): Map<String, Pick> {
        val o = JSONObject(text).optJSONObject("covers") ?: return emptyMap()
        return o.keys().asSequence().mapNotNull { key ->
            val e = o.optJSONObject(key) ?: return@mapNotNull null
            val refs = e.optJSONArray("refs")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
            // A name only, never a path out of the covers' folder.
            val file = e.optString("file").takeIf { it.matches(IMAGE) }
            key to Pick(e.optLong("at"), file, e.optString("source").ifBlank { null }, e.optString("title"), refs.toSet() + key)
        }.toMap()
    }

    private val IMAGE = Regex("$IMAGES/[0-9a-f]+\\.jpg")

    internal fun text(all: Map<String, Pick>): String = JSONObject().put("version", 1).put(
        "covers",
        JSONObject().apply {
            all.toSortedMap().forEach { (key, p) ->
                put(key, JSONObject().put("at", p.at).put("title", p.title).put("refs", JSONArray(p.refs.toList())).apply {
                    p.file?.let { put("file", it) }
                    p.source?.let { put("source", it) }
                })
            }
        },
    ).toString()

    @Synchronized
    private fun save() {
        val root = dir ?: return
        val part = File(root, "$FILE.part")
        runCatching { part.writeText(text(picks)); part.renameTo(File(root, FILE)) }
    }

    /** pCloud's copy and the phone's made one; the pictures go up before the list that names them. */
    private suspend fun sync() = syncing.withLock {
        val base = remoteDir() ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        if (picks.isNotEmpty()) WebDavClient.ensureCollection(base, user, pass)
        // Not listed: nothing is known of pCloud's copy, so it isn't written over.
        val there = WebDavClient.listFiles(base, user, pass).getOrNull() ?: return@withLock
        val remote = if (there.none { it.displayName == FILE }) emptyMap() else {
            parse(WebDavClient.readText(base + FILE, user, pass, 4 * 1024 * 1024).getOrThrow())
        }
        if (later(picks, remote) != picks.toMap()) { merge(remote); save() }
        val all = picks.toMap()
        if (all == remote || all.isEmpty()) return@withLock
        WebDavClient.ensureCollection("$base$IMAGES/", user, pass)
        val images = WebDavClient.listFiles("$base$IMAGES/", user, pass).getOrThrow().mapTo(HashSet()) { "$IMAGES/${it.displayName}" }
        for (file in all.values.mapNotNull { it.file }.distinct() - images) {
            val kept = dir?.let { File(it, file) }?.takeIf { it.isFile } ?: continue
            kept.inputStream().use { WebDavClient.putFile(base + file, it, kept.length(), "image/jpeg", user, pass, overwrite = true) }.getOrThrow()
        }
        val bytes = text(all).toByteArray()
        WebDavClient.putFile(base + FILE, bytes.inputStream(), bytes.size.toLong(), "application/json", user, pass, overwrite = true).getOrThrow()
        TrackLog.d(TAG, "release covers: ${all.size} kept in pCloud")
    }

    private fun remoteDir(): String? {
        val base = AppSettings.webdavUrl.value
        if (!WebDavConfig.isConfigured(base)) return null
        return WebDavConfig.normalizeUrl(base).trimEnd('/') + "/$REMOTE_DIR/"
    }

    /** "series:anime/tales-of#album/rel:…" → ("anime", "tales-of", "rel:…"). */
    fun seriesAlbum(browseId: String): Triple<String, String, String>? {
        if (!SeriesCatalog.isPage(browseId) || "#album/" !in browseId) return null
        val (kind, page) = browseId.removePrefix(SeriesCatalog.PREFIX).substringBefore("#album/").split('/', limit = 2).takeIf { it.size == 2 } ?: return null
        return Triple(kind, page, idOf(browseId))
    }
}
