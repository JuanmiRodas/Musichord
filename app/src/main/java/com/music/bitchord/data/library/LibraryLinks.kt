package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/**
 * BitChord Audio: one reference per recording, the same wherever the song turns up — your
 * Liked Music (its YouTube id, or several when it was liked from two releases), the offline
 * download made from an old file, the old library's address, JioSaavn's copy, and the file in
 * the Mac's clean library (`Biblioteca`), on any album it appears on (an extended edition, a
 * best-of, an alias in `Openings/`).
 *
 * Read from `Biblioteca/.bitchord-library/song-links.json` (LIBRARY_LINK.md, «song-links»):
 *
 *     { "version": 1, "songs": [ { "id": "<BITCHORD_ID>", "f": "Artist/2026 - Album/01 - ….m4a",
 *        "s": 186.9, "k": 330, "t": "Title", "a": "Artist", "l": "Album",
 *        "also": ["Artist/Other album/….alias", …], "y": ["<YouTube id>", …], "o": ["<old id>", …] } ] }
 *
 * `id` is the file's BITCHORD_ID (`bc-…` for a file that has none yet). Every member id of an
 * entry is the same song: a heart on one is a heart on all (through [LocalLikes]' links, to
 * the liked YouTube id), a liked song plays from the library's file ([libraryFileFor], used by
 * the source map), and a download made from anything else is made again from the library's
 * file the next time the song plays ([com.music.bitchord.download.DownloadUpgrader]).
 *
 * Kept on the phone (`files/library_links.json`) and asked for again when the app opens and
 * every 30 minutes on Wi-Fi (every 6 hours on data). Only what is in the file is held: the
 * library itself is not listed.
 */
object LibraryLinks {

    private const val TAG = "BitChord"
    private const val PATH = ".bitchord-library/song-links.json"
    private const val CACHE = "library_links.json"
    private const val WIFI_EVERY_MS = 30L * 60 * 1000
    private const val METERED_EVERY_MS = 6L * 60 * 60 * 1000
    private const val MAX_BYTES = 4 * 1024 * 1024

    class Rec(
        /** The recording's stable reference: its BITCHORD_ID. */
        val id: String,
        /** Its file, relative to Biblioteca. */
        val file: String,
        val seconds: Double,
        val kbps: Int,
        val title: String,
        val artist: String,
        val album: String?,
        /** The other places in Biblioteca it is (aliases, other albums). */
        val also: List<String>,
        /** The YouTube Music songs that are this recording. */
        val ytm: List<String>,
        /** Its old ids on the phone: old library and Music/BitChord files, JioSaavn's copy. */
        val old: List<String>,
    )

    @Volatile private var recs: List<Rec> = emptyList()
    /** Every member id (normalised, see [key]) → its entry in [recs]. */
    @Volatile private var byKey: Map<String, Int> = emptyMap()
    @Volatile private var dir: File? = null
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _version = MutableStateFlow(0)
    /** Bumped each time the links are read anew. */
    val version: StateFlow<Int> = _version.asStateFlow()

    /** pCloud's "size|date" of the copy read last (this run). */
    @Volatile private var lastStamp: String? = null

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun init(context: Context) {
        if (dir != null) return
        dir = context.filesDir
        scope.launch {
            runCatching { File(context.filesDir, CACHE).takeIf { it.isFile }?.readText()?.let { read(it, "kept copy") } }
                .onFailure { TrackLog.w(TAG, "song links: the kept copy isn't readable: ${it.message}") }
            // The hearts follow Liked Music as it loads and changes.
            launch {
                // BitChord Audio: once Liked Music has settled (it loads in steps), not at each step.
                LikedMusicCache.likedIds.map { it.size }.distinctUntilChanged().debounce(3_000).collect { if (recs.isNotEmpty()) apply() }
            }
            while (true) {
                if (AppSettings.meteredConnection.value != null) runCatching { sync() }
                delay(10 * 60_000L)
            }
        }
    }

    /** Asks pCloud for the links again (at once when [force]; else every 30 min on Wi-Fi, 6 h on data). */
    suspend fun sync(force: Boolean = false) {
        val every = if (AppSettings.meteredConnection.value == false) WIFI_EVERY_MS else METERED_EVERY_MS
        if (!force && checkedAt != 0L && System.currentTimeMillis() - checkedAt < every) return
        lock.withLock {
            if (!force && checkedAt != 0L && System.currentTimeMillis() - checkedAt < every) return
            val url = SeriesCatalog.libraryUrl()?.let { it + SeriesCatalog.encodePath(PATH) } ?: return
            checkedAt = System.currentTimeMillis()
            // BitChord Audio: its folder listed first (a small request): the 3 MB file is read
            // only when pCloud's size or date for it changed since the copy kept here.
            val stamp = WebDavClient.listFiles(url.substringBeforeLast('/') + "/", AppSettings.webdavUsername.value, AppSettings.webdavPassword.value)
                .getOrNull()?.firstOrNull { it.displayName == PATH.substringAfterLast('/') }?.let { "${it.size}|${it.modified}" }
            val kept0 = dir?.let { File(it, CACHE) }
            if (!force && stamp != null && stamp == lastStamp && kept0?.isFile == true) return
            val text = WebDavClient.readText(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, MAX_BYTES)
                .onFailure { TrackLog.w(TAG, "song links: reading $url failed: ${it.javaClass.simpleName} ${it.message}") }
                .getOrNull()?.takeIf { it.isNotBlank() } ?: return
            val kept = dir?.let { File(it, CACHE) }
            if (kept != null && kept.isFile && kept.length() == text.toByteArray().size.toLong() && runCatching { kept.readText() == text }.getOrDefault(false)) {
                return
            }
            if (read(text, "pCloud")) runCatching { kept?.writeText(text) }
            lastStamp = stamp
        }
    }

