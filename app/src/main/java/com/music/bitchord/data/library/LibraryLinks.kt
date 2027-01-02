package com.music.bitchord.data.library

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.music.bitchord.data.StreamJson
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.VersionTimeMap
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
 * `f` can also be `OnlineOnly/…`, from the top of pCloud: a song the library has only aliases of
 * (`also`), for an alias itself can't be played.
 *
 * `id` is the file's BITCHORD_ID (`bc-…` for a file that has none yet). Every member id of an
 * entry is the same song: a heart on one is a heart on all (through [LocalLikes]' links, to
 * the liked YouTube id), a liked song plays from the library's file ([libraryFileFor], used by
 * the source map), and a download made from anything else is made again from the library's
 * file the next time the song plays ([com.music.bitchord.download.DownloadUpgrader]).
 *
 * Kept on the phone in a database (`song_links.db`, indexed by every id) and fetched again only
 * when pCloud's copy changed (checked every 30 minutes on Wi-Fi, every 6 hours on data).
 * Nothing is held in memory: each song's record is looked up when it is asked for.
 */
object LibraryLinks {

    private const val TAG = "BitChord"
    private const val PATH = ".bitchord-library/song-links.json"
    private const val CACHE = "library_links.json"
    private const val WIFI_EVERY_MS = 30L * 60 * 1000
    private const val METERED_EVERY_MS = 6L * 60 * 60 * 1000
    /** On mobile data the copy kept does for this long; then the file is fetched anyway. */
    private const val WITHOUT_WIFI_MS = 3L * 24 * 60 * 60 * 1000
    /** When the copy kept was last known to be pCloud's. */
    private const val MATCHED = "matched_at"
    private const val DB = "song_links.db"
    private const val DB_VERSION = 1
    private const val PREFS = "bitchord_song_links"
    /** With another name each time the database keeps something more of the file, so it is read again once. */
    private const val STAMP = "stamp_blk"
    private const val BLOCKED = "blk:"

    class Rec(
        /** The recording's stable reference: its BITCHORD_ID. */
        val id: String,
        /** Its file, relative to Biblioteca. */
        val file: String,
        val seconds: Double,
        val kbps: Int,
        val title: String,
        val artist: String,
        /** The release it is on; null when the links don't say (the file's tag does), "" when it was never on one. */
        val album: String?,
        /** The other places in Biblioteca it is (aliases, other albums). */
        val also: List<String>,
        /** The YouTube Music songs that are this recording. */
        val ytm: List<String>,
        /** Its old ids on the phone: old library and Music/BitChord files, JioSaavn's copy. */
        val old: List<String>,
        /**
         * Those of [ytm] compared with the file by ear ("v" in the file): the same recording
         * whatever the names, album or length say.
         */
        val sure: List<String> = emptyList(),
        /** Those YouTube Music doesn't play in this country ("blk"): linked and liked as any other, never asked for their sound. */
        val blocked: List<String> = emptyList(),
        /** The music video YouTube Music pairs with the song ("mv"), and how the two line up ("mvt"). */
        val video: String? = null,
        val videoMap: VersionTimeMap? = null,
        /** Which of [ytm] the times of [videoMap] are of ("mvy"); null, not said. */
        val videoMapOf: String? = null,
        /** YouTube Music was asked for that pair: with no [video], it has none ("mv": null). */
        val videoAsked: Boolean = false,
        /** Who the release is by ("aa"), as against who sings this song: [VARIOUS] for a compilation; null, not known. */
        val albumArtist: String? = null,
    )

    /** What "aa" says of a compilation. */
    const val VARIOUS = "Varios Artistas"

