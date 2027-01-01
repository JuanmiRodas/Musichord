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
 * its card. A song shows the cover of the release it first came out on ([ofSong]), so one put right
 * here is seen at once; with none here, or no connection, the picture inside its file; its folder's
 * cover when it has none ([ownFirst]), or first of all for a concert's ([coverOfLive]).
 *
 * Only what the phone needs is kept: each release's folder → its cover image
 * (`covers/img/<hash>.jpg`), and each song → the cover of the release it first came out on, for
 * the folders that hold several releases: a few hundred KB. The 6 MB file is read entry by entry when pCloud
 * says it changed (its folder is listed first; every 6 hours on Wi-Fi, a day on data), never
 * held whole.
 */
object LibraryCovers {

    private const val TAG = "BitChord"
    private const val DIR = ".bitchord-library/covers/"
    private const val FILE = "covers.json"
    private const val KEPT = "library_covers.tsv"
    private const val KEPT_TRACKS = "library_track_covers.tsv"
    private const val KEPT_GATHERINGS = "library_gatherings.tsv"
    private const val WIFI_EVERY_MS = 6L * 60 * 60 * 1000
    private const val METERED_EVERY_MS = 24L * 60 * 60 * 1000

    /** Album folder (relative to Biblioteca, NFC, no trailing slash) → cover path (relative to covers/). */
    @Volatile private var byFolder: Map<String, String> = emptyMap()
    /** Song (its reference in the links) → the cover of its release. */
    @Volatile private var byTrack = TrackCovers(emptyMap())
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
                    val tracks = File(context.filesDir, KEPT_TRACKS)
                    if (tracks.isFile) {
                        val read = HashMap<Long, String>(32_768)
                        val covers = HashMap<String, String>()
                        tracks.forEachLine { line ->
                            val tab = line.indexOf('\t')
                            if (tab > 0) line.substring(0, tab).toLongOrNull()?.let { k -> read[k] = line.substring(tab + 1).let { covers.getOrPut(it) { it } } }
                        }
                        byTrack = TrackCovers(read)
                        // Without them (kept by an older version), the file is read again now.
                        val loose = File(context.filesDir, KEPT_GATHERINGS)
                        if (loose.isFile) {
                            val rows = loose.readLines().map { it.split('\t') }.filter { it.size == 4 }
                            Gatherings.set(rows.map { Gatherings.Found(it[0], it[1], it[2], it[3]) })
                            checkedAt = f.lastModified()
                        }
                    }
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
            val ofRelease = HashMap<String, String>(8192)
            val original = HashMap<Long, String>(32_768)
            val folders = HashMap<String, String>(8192)
            val titles = HashMap<String, String>(8192)
            val filed = HashMap<String, MutableList<Pair<String, String?>>>(8192)
            val ok = runCatching {
                readCovers(
                    tmp,
                    onRelease = { id, title, folder, inside, cover -> ofRelease[id] = cover; title?.let { titles[id] = it }; if (folder != null) map[folder] = cover; (folder ?: inside)?.let { folders[id] = it } },
                    onTrack = { id, release, picture -> original[TrackCovers.key(id)] = release; filed.getOrPut(release) { ArrayList(2) } += id to picture },
                )
            }.isSuccess
            tmp.delete()
            if (!ok || ofRelease.isEmpty()) {
                TrackLog.w(TAG, "library covers: $FILE had no readable releases")
                return
            }
            val tracks = HashMap<Long, String>(original.size * 2)
            original.forEach { (k, release) -> ofRelease[release]?.let { tracks[k] = it } }
            keep(File(d, KEPT_TRACKS), tracks)
            // Told by what the links say of each song: without them yet, found the next time.
            val linked = LibraryLinks.count() > 0
            if (linked) findGatherings(d, filed, folders, titles, ofRelease)
            keep(kept, map)
            byFolder = map
            byTrack = TrackCovers(tracks)
            lastStamp = stamp
            if (!linked) { lastStamp = null; checkedAt = 0L }
            _version.value++
            TrackLog.d(TAG, "library covers: ${map.size} folders and ${tracks.size} songs with a cover from the library")
        }
    }

    /** The folders of loose songs filed as one release ([Gatherings]): only those whose songs' pictures differ are looked at. */
    private fun findGatherings(dir: File, filed: Map<String, List<Pair<String, String?>>>, folders: Map<String, String>, titles: Map<String, String>, covers: Map<String, String>) {
        val found = filed.filter { (release, songs) ->
            release in folders && songs.size > 2 && songs.mapNotNull { it.second?.ifBlank { null } }.distinct().size != 1 && Gatherings.gathers(
                songs.map { (id, picture) -> LibraryLinks.recFor("id:$id").let { Gatherings.Track(it?.album, it?.artist, picture) } },
                named = titles[release]?.let { Gatherings.isNamed(folders.getValue(release), it) } ?: true,
            )
        }.keys
        val rows = found.mapNotNull { r -> covers[r]?.let { Gatherings.Found(r, folders.getValue(r), Gatherings.fileOf(it), titles[r].orEmpty().replace('\t', ' ')) } }
        Gatherings.set(rows)
        runCatching { File(dir, KEPT_GATHERINGS).writeText(rows.joinToString("") { "${it.release}\t${it.folder}\t${it.cover}\t${it.title}\n" }) }
        TrackLog.d(TAG, "library covers: ${rows.size} folders of loose songs filed as one release: ${rows.take(12).joinToString { it.folder }}")
    }

    private fun keep(file: File, rows: Map<*, String>) = runCatching {
        val out = File(file.path + ".tmp")
        out.bufferedWriter().use { w -> rows.forEach { (k, v) -> w.append(k.toString()).append('\t').append(v).append('\n') } }
        if (!out.renameTo(file)) { file.delete(); out.renameTo(file) }
    }

    /**
     * covers.json, an entry at a time: of `releases`, each one's id, title, folder (none when the folder
     * holds other releases too), the folder it is in then ("in") and cover's file; of `tracks`, each
     * song's id, its release's and the picture in its file.
     */
    private fun readCovers(file: File, onRelease: (String, String?, String?, String?, String) -> Unit, onTrack: (String, String, String?) -> Unit) {
        file.bufferedReader(Charsets.UTF_8, 64 * 1024).use { input ->
            val r = JsonReader(input)
            r.isLenient = true
            r.beginObject()
            while (r.hasNext()) {
                val part = r.nextName()
                if (part != "releases" && part != "tracks" || r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                r.beginObject()
                while (r.hasNext()) {
                    val id = r.nextName()
                    if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                    if (part == "tracks") {
                        r.beginObject()
                        var original: String? = null
                        var picture: String? = null
                        while (r.hasNext()) {
                            val name = r.nextName()
                            if (r.peek() != JsonToken.STRING) r.skipValue()
                            else when (name) {
                                "original" -> original = r.nextString()
                                "embeddedSha" -> picture = r.nextString()
                                else -> r.skipValue()
                            }
                        }
                        r.endObject()
                        original?.let { onTrack(id, it, picture) }
                        continue
                    }
                    var folder: String? = null
                    var inside: String? = null
                    var title: String? = null
                    var cover: String? = null
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "folder" -> folder = if (r.peek() == JsonToken.STRING) r.nextString() else { r.skipValue(); null }
                            "title" -> title = if (r.peek() == JsonToken.STRING) r.nextString() else { r.skipValue(); null }
                            "in" -> inside = if (r.peek() == JsonToken.STRING) r.nextString() else { r.skipValue(); null }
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
                    if (!cover.isNullOrBlank()) onRelease(id, title, f?.takeIf { it.isNotEmpty() }, inside?.let(::norm)?.takeIf { it.isNotEmpty() }, cover!!)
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
        // A folder of loose songs' cover, saved with the song before it was known for one: never the song's.
        if (WebDavConfig.isWebDavId(song.videoId) && Gatherings.isCover(given, WebDavConfig.pathKey(song.videoId))) return RemoteArtworkStore.embeddedUrlFor(song.videoId)
        if (!isCover(given) || !WebDavConfig.isWebDavId(song.videoId) || given != coverFor(song.videoId)) return given
        return RemoteArtworkStore.embeddedUrlFor(song.videoId, given)
    }

    /**
     * The library's cover for the song [id] (a pCloud file of Biblioteca): its album folder's
     * (or, for a "Disc 2" folder, the album's above it). In a folder of several releases, the cover
     * of the one the song is from. Null when the library has none.
     */
    fun coverFor(id: String?): String? {
        var folder = folderOf(id) ?: return null
        val base = SeriesCatalog.libraryUrl() ?: return null
        // BitChord Audio: the cover you picked for the album comes first.
        ReleaseCovers.ofFolder(folder)?.let { return it }
        val cover = byFolder[folder]?.takeUnless { Gatherings.isFolder(folder) } ?: run {
            if (DISC.matches(folder.substringAfterLast('/'))) {
                folder = folder.substringBeforeLast('/', "")
                ReleaseCovers.ofFolder(folder)?.let { return it }
                byFolder[folder]
            } else null
        } ?: coverOfTrack(id) ?: return null
        return base + SeriesCatalog.encodePath(DIR + cover)
    }

    /** The library's cover of the song [id] itself: its first release's, or its concert's. Null when it has none. */
    fun ofSong(id: String?): String? = coverOfLive(id) ?: run {
        if (folderOf(id) == null) return null
        val base = SeriesCatalog.libraryUrl() ?: return null
        coverOfTrack(id)?.let { base + SeriesCatalog.encodePath(DIR + it) }
    }

    /** The cover of a release of YouTube Music's the song [id] is on, for a file with no picture of its own or of the library's. */
    fun ofReleases(id: String): String? = LibraryLinks.youTubeIdsOf(id).firstNotNullOfOrNull { y ->
        Releases.cached(y)?.releases
            ?.sortedBy { Releases.officialRank(it.id, it.title) }
            ?.firstNotNullOfOrNull { r -> r.thumbnail?.takeIf { it.isNotBlank() && !Gatherings.isPage(r.id) && !Gatherings.isCover(it) } }
    }

    private fun coverOfTrack(id: String?): String? {
        if (id == null || byTrack.isEmpty) return null
        val file = if (WebDavConfig.isWebDavId(id)) id else WebDavConfig.idFor(id)
        return LibraryLinks.referenceOf(file)?.let(byTrack::of)?.takeUnless { Gatherings.isCover(it, WebDavConfig.pathKey(file)) }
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