    private fun read(text: String, from: String): Boolean {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: run {
            TrackLog.w(TAG, "song links ($from): not JSON (${text.length} chars)")
            return false
        }
        val arr = o.optJSONArray("songs") ?: return false
        val list = ArrayList<Rec>(arr.length())
        val keys = HashMap<String, Int>(arr.length() * 4)
        fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }
        var dropped = 0
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val file = s.optString("f").takeIf { it.isNotBlank() } ?: continue
            val artist = s.optString("a")
            // BitChord Audio: another place of the recording only when its path names the same
            // artist: a cover filed elsewhere (SARD UNDERGROUND's "マイ フレンド" listed under ZARD's
            // "My Friend") is another recording, and shared ZARD's heart — un-liking one took
            // the other's like away, liking one showed the cover as liked.
            val also = strings(s.optJSONArray("also")).filter { p -> artistInPath(artist, p).also { if (!it) dropped++ } }
            val rec = Rec(
                id = s.optString("id").ifBlank { file },
                file = file,
                seconds = s.optDouble("s", 0.0),
                kbps = s.optInt("k", 0),
                title = s.optString("t"),
                artist = artist,
                album = s.optString("l").takeIf { it.isNotBlank() },
                also = also,
                ytm = strings(s.optJSONArray("y")),
                old = strings(s.optJSONArray("o")),
            )
            val n = list.size
            list += rec
            fileKeyOf(rec.file)?.let { keys[it] = n }
            rec.also.forEach { p -> fileKeyOf(p)?.let { keys.putIfAbsent(it, n) } }
            rec.ytm.forEach { keys.putIfAbsent(it, n) }
            rec.old.forEach { keys.putIfAbsent(key(it), n) }
            keys.putIfAbsent("id:" + rec.id, n)
        }
        recs = list
        byKey = keys
        if (dropped > 0) TrackLog.d(TAG, "song links ($from): $dropped places by another artist left out of their recording")
        TrackLog.d(TAG, "song links ($from): ${list.size} recordings, ${keys.size} ids — ${list.count { it.ytm.isNotEmpty() }} with a YouTube song, ${list.count { it.also.isNotEmpty() }} on more than one album, ${list.count { it.old.isNotEmpty() }} with old addresses")
        apply()
        _version.value = _version.value + 1
        return true
    }

    /** A webdav id compared by its path as text: decoded, NFC, wherever its bytes came from. */
    private fun key(id: String): String {
        if (!WebDavConfig.isWebDavId(id)) return id
        val url = id.removePrefix("webdav:")
        val decoded = runCatching { java.net.URLDecoder.decode(url.replace("+", "%2B"), "UTF-8") }.getOrDefault(url)
        val path = decoded.substringAfter("://").substringAfter('/')
        return "w:" + Normalizer.normalize(path, Normalizer.Form.NFC)
    }

    private fun fileKeyOf(path: String): String? = "w:" + Normalizer.normalize("Biblioteca/" + path.trimStart('/'), Normalizer.Form.NFC)

    /** The library file's id for [path] (relative to Biblioteca), as the series pages build it. */
    fun fileIdOf(path: String): String? = SeriesCatalog.libraryFileUrl(path)?.let(WebDavConfig::idFor)

    /** The recording [id] (a YouTube id, a file's, JioSaavn's, an old address, or `id:<BITCHORD_ID>`) is. */
    fun recFor(id: String?): Rec? {
        if (id.isNullOrBlank()) return null
        val map = byKey
        if (map.isEmpty()) return null
        val i = map[id] ?: map[key(id)] ?: return null
        return recs.getOrNull(i)
    }

    /** The stable reference (BITCHORD_ID) of the song [videoId] is, when the links know it. */
    fun referenceOf(videoId: String?): String? = recFor(videoId)?.id

    /** Biblioteca's file for the song [videoId] is — unless you said they are two songs. */
    fun libraryFileFor(videoId: String?): String? {
        val rec = recFor(videoId) ?: return null
        val file = fileIdOf(rec.file) ?: return null
        if (videoId == file || NotSame.blocked(videoId, file)) return file.takeIf { videoId == it }
        return file
    }

    /** The song of Biblioteca's file [fileId] (or the file for any id of its recording). */
    fun songFor(fileId: String?): Song? {
        val rec = recFor(fileId) ?: return null
        val id = fileIdOf(rec.file) ?: return null
        val ext = rec.file.substringAfterLast('.', "").uppercase()
        return Song(
            videoId = id,
            title = rec.title.ifBlank { rec.file.substringAfterLast('/').substringBeforeLast('.') },
            artist = rec.artist,
            thumbnailUrl = null,
            durationText = rec.seconds.takeIf { it > 0 }?.let { formatSeconds(it) },
            albumName = rec.album,
            sourceQuality = if (rec.kbps > 0) "${if (ext == "M4A") "AAC" else ext} · ${rec.kbps} kbps" else null,
        )
    }

    /** The YouTube ids of the recording of [id] (the liked one first). */
    fun youTubeIdsOf(id: String?): List<String> {
        val rec = recFor(id) ?: return emptyList()
        val liked = LikedMusicCache.likedIds.value
        val likedSongs = LikedMusicCache.likedSongs.value.associateBy { it.videoId }
        // BitChord Audio: never a cover by another artist the links tied to the file.
        return rec.ytm.filterNot { otherArtist(rec, it, likedSongs) }.sortedBy { if (it in liked) 0 else 1 }
    }

    private fun formatSeconds(s: Double): String {
        val t = Math.round(s).toInt()
        return "%d:%02d".format(t / 60, t % 60)
    }

    /**
     * Every id of each recording linked to one id — the liked YouTube song when there is one —
     * so a heart, a download or a queue item of any of them is that song's. And likes made
     * here of old files that are gone move onto the library's file.
     */
    @Volatile private var appliedFor: String? = null

    private fun letters(s: String): String {
        val n = Normalizer.normalize(s, Normalizer.Form.NFD)
        return buildString { n.lowercase().forEach { if (it.isLetterOrDigit()) append(it) } }
    }

    /**
     * BitChord Audio: whether [path] names [artist] (or one of its names: the part before a
     * bracket, the part inside it, any one of several credited). Library paths always carry
     * the artist (its folder or "Title - Artist - …"); no artist given, nothing to tell.
     */
    internal fun artistInPath(artist: String, path: String): Boolean {
        if (artist.isBlank()) return true
        val p = letters(path)
        val names = HashSet<String>()
        names += artist
        names += artist.substringBefore('(').substringBefore('（')
        Regex("""[(（]([^)）]+)[)）]""").findAll(artist).forEach { names += it.groupValues[1] }
        artist.split(',', '&', '、', '/', '×').forEach { names += it.substringBefore('(').substringBefore('（') }
        return names.map(::letters).filter { it.length >= 2 }.any { it in p }
    }

    /** BitChord Audio: a liked YouTube song of [rec] credited to another artist (a cover), or not liked at all. */
    private fun otherArtist(rec: Rec, id: String, likedSongs: Map<String, Song>): Boolean {
        val song = likedSongs[id] ?: return false
        if (rec.artist.isBlank() || song.artist.isBlank()) return false
        return !com.music.bitchord.data.sources.OwnFileMatcher.sameArtist(rec.artist, song.artist) &&
            !artistInPath(song.artist, rec.artist) && !artistInPath(rec.artist, song.artist)
    }

    private fun apply() {
        val liked = LikedMusicCache.likedIds.value
        // BitChord Audio: worked out once for the same links and the same likes.
        val signature = "${System.identityHashCode(recs)}|${liked.size}|${LocalLikes.liked.value.size}"
        if (signature == appliedFor) return
        appliedFor = signature
        val pairs = HashMap<String, String>()
        var moved = 0
        var covers = 0
        val likedSongs = LikedMusicCache.likedSongs.value.associateBy { it.videoId }
        for (rec in recs) {
            val file = fileIdOf(rec.file) ?: continue
            // A like kept here (the song isn't on YouTube) of an old file: onto the library's file.
            if (rec.ytm.none { it in liked }) {
                for (old in rec.old) {
                    if (old != file && old in LocalLikes.liked.value) {
                        songFor(file)?.let { if (LocalLikes.moveLike(old, it, "the library's file")) moved++ }
                    }
                }
            }
            val local = LocalLikes.liked.value
            // BitChord Audio: a liked YouTube song by another artist (a cover tied to the file by
            // the links) is not this recording: it keeps its own heart.
            val ytm = rec.ytm.filterNot { otherArtist(rec, it, likedSongs).also { o -> if (o) covers++ } }
            val canonical = ytm.firstOrNull { it in liked }
                ?: file.takeIf { it in local }
                ?: rec.old.firstOrNull { it in local }
                ?: ytm.firstOrNull()
                ?: continue
            fun link(id: String) {
                if (id != canonical && !NotSame.blocked(id, canonical)) pairs[id] = canonical
            }
            link(file)
            rec.also.forEach { p -> fileIdOf(p)?.let(::link) }
            rec.old.forEach(::link)
            ytm.forEach(::link)
        }
        LocalLikes.aliasAll(pairs)
        if (covers > 0) TrackLog.d(TAG, "song links: $covers liked YouTube songs by another artist kept apart from the file they were tied to")
        TrackLog.d(TAG, "song links: ${pairs.size} ids share a heart with their recording's liked song${if (moved > 0) "; $moved like(s) moved onto the library's file" else ""}")
    }
}