    @Volatile private var dir: File? = null
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("LibraryLinks"))

    private val _version = MutableStateFlow(0)
    /** Bumped each time the links are written anew (a new song-links.json from the Mac). */
    val version: StateFlow<Int> = _version.asStateFlow()

    /**
     * BitChord Audio: the links live in a database on the phone (song_links.db), one row per
     * recording and one indexed row per id it is known by — not in memory. Nothing is read
     * when the app opens: when a song plays (or a heart, a download, a row asks), only that
     * song's record is looked up, with its file and every album and compilation it is on.
     */
    @Volatile private var helper: Helper? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE recs (n INTEGER PRIMARY KEY, json TEXT NOT NULL)")
            db.execSQL("CREATE TABLE keys (k TEXT PRIMARY KEY, n INTEGER NOT NULL) WITHOUT ROWID")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS recs")
            db.execSQL("DROP TABLE IF EXISTS keys")
            onCreate(db)
        }
    }

    private fun db(): SQLiteDatabase? = runCatching { helper?.writableDatabase }.getOrNull()

    /** Recordings in the database (0 before the first song-links.json is written). */
    fun count(): Int = runCatching {
        db()?.rawQuery("SELECT COUNT(*) FROM recs", null)?.use { if (it.moveToFirst()) it.getInt(0) else 0 } ?: 0
    }.getOrDefault(0)

    /** Records looked up lately (and ids known to have none), so a row asked for twice costs nothing. */
    private val NONE = Rec("", "", 0.0, 0, "", "", null, emptyList(), emptyList(), emptyList())
    private val cache = object : android.util.LruCache<String, Rec>(1200) {}

    /** BitChord Audio: cached recording lookups (for the memory census). */
    fun cacheSize(): Int = cache.size()

    /** BitChord Audio: evicts cached recording lookups under memory pressure. */
    fun clearCache() {
        cache.evictAll()
        verdicts.clear()
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun init(context: Context) {
        if (dir != null) return
        dir = context.filesDir
        helper = Helper(context.applicationContext)
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        NotSame.kinOf = ::kinOf
        scope.launch {
            runCatching { NotSame.widenAgain() }
            // BitChord Audio: once, the copy older versions kept as one JSON file moves into the
            // database (read item by item), and the file goes.
            val kept = File(context.filesDir, CACHE)
            if (kept.isFile) {
                if (count() == 0) runCatching { write(kept, "kept copy") }
                    .onFailure { TrackLog.w(TAG, "song links: the kept copy isn't readable: ${it.message}") }
                kept.delete()
            }
            // The hearts follow Liked Music as it loads and changes.
            launch {
                // BitChord Audio: once Liked Music has settled (it loads in steps), not at each step.
                LikedMusicCache.likedIds.debounce(3_000).collect { runCatching { apply() } }
            }
            // BitChord Audio: re-apply aliases whenever the user unlinks a pair or cloud backup restores NotSame.
            launch {
                var first = true
                NotSame.version.collect {
                    if (first) first = false else runCatching { apply() }
                }
            }
            while (true) {
                if (AppSettings.meteredConnection.value != null) runCatching { sync() }
                delay(10 * 60_000L)
            }
        }
    }

    /**
     * BitChord Audio: whether pCloud is asked now: every 30 min on Wi-Fi. On mobile data the file, some
     * 10 MB each time the Mac changes it, waits for Wi-Fi: only with no copy here, or after three days
     * without Wi-Fi ([matchedAt]), and then every 6 h until it is here.
     */
    internal fun asksNow(wifi: Boolean, now: Long, checkedAt: Long, matchedAt: Long, kept: Boolean): Boolean {
        if (checkedAt != 0L && now - checkedAt < (if (wifi) WIFI_EVERY_MS else METERED_EVERY_MS)) return false
        return wifi || !kept || now - matchedAt >= WITHOUT_WIFI_MS
    }

    private fun asksNow(): Boolean {
        val now = System.currentTimeMillis()
        val p = prefs
        // Kept by a version that didn't note it: the three days count from here.
        if (p != null && !p.contains(MATCHED)) p.edit().putLong(MATCHED, now).apply()
        return asksNow(AppSettings.meteredConnection.value == false, now, checkedAt, p?.getLong(MATCHED, now) ?: now, count() > 0)
    }

    /** Asks pCloud for the links again (at once when [force]; else when [asksNow]). */
    suspend fun sync(force: Boolean = false) {
        if (!force && !asksNow()) return
        lock.withLock {
            if (!force && !asksNow()) return
            val url = SeriesCatalog.libraryUrl()?.let { it + SeriesCatalog.encodePath(PATH) } ?: return
            checkedAt = System.currentTimeMillis()
            // BitChord Audio: its folder listed first (a small request): the file is fetched
            // only when pCloud's size or date for it changed since the one written here.
            val stamp = WebDavClient.listFiles(url.substringBeforeLast('/') + "/", AppSettings.webdavUsername.value, AppSettings.webdavPassword.value)
                .getOrNull()?.firstOrNull { it.displayName == PATH.substringAfterLast('/') }?.let { "${it.size}|${it.modified}" }
            if (!force && stamp != null && stamp == prefs?.getString(STAMP, null) && count() > 0) {
                prefs?.edit()?.putLong(MATCHED, checkedAt)?.apply()
                return
            }
            val tmp = File(dir ?: return, "$CACHE.download")
            try {
                WebDavClient.download(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, tmp)
                    .onFailure { TrackLog.w(TAG, "song links: reading $url failed: ${it.javaClass.simpleName} ${it.message}") }
                    .getOrNull()?.takeIf { it > 0 } ?: return
                if (write(tmp, "pCloud")) prefs?.edit()?.putString(STAMP, stamp)?.putLong(MATCHED, checkedAt)?.apply()
            } finally {
                tmp.delete()
            }
        }
    }

    /** BitChord Audio: [file] (song-links.json) written into the database, one recording at a time. */
    private fun write(file: File, from: String): Boolean {
        val db = db() ?: return false
        var n = 0
        var keys = 0
        var withYt = 0
        var multi = 0
        var withOld = 0
        var dropped = 0
        var blocked = 0
        var withVideo = 0
        db.beginTransaction()
        val ok = try {
            db.execSQL("DELETE FROM recs")
            db.execSQL("DELETE FROM keys")
            val insRec = db.compileStatement("INSERT INTO recs (n, json) VALUES (?, ?)")
            val keyOver = db.compileStatement("INSERT OR REPLACE INTO keys (k, n) VALUES (?, ?)")
            val keyNew = db.compileStatement("INSERT OR IGNORE INTO keys (k, n) VALUES (?, ?)")
            fun put(st: android.database.sqlite.SQLiteStatement, k: String, i: Int) {
                st.bindString(1, k); st.bindLong(2, i.toLong()); st.executeInsert(); st.clearBindings(); keys++
            }
            val read = StreamJson.readArrayItems(file, "songs") { s ->
                val f = s.optString("f").takeIf { it.isNotBlank() } ?: return@readArrayItems
                val artist = s.optString("a")
                // BitChord Audio: another place of the recording only when its path names the same
                // artist: a cover filed elsewhere (SARD UNDERGROUND's "マイ フレンド" listed under ZARD's
                // "My Friend") is another recording, and shared ZARD's heart — un-liking one took
                // the other's like away, liking one showed the cover as liked.
                val also = strings(s.optJSONArray("also")).filter { p -> artistInPath(artist, p).also { if (!it) dropped++ } }
                s.put("also", JSONArray(also))
                val rec = recOf(s) ?: return@readArrayItems
                val i = n++
                insRec.bindLong(1, i.toLong()); insRec.bindString(2, s.toString()); insRec.executeInsert(); insRec.clearBindings()
                fileKeyOf(rec.file)?.let { put(keyOver, it, i) }
                rec.also.forEach { p -> fileKeyOf(p)?.let { put(keyNew, it, i) } }
                rec.ytm.forEach { put(keyNew, it, i) }
                rec.blocked.forEach { put(keyNew, it, i); put(keyNew, BLOCKED + it, i) }
                blocked += rec.blocked.size
                rec.old.forEach { put(keyNew, key(it), i) }
                put(keyNew, "id:" + rec.id, i)
                if (rec.ytm.isNotEmpty()) withYt++
                if (rec.video != null) withVideo++
                if (rec.also.isNotEmpty()) multi++
                if (rec.old.isNotEmpty()) withOld++
            }
            if (read && n > 0) { db.setTransactionSuccessful(); true } else false
        } finally {
            db.endTransaction()
        }
        if (!ok) {
            TrackLog.w(TAG, "song links ($from): not readable (${file.length()} bytes)")
            return false
        }
        cache.evictAll()
        blockedKnown.evictAll()
        appliedFor = null
        // What you set apart, for the copies these links know now.
        runCatching { NotSame.widenAgain() }
        if (dropped > 0) TrackLog.d(TAG, "song links ($from): $dropped places by another artist left out of their recording")
        TrackLog.d(TAG, "song links ($from): $n recordings, $keys ids — $withYt with a YouTube song, $withVideo with its music video, $multi on more than one album, $withOld with old addresses, $blocked YouTube songs not played here (kept in the database, looked up per song)")
        _version.value = _version.value + 1
        runCatching { apply() }
        return true
    }

    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }

    private fun recOf(s: JSONObject): Rec? {
        val file = s.optString("f").takeIf { it.isNotBlank() } ?: return null
        return Rec(
            id = s.optString("id").ifBlank { file },
            file = file,
            seconds = s.optDouble("s", 0.0),
            kbps = s.optInt("k", 0),
            title = s.optString("t"),
            artist = s.optString("a"),
            // BitChord Audio: "Inuyasha Openings" is a folder's name, not an album's.
            // An "l" that is there and empty: a song never released on an album (a TV dub).
            album = if (!s.has("l") || s.isNull("l")) null else s.optString("l").trim().let { if (LibraryNames.isRoleAlbum(it, file)) LibraryNames.releaseOf(file, it) else it },
            also = strings(s.optJSONArray("also")),
            ytm = strings(s.optJSONArray("y")),
            old = strings(s.optJSONArray("o")),
            sure = strings(s.optJSONArray("v")),
            blocked = strings(s.optJSONArray("blk")),
            video = if (s.isNull("mv")) null else s.optString("mv").takeIf { it.isNotBlank() },
            videoMap = com.music.bitchord.data.video.SongVideos.mapOf(s.optJSONArray("mvt")),
            videoMapOf = s.optString("mvy").takeIf { it.isNotBlank() },
            videoAsked = s.has("mv"),
            albumArtist = if (s.isNull("aa")) null else s.optString("aa").trim().ifEmpty { null },
        )
    }

    /** The record stored under the id key [k], straight from the database. */
    private fun lookup(k: String): Rec? = runCatching {
        db()?.rawQuery("SELECT r.json FROM keys k JOIN recs r ON r.n = k.n WHERE k.k = ? LIMIT 1", arrayOf(k))
            ?.use { c -> if (c.moveToFirst()) recOf(JSONObject(c.getString(0))) else null }
    }.getOrNull()

    private val blockedKnown = object : android.util.LruCache<String, Boolean>(4000) {}

    /** BitChord Audio: whether the links say YouTube Music doesn't play [videoId] in this country. */
    fun isBlocked(videoId: String?): Boolean {
        if (videoId.isNullOrBlank() || helper == null) return false
        blockedKnown.get(videoId)?.let { return it }
        val blocked = runCatching {
            db()?.rawQuery("SELECT 1 FROM keys WHERE k = ? LIMIT 1", arrayOf(BLOCKED + videoId))?.use { it.moveToFirst() }
        }.getOrNull() ?: return false
        blockedKnown.put(videoId, blocked)
        return blocked
    }

    /** A webdav id compared by its path as text: decoded, NFC, wherever its bytes came from. */
    private fun key(id: String): String = WebDavConfig.pathKey(id)

    private fun fileKeyOf(path: String): String? = fileKey(path, LibraryRoot.name)

    /** The [path] of the links as [WebDavConfig.pathKey] gives it: in [library], or from the top of pCloud when it is OnlineOnly's. */
    internal fun fileKey(path: String, library: String): String {
        val p = path.trimStart('/')
        return "w:" + Normalizer.normalize(if (isOnline(p)) p else "$library/$p", Normalizer.Form.NFC)
    }

    /**
     * BitChord Audio: [path] is a file of OnlineOnly, the folder beside Biblioteca whose songs the
     * library has only as aliases: `f` is then the real file and `also` its aliases, which can't
     * be played.
     */
    internal fun isOnline(path: String): Boolean = path.trimStart('/').startsWith(ArtistFolders.ONLINE + "/")

    /** Every folder of Biblioteca with a file or an alias the links know (the only trace of a folder of nothing but aliases). */
    internal fun folders(): Set<String> {
        val top = "w:" + LibraryRoot.name + "/"
        val out = HashSet<String>()
        runCatching {
            db()?.rawQuery("SELECT k FROM keys WHERE k >= ? AND k < ?", arrayOf(top, top.dropLast(1) + "0"))
                ?.use { c -> while (c.moveToNext()) out += c.getString(0).removePrefix(top).substringBeforeLast('/', "") }
        }
        return out
    }

    /** The library file's id for [path] (relative to Biblioteca), as the series pages build it. */
    fun fileIdOf(path: String): String? =
        (if (isOnline(path)) SeriesCatalog.anyUrl(path) else SeriesCatalog.libraryFileUrl(path))?.let(WebDavConfig::idFor)

    /** The recording [id] (a YouTube id, a file's, JioSaavn's, an old address, or `id:<BITCHORD_ID>`) is. */
    fun recFor(id: String?): Rec? {
        if (id.isNullOrBlank() || helper == null) return null
        cache.get(id)?.let { return it.takeIf { r -> r !== NONE } }
        val k = key(id)
        val rec = lookup(id) ?: if (k != id) lookup(k) else null
        cache.put(id, rec ?: NONE)
        return rec
    }

    /** BitChord Audio: lookup without filling [cache], used by bulk startup passes like [applyTo]. */
    private fun recForUncached(id: String): Rec? {
        if (id.isBlank() || helper == null) return null
        cache.get(id)?.let { return it.takeIf { r -> r !== NONE } }
        val k = key(id)
        return lookup(id) ?: if (k != id) lookup(k) else null
    }

    /**
     * BitChord Audio: batch lookup for bulk passes ([applyTo], [com.music.bitchord.download.DownloadedCopies]).
     * Queries SQLite in chunks of 400 keys, parses each unique recording row once, and leaves [cache] untouched.
     */
    internal fun recsForBatch(ids: Collection<String>): Map<String, Rec> {
        if (ids.isEmpty() || helper == null) return emptyMap()
        val result = HashMap<String, Rec>()
        val missing = ArrayList<String>()
        for (id in ids) {
            if (id.isBlank()) continue
            val cached = cache.get(id)
            if (cached != null) {
                if (cached !== NONE) result[id] = cached
            } else {
                missing += id
            }
        }
        if (missing.isEmpty()) return result
        val database = db() ?: return result
        val keyMap = HashMap<String, String>(missing.size * 2)
        val queryKeys = LinkedHashSet<String>(missing.size * 2)
        for (id in missing) {
            queryKeys += id
            val k = key(id)
            if (k != id) {
                keyMap[id] = k
                queryKeys += k
            }
        }
        val byKey = HashMap<String, Rec>(queryKeys.size)
        val parsedByN = HashMap<Long, Rec>()
        runCatching {
            val allKeys = queryKeys.toList()
            for (chunk in allKeys.chunked(400)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val sql = "SELECT k.k, r.n, r.json FROM keys k JOIN recs r ON r.n = k.n WHERE k.k IN ($placeholders)"
                database.rawQuery(sql, chunk.toTypedArray()).use { c ->
                    while (c.moveToNext()) {
                        val k = c.getString(0)
                        val n = c.getLong(1)
                        val rec = parsedByN[n] ?: recOf(JSONObject(c.getString(2)))?.also { parsedByN[n] = it } ?: continue
                        byKey[k] = rec
                    }
                }
            }
        }
        for (id in missing) {
            val rec = byKey[id] ?: keyMap[id]?.let(byKey::get)
            if (rec != null) result[id] = rec
        }
        return result
    }

    /**
     * BitChord Audio: every place in Biblioteca the recording of [id] is — its file first, then
     * each other album and compilation it is on — as library file ids. Empty when the links
     * don't know the song.
     */
    fun placesOf(id: String?): List<String> {
        val rec = recFor(id) ?: return emptyList()
        return (listOf(rec.file) + rec.also).mapNotNull(::fileIdOf).distinct()
    }

    /**
     * BitChord Audio: the id a heart on [id] belongs to — the liked YouTube song of its
     * recording, else the song liked here — worked out for this one song from its record
     * (see [apply], which does it ahead for liked songs). Null when it is [id] itself.
     */
    fun canonicalOf(id: String?, song: Song? = null): String? {
        if (id == null) return null
        val rec = recFor(id) ?: return null
        val likedSongs = likedById()
        // A cover or another version/re-recording tied into song-links never borrows the original's heart.
        if (otherRecording(rec, id, likedSongs, song)) return null
        val c = canonical(rec, LikedMusicCache.likedIds.value, LocalLikes.liked.value.keys, likedSongs) ?: return null
        return c.takeIf { it != id && !NotSame.blocked(id, it) }
    }

    /** Every id of the recording of [id] (its files, old addresses, YouTube songs), or none. */
    fun membersOf(id: String?, song: Song? = null): Set<String> {
        if (id == null) return emptySet()
        val rec = recFor(id) ?: return emptySet()
        val liked = likedById()
        if (otherRecording(rec, id, liked, song)) return emptySet()
        val out = LinkedHashSet<String>()
        fileIdOf(rec.file)?.let(out::add)
        rec.also.forEach { p -> fileIdOf(p)?.let(out::add) }
        out.addAll(rec.old)
        rec.ytm.filterNot { otherRecording(rec, it, liked) }.forEach(out::add)
        return out.filterTo(LinkedHashSet()) { it == id || !NotSame.blocked(id, it) }
    }

    /** Every id of the recording of [id], for [NotSame]: whatever was set apart from it stays out there. */
    private fun kinOf(id: String): NotSame.Kin? {
        val rec = recFor(id) ?: return null
        val liked = likedById()
        val files = (listOf(rec.file) + rec.also).mapNotNull(::fileIdOf) + rec.old
        val songs = rec.ytm.filterNot { otherRecording(rec, it, liked) }
        // Tied to it by the links and clearly another recording: it answers for itself only.
        if (id in rec.ytm && id !in songs) return null
        return NotSame.Kin(rec.id, (files + songs).toSet(), isFile = !LocalLikes.isYouTubeId(id))
    }

    private fun likedById(): Map<String, Song> = LikedMusicCache.byId()

    /** Whether [id] is one of the Mac's references to a recording (its BITCHORD_ID), not a copy of it. */
    fun isReference(id: String): Boolean = REFERENCE.matches(id)
    private val REFERENCE = Regex("(?:bc-)?[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    /** The stable reference (BITCHORD_ID) of the song [videoId] is, when the links know it. */
    fun referenceOf(videoId: String?): String? = recFor(videoId)?.id

    /** Biblioteca's file for the song [videoId] is — unless you said they are two songs. */
    fun libraryFileFor(videoId: String?, song: Song? = null): String? {
        // BitChord Audio: else the Mac's release mapping (a compilation's copy, any release).
        val rec = recFor(videoId) ?: return Releases.fileIdFor(videoId, song)
            ?.takeIf { videoId == it || !NotSame.blocked(videoId, it) }
        if (videoId != null && otherRecording(rec, videoId, likedById(), song)) return null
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
            albumName = rec.album?.takeIf { it.isNotEmpty() },
            sourceQuality = if (rec.kbps > 0) "${if (ext == "M4A") "AAC" else ext} · ${rec.kbps} kbps" else null,
        )
    }

    /**
     * BitChord Audio: the recording [song] is, for its music video ([Rec.video]) — by its own id or
     * that of the song it plays in place of. Null when the links don't know it, or it is another.
     */
    fun videoRecOf(song: Song, originId: String?): Rec? =
        listOfNotNull(song.videoId, originId).distinct().firstNotNullOfOrNull { id ->
            recFor(id)?.takeUnless { otherRecording(it, id, likedById(), song) }
        }

    /** The YouTube ids of the recording of [id] (the liked one first). */
    fun youTubeIdsOf(id: String?): List<String> {
        if (id == null) return emptyList()
        val rec = recFor(id) ?: return emptyList()
        val liked = LikedMusicCache.likedIds.value
        val likedSongs = likedById()
        if (otherRecording(rec, id, likedSongs)) return emptyList()
        // BitChord Audio: never a cover or another version the links tied to the file.
        return rec.ytm.filterNot { otherRecording(rec, it, likedSongs) || NotSame.blocked(id, it) }
            .sortedBy { if (it in liked) 0 else 1 }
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

    /** Re-runs [apply] after a manual unlink so stale aliases vanish from [LocalLikes]. */
    fun reapply() {
        appliedFor = null
        scope.launch { runCatching { apply() } }
    }

    private fun letters(s: String): String {
        val n = Normalizer.normalize(s, Normalizer.Form.NFD)
        return buildString { n.lowercase().forEach { if (it.isLetterOrDigit()) append(it) } }
    }

    private fun nameWords(s: String): Set<String> = s.split(' ', '.').map(::letters).filter { it.isNotEmpty() }.toSet()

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
        if (names.map(::letters).filter { it.length >= 2 }.any { it in p }) return true
        // Surname first or last: "Suga Shikao" is in the folder "Shikao Suga".
        val credits = path.split('/', '(', ')', '（', '）').flatMap { it.split(" - ") }.map(::nameWords)
        return names.map(::nameWords).any { it.size == 2 && it in credits }
    }

    /** Whether [songArtist] names a different artist than [recArtist] (a cover). */
    internal fun isOtherArtist(recArtist: String, songArtist: String?): Boolean {
        if (recArtist.isBlank() || songArtist.isNullOrBlank()) return false
        return !com.music.bitchord.data.sources.OwnFileMatcher.sameArtist(recArtist, songArtist) &&
            !artistInPath(songArtist, recArtist) && !artistInPath(recArtist, songArtist)
    }

    /**
     * Whether [song] is clearly another recording than [rec]: another artist (cover), another
     * version kind (e.g. anniversary re-recording, live, acoustic, remix), or a non-video track
     * whose length differs by more than 4.5 seconds.
     */
    internal fun isOtherRecording(rec: Rec, song: Song?): Boolean {
        if (song == null) return false
        // BitChord Audio: the recording's own file is that recording, under whatever release it is listed.
        if (isFileOf(rec, song.videoId) || song.videoId in rec.sure) return false
        return com.music.bitchord.data.sources.RecordingIdentity.conflicts(rec.title, rec.artist, rec.album, rec.seconds, asRecorded(rec, song), folder = folderOf(rec))
    }

    /** BitChord Audio: the library folder the recording is in: its artist, or a series, a game… */
    internal fun folderOf(rec: Rec): String? = folderOf(rec.file)

    internal fun folderOf(file: String): String? =
        file.trimStart('/').removePrefix(ArtistFolders.ONLINE + "/").substringBefore('/', "").ifBlank { null }

    /** Whether [a] and [b] are one recording by ear: a YouTube song and the file it was compared with, or two of those. */
    internal fun surelySame(a: String, b: String): Boolean {
        val rec = recFor(a)?.takeIf { it.sure.isNotEmpty() } ?: return false
        fun of(id: String) = id in rec.sure || isFileOf(rec, id)
        return of(a) && of(b)
    }

    /**
     * What the Mac calls the files it links: artist and album by the file's path
     * ([WebDavConfig.pathKey]). They go before a file's own tags, which can have a series or an
     * uploader as the artist and an album nobody released. An album "" is none at all; null, not said.
     */
    internal fun fileNames(): Map<String, Pair<String, String?>> = runCatching {
        val out = HashMap<String, Pair<String, String?>>()
        db()?.rawQuery("SELECT json FROM recs", null)?.use { c ->
            while (c.moveToNext()) {
                val o = JSONObject(c.getString(0))
                val rec = recOf(o) ?: continue
                // One with a series' openings for an album gets the album its folder's files have.
                val album = rec.album.takeUnless { LibraryNames.isRoleAlbum(o.optString("l"), rec.file) }
                fileKeyOf(rec.file)?.let { out[it] = rec.artist to album }
                // Never on an album: its other copies aren't either.
                if (album == "") rec.also.forEach { copy -> fileKeyOf(copy)?.let { out.putIfAbsent(it, rec.artist to "") } }
            }
        }
        out
    }.getOrDefault(emptyMap())

    private fun isFileOf(rec: Rec, id: String): Boolean = WebDavConfig.isWebDavId(id) && key(id) == fileKeyOf(rec.file)

    /**
     * BitChord Audio: [song], one of the ids of [rec], with the recording's own details rather than
     * those of the list it was in: all of them for the recording's file; for its other places and
     * old files the album only (their length and title still have to agree).
     */
    internal fun asRecorded(rec: Rec, song: Song): Song {
        if (!WebDavConfig.isWebDavId(song.videoId)) return song
        val album = if (rec.album == null) song.albumName else rec.album.takeIf { it.isNotEmpty() }
        if (!isFileOf(rec, song.videoId)) return song.copy(albumName = album)
        return song.copy(
            title = rec.title.ifBlank { song.title },
            artist = rec.artist.ifBlank { song.artist },
            albumName = album,
            durationText = rec.seconds.takeIf { it > 0 }?.let(::formatSeconds) ?: song.durationText,
        )
    }

    internal fun isOtherRecordingId(rec: Rec, id: String): Boolean =
        otherRecording(rec, id, likedById())

    /** BitChord Audio: a liked, seen, or supplied song of [rec] that is actually another recording. */
    private fun otherRecording(rec: Rec, id: String, likedSongs: Map<String, Song>, hint: Song? = null): Boolean {
        val song = hint?.takeIf { it.videoId == id } ?: likedSongs[id] ?: LocalLikes.seenSong(id) ?: return false
        return verdict(rec, song)
    }

    private class Verdict(val rec: Rec, val song: Song, val other: Boolean)

    /**
     * BitChord Audio: what [isOtherRecording] said of the songs of a whole list the last time it
     * was gone through, by id: it is asked again only of what changed.
     */
    internal class Verdicts {
        @Volatile private var last: Map<String, Verdict> = emptyMap()
        @Volatile private var withReadings = false
        /** The pass going on writes those it uses here, so the ones nobody asks about any more go. */
        private var now = HashMap<String, Verdict>()

        /** [block] on this thread, each song judged from what was said before where it still holds. */
        internal fun <T> pass(block: () -> T): T {
            // Until the reading dictionary is there a name in kanji can be judged wrongly: asked again then.
            val readings = com.music.bitchord.data.sources.JapaneseReading.ready
            if (readings != withReadings) last = emptyMap()
            withReadings = readings
            now = HashMap(last.size * 2)
            val outer = asking.get()
            asking.set(this)
            try {
                return block().also { last = now }
            } finally {
                if (outer == null) asking.remove() else asking.set(outer)
            }
        }

        internal fun clear() {
            last = emptyMap()
        }

        internal fun of(rec: Rec, song: Song): Boolean {
            val v = (now[song.videoId] ?: last[song.videoId])?.takeIf { (it.rec === rec || it.rec.sameAs(rec)) && it.song == song }
                ?: Verdict(rec, song, isOtherRecording(rec, song))
            now[song.videoId] = v
            return v.other
        }
    }

    /** Those of your likes ([apply]). */
    private val verdicts = Verdicts()
    private val asking = ThreadLocal<Verdicts>()

    private fun verdict(rec: Rec, song: Song): Boolean =
        asking.get()?.of(rec, song) ?: isOtherRecording(rec, song)

    /** Names, length and the ids heard to be the same: all [isOtherRecording] goes by. */
    private fun Rec.sameAs(o: Rec) = file == o.file && title == o.title && artist == o.artist && album == o.album && seconds == o.seconds && sure == o.sure

    /** BitChord Audio: the id a heart on [rec] goes to (see [canonicalOf]), or null. */
    private fun canonical(
        rec: Rec,
        liked: Set<String>,
        local: Set<String>,
        likedSongs: Map<String, Song>,
        validYtm: List<String>? = null,
    ): String? {
        val file = fileIdOf(rec.file) ?: return null
        // BitChord Audio: a liked YouTube song by another artist or another version tied to the
        // file by the links is not this recording: it keeps its own heart.
        val ytm = validYtm ?: rec.ytm.filterNot { otherRecording(rec, it, likedSongs) }
        return ytm.firstOrNull { it in liked }
            ?: file.takeIf { it in local }
            ?: rec.old.firstOrNull { it in local }
            ?: ytm.firstOrNull()
    }

    /**
     * BitChord Audio: the ids of each *liked* recording linked to its liked song, so a list row of
     * any of them shows the heart — looked up only for your likes (YouTube's and the ones kept
     * here), one indexed row each, not every recording of the library. Any other song's links
     * are looked up when it is asked for ([canonicalOf], [membersOf]).
     */
    @Synchronized
    private fun apply() {
        if (helper == null || count() == 0) return
        val liked = LikedMusicCache.likedIds.value
        // Which songs, not only how many: one like in another's place is a change too.
        val signature = "${_version.value}|${liked.size}.${liked.hashCode()}|${LocalLikes.liked.value.size}.${LocalLikes.liked.value.keys.hashCode()}|${NotSame.version.value}"
        if (signature == appliedFor) return
        appliedFor = signature
        verdicts.pass { applyTo(liked) }
    }

    private fun applyTo(liked: Set<String>) {
        val pairs = HashMap<String, String>()
        var moved = 0
        val likedSongs = likedById()
        val localKeys = LocalLikes.liked.value.keys
        val done = HashSet<String>()
        val ids = ArrayList<String>(liked.size + localKeys.size)
        ids.addAll(liked)
        ids.addAll(localKeys)
        // BitChord Audio: batch lookup (~11 chunked queries instead of ~4,074 individual SQLite queries).
        val recs = recsForBatch(ids)
        for (likedId in ids) {
            val rec = recs[likedId] ?: continue
            if (otherRecording(rec, likedId, likedSongs)) continue
            if (!done.add(rec.id)) continue
            val file = fileIdOf(rec.file) ?: continue
            // A like kept here (the song isn't on YouTube) of an old file: onto the library's file.
            if (rec.ytm.none { it in liked }) {
                for (old in rec.old) {
                    if (old != file && old in LocalLikes.liked.value) {
                        songFor(file)?.let { if (LocalLikes.moveLike(old, it, "the library's file")) moved++ }
                    }
                }
            }
            val validYtm = rec.ytm.filterNot { otherRecording(rec, it, likedSongs) }
            val canonical = canonical(rec, liked, localKeys, likedSongs, validYtm) ?: continue
            fun link(id: String) {
                if (id != canonical && !NotSame.blocked(id, canonical)) pairs[id] = canonical
            }
            link(file)
            rec.also.forEach { p -> fileIdOf(p)?.let(::link) }
            rec.old.forEach(::link)
            validYtm.forEach(::link)
        }
        LocalLikes.aliasAll(pairs)
        LocalLikes.nameAsFiles()
        TrackLog.d(TAG, "song links: ${done.size} liked recordings looked up, ${pairs.size} ids share a heart with their liked song${if (moved > 0) "; $moved like(s) moved onto the library's file" else ""}")
    }
}
