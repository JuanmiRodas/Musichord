package com.music.bitchord.data.library

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.JsonReader
import android.util.JsonToken
import com.music.bitchord.data.AlbumReference
import com.music.bitchord.data.StreamJson
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.covers.LibraryCoverLoad
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * BitChord Audio: in which albums, singles and compilations each song is — the Mac's
 * `Biblioteca/.bitchord-library/releases/` (LIBRARY_LINK.md, «2026-12-16 · Mac · releases/»):
 *
 *     videos/<first char of the videoId, lower case; not a letter or digit → _>.json  { "<videoId>": "<key>" }
 *     recordings/<first hex of sha1(key)>.json  { "<key>": { t, a, f?, y: [videoIds], releases: [ {id, title, type, year, thumbnail, cover?, y, n} ] } }
 *     artists/<first hex of sha1(key)>.json  { "<key>": { name, albums: [album ids, newest first], appears?: [ids] } }
 *     albums/<2 hex of sha1(id)>.json  { "<id>": { id, artist, title, type, year, date?, thumbnail, cover?, folders, tracks: [ {d, n, t, y, s, f} ] } }
 *
 * Nothing is read when the app opens. When a song plays, the two shards it needs are fetched
 * (only if pCloud's copy changed since) and written into a small database here; the song's
 * record is then one indexed row. [fileIdFor] and [likedCopyOf] answer from that database only,
 * so the player, the hearts and the source map never wait on the network for it.
 */
object Releases {

    private const val TAG = "BitChord"
    private const val ROOT = ".bitchord-library/releases/"
    private const val DB = "song_releases.db"
    private const val DB_VERSION = 3
    private const val LIST_EVERY_MS = 15L * 60 * 1000

    class Release(val id: String, val title: String, val type: String, val year: Int?, val thumbnail: String?, val videoId: String?, val track: Int?)

    class Info(
        val key: String,
        val title: String,
        val artist: String,
        /** Its file, relative to Biblioteca, when it is one of yours. */
        val file: String?,
        /** Every YouTube Music id of the recording. */
        val ytm: List<String>,
        /** Every release it is on, oldest first. */
        val releases: List<Release>,
    )

    @Volatile private var helper: Helper? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var dir: File? = null
    private val lock = Mutex()
    /** Each folder's listing ("videos" / "recordings"): shard name → "size|date", and when it was listed. */
    private val listed = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Map<String, String>>>()
    private val NONE = Info("", "", "", null, emptyList(), emptyList())
    private val cache = object : android.util.LruCache<String, Info>(500) {}

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE videos (v TEXT PRIMARY KEY, k TEXT NOT NULL, s TEXT NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE INDEX videos_s ON videos(s)")
            db.execSQL("CREATE TABLE recs (k TEXT PRIMARY KEY, json TEXT NOT NULL, s TEXT NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE INDEX recs_s ON recs(s)")
            db.execSQL("CREATE TABLE folders (p TEXT PRIMARY KEY, id TEXT NOT NULL, s TEXT NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE INDEX folders_s ON folders(s)")
            db.execSQL("CREATE TABLE albums (id TEXT PRIMARY KEY, json TEXT NOT NULL, s TEXT NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE INDEX albums_s ON albums(s)")
            db.execSQL("CREATE TABLE artists (k TEXT PRIMARY KEY, nk TEXT NOT NULL, json TEXT NOT NULL, s TEXT NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE INDEX artists_s ON artists(s)")
            db.execSQL("CREATE INDEX artists_nk ON artists(nk)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS videos")
            db.execSQL("DROP TABLE IF EXISTS recs")
            db.execSQL("DROP TABLE IF EXISTS folders")
            db.execSQL("DROP TABLE IF EXISTS albums")
            db.execSQL("DROP TABLE IF EXISTS artists")
            onCreate(db)
        }
    }

    fun init(context: Context) {
        if (helper != null) return
        helper = Helper(context.applicationContext)
        prefs = context.getSharedPreferences("bitchord_song_releases", Context.MODE_PRIVATE).also { p ->
            // A new database layout starts empty: the shards are fetched again.
            if (p.getInt("db", 0) != DB_VERSION) p.edit().clear().putInt("db", DB_VERSION).apply()
        }
        dir = context.cacheDir
    }

    private fun db(): SQLiteDatabase? = runCatching { helper?.writableDatabase }.getOrNull()

    private fun videoShard(videoId: String): String {
        val c = videoId.firstOrNull()?.lowercaseChar() ?: '_'
        return if (c in 'a'..'z' || c in '0'..'9') c.toString() else "_"
    }

    private fun sha1(s: String): ByteArray = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))

    /** First two hex digits of sha1([s]) (the albums/ and folders/ shards). */
    private fun shard2(s: String): String = "%02x".format(sha1(s)[0].toInt() and 0xFF)

    private fun keyShard(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray(Charsets.UTF_8))[0].toInt().let { "%x".format((it shr 4) and 0xF) }

    /** The record of [videoId] as this phone has it — no network. */
    fun cached(videoId: String?): Info? {
        if (videoId.isNullOrBlank() || helper == null) return null
        cache.get(videoId)?.let { return it.takeIf { i -> i !== NONE } }
        val info = runCatching {
            db()?.rawQuery("SELECT r.k, r.json FROM videos v JOIN recs r ON r.k = v.k WHERE v.v = ? LIMIT 1", arrayOf(videoId))
                ?.use { c -> if (c.moveToFirst()) infoOf(c.getString(0), JSONObject(c.getString(1))) else null }
        }.getOrNull()
        cache.put(videoId, info ?: NONE)
        return info
    }

    /**
     * The record of [videoId], fetching its two shards first when pCloud has newer ones (a few
     * seconds at most; the copy here answers if pCloud doesn't). Call off the main thread.
     */
    suspend fun of(videoId: String?): Info? {
        if (videoId.isNullOrBlank() || helper == null || !com.music.bitchord.data.LocalLikes.isYouTubeId(videoId)) return cached(videoId)
        withTimeoutOrNull(8_000) { runCatching { refresh(videoId) } }
        return cached(videoId)?.also { info ->
            if (logged.add(videoId)) {
                val comps = info.releases.count { it.type == "compilation" }
                TrackLog.d(TAG, "song releases: '${info.title}' — ${info.releases.size} release(s), $comps compilation(s), ${if (info.file != null) "your file ${info.file.substringAfterLast('/')}" else "no file of yours"}")
            }
        }
    }

    private val logged: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun secondsOf(text: String?): Int? = text?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.takeIf { it.isNotEmpty() }?.fold(0) { acc, n -> acc * 60 + n }?.takeIf { it > 0 }

    private fun otherRecording(info: Info, videoId: String, hint: com.music.bitchord.data.model.Song? = null): Boolean {
        val song = hint?.takeIf { it.videoId == videoId }
            ?: com.music.bitchord.data.LikedMusicCache.likedSongs.value.firstOrNull { it.videoId == videoId }
            ?: com.music.bitchord.data.LocalLikes.seenSong(videoId)
            ?: return false
        val rec = info.file?.let(LibraryLinks::fileIdOf)?.let(LibraryLinks::recFor)
        if (rec != null && videoId in rec.sure) return false
        val own = com.music.bitchord.data.sources.RecordingIdentity.of(song)
        return com.music.bitchord.data.sources.RecordingIdentity.conflicts(info.title, info.artist, rec?.album, rec?.seconds, own)
    }

    /** Biblioteca's file id of the recording [videoId] is, when the Mac mapped it. */
    fun fileIdFor(videoId: String?, song: com.music.bitchord.data.model.Song? = null): String? {
        if (videoId == null) return null
        val info = cached(videoId) ?: return null
        if (otherRecording(info, videoId, song)) return null
        val file = info.file?.let(LibraryLinks::fileIdOf) ?: return null
        return file.takeUnless { com.music.bitchord.data.sources.NotSame.blocked(videoId, it) }
    }

    /**
     * Every release the recording [videoId] is on, as the Mac mapped them and this phone has them —
     * none when the record is clearly another recording's than [song].
     */
    fun releasesOf(videoId: String, song: Song? = null): List<Release> {
        val info = cached(videoId) ?: return emptyList()
        return if (otherRecording(info, videoId, song)) emptyList() else info.releases
    }

    /** Another YouTube id of the same recording that is in Liked Music (its heart), or null. */
    fun likedCopyOf(videoId: String?, song: com.music.bitchord.data.model.Song? = null): String? {
        if (videoId == null) return null
        val info = cached(videoId) ?: return null
        if (otherRecording(info, videoId, song)) return null
        val liked = com.music.bitchord.data.LikedMusicCache.likedIds.value
        val likedSongs = com.music.bitchord.data.LikedMusicCache.byId()
        val songSec = song?.durationText?.let(::secondsOf)
        val isVideo = song != null && (song.isVideo || com.music.bitchord.data.SongVersions.looksLikeVideo(song))
        return info.ytm.firstOrNull {
            if (it == videoId || it !in liked) return@firstOrNull false
            if (com.music.bitchord.data.sources.NotSame.blocked(videoId, it)) return@firstOrNull false
            if (otherRecording(info, it)) return@firstOrNull false
            // BitChord Audio: the song links name both: they have to agree on what they are.
            val its = likedSongs[it]
            if (its != null && (song ?: com.music.bitchord.data.LocalLikes.known(videoId))?.let { s -> com.music.bitchord.data.sources.RecordingIdentity.otherNumber(s.title, its.title) } == true) return@firstOrNull false
            val otherSec = likedSongs[it]?.durationText?.let(::secondsOf)
            if (!isVideo && songSec != null && otherSec != null && kotlin.math.abs(songSec - otherSec) > 4) return@firstOrNull false
            true
        }
    }

    private suspend fun refresh(videoId: String) {
        val vs = videoShard(videoId)
        ensure("videos", vs)
        val key = runCatching {
            db()?.rawQuery("SELECT k FROM videos WHERE v = ? LIMIT 1", arrayOf(videoId))?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: return
        ensure("recordings", keyShard(key))
    }

    /** Makes sure the shard [folder]/[shard].json here is pCloud's current one. */
    private suspend fun ensure(folder: String, shard: String) = lock.withLock {
        val base = SeriesCatalog.libraryUrl()?.let { it + SeriesCatalog.encodePath(ROOT + folder) + "/" } ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val now = System.currentTimeMillis()
        val listing = listed[folder]?.takeIf { now - it.first < LIST_EVERY_MS }?.second ?: run {
            val l = WebDavClient.listFiles(base, user, pass).getOrNull()
                ?.associate { it.displayName to "${it.size}|${it.modified}" }
            if (l == null) return@withLock
            listed[folder] = now to l
            l
        }
        val name = "$shard.json"
        val stamp = listing[name] ?: return@withLock
        val prefKey = "$folder/$name"
        if (prefs?.getString(prefKey, null) == stamp) return@withLock
        val tmp = File(dir ?: return@withLock, "releases-$folder-$shard.json")
        try {
            WebDavClient.download(base + name, user, pass, tmp).getOrNull()?.takeIf { it > 0 } ?: return@withLock
            val rows = when (folder) {
                "videos" -> importStrings(tmp, shard, "videos", "v", "k")
                "folders" -> importStrings(tmp, shard, "folders", "p", "id")
                "albums" -> importObjects(tmp, shard, "albums", "id")
                "artists" -> importArtists(tmp, shard)
                else -> importObjects(tmp, shard, "recs", "k")
            }
            if (rows >= 0) {
                prefs?.edit()?.putString(prefKey, stamp)?.apply()
                cache.evictAll()
                TrackLog.d(TAG, "song releases: $folder/$name — $rows entries")
            }
        } finally {
            tmp.delete()
        }
    }

    /** `{ "<name>": "<value>" }` into [table], replacing the shard's rows. -1 if unreadable. */
    private fun importStrings(file: File, shard: String, table: String, k: String, v: String): Int {
        val db = db() ?: return -1
        var n = 0
        db.beginTransaction()
        try {
            db.delete(table, "s = ?", arrayOf(shard))
            val st = db.compileStatement("INSERT OR REPLACE INTO $table ($k, $v, s) VALUES (?, ?, ?)")
            file.bufferedReader(Charsets.UTF_8, 64 * 1024).use { input ->
                val r = JsonReader(input)
                r.isLenient = true
                r.beginObject()
                while (r.hasNext()) {
                    val v = r.nextName()
                    if (r.peek() == JsonToken.STRING) {
                        st.bindString(1, v); st.bindString(2, r.nextString()); st.bindString(3, shard)
                        st.executeInsert(); st.clearBindings(); n++
                    } else r.skipValue()
                }
                r.endObject()
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            TrackLog.w(TAG, "song releases: $table/$shard.json not readable: ${e.message}")
            return -1
        } finally {
            db.endTransaction()
        }
        return n
    }

    /** `{ "<key>": {…} }` into [table], replacing the shard's rows. -1 if unreadable. */
    private fun importObjects(file: File, shard: String, table: String, k: String): Int {
        val db = db() ?: return -1
        var n = 0
        db.beginTransaction()
        try {
            db.delete(table, "s = ?", arrayOf(shard))
            val ok = StreamJson.readRootEntries(file) { key, o ->
                db.insertWithOnConflict(table, null, ContentValues().apply {
                    put(k, key); put("json", o.toString()); put("s", shard)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                n++
            }
            if (!ok) {
                TrackLog.w(TAG, "song releases: $table/$shard.json not readable")
                return -1
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    /** artists/<shard>.json into its table, each with its name's letters for looking it up. -1 if unreadable. */
    private fun importArtists(file: File, shard: String): Int {
        val db = db() ?: return -1
        var n = 0
        db.beginTransaction()
        try {
            db.delete("artists", "s = ?", arrayOf(shard))
            val ok = StreamJson.readRootEntries(file) { key, o ->
                db.insertWithOnConflict("artists", null, ContentValues().apply {
                    put("k", key); put("nk", letters(o.optString("name").ifBlank { key })); put("json", o.toString()); put("s", shard)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                n++
            }
            if (!ok) {
                TrackLog.w(TAG, "song releases: artists/$shard.json not readable")
                return -1
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    private fun letters(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
        .lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }

    // ── BitChord Audio: artists (releases/artists/) — each artist's albums, newest first ──

    class Artist(val key: String, val name: String, val albums: List<String>, val appears: List<String>)

    private fun artistOf(key: String, o: JSONObject): Artist {
        fun ids(f: String) = o.optJSONArray(f)?.let { a -> List(a.length()) { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
        return Artist(key, o.optString("name").ifBlank { key }, ids("albums"), ids("appears"))
    }

    private fun artistHere(name: String): Artist? = runCatching {
        val db = db() ?: return null
        db.rawQuery("SELECT k, json FROM artists WHERE k = ? LIMIT 1", arrayOf(name)).use { if (it.moveToFirst()) return artistOf(it.getString(0), JSONObject(it.getString(1))) }
        val nk = letters(name).takeIf { it.isNotEmpty() } ?: return null
        db.rawQuery("SELECT k, json FROM artists WHERE nk = ? OR k = ? LIMIT 1", arrayOf(nk, nk)).use { if (it.moveToFirst()) artistOf(it.getString(0), JSONObject(it.getString(1))) else null }
    }.getOrNull()

    /**
     * [name]'s albums as the Mac mapped them (newest first), fetching the artists' shards when
     * pCloud has newer ones — all sixteen, as the key isn't always the name as shown; each only
     * when it changed. Null for an artist not mapped: the page is built as before.
     */
    suspend fun artistFor(name: String): Artist? {
        if (helper == null || name.isBlank()) return null
        withTimeoutOrNull(10_000) {
            runCatching {
                // The shard of the name itself first: usually the key.
                ensure("artists", keyShard(name))
                if (artistHere(name) == null) for (h in "0123456789abcdef") ensure("artists", h.toString())
            }
        }
        return artistHere(name)
    }

    /** [ids]' albums, fetching their shards (a few seconds at most); the ones this phone has. */
    suspend fun albumsById(ids: List<String>): Map<String, Album> {
        if (helper == null || ids.isEmpty()) return emptyMap()
        withTimeoutOrNull(10_000) {
            runCatching { ids.map { shard2(it) }.distinct().forEach { ensure("albums", it) } }
        }
        return ids.mapNotNull { id -> albumById(id)?.let { id to it } }.toMap()
    }

    /** Your album folder (relative to Biblioteca) → the album the Mac linked it to, among [albums]. */
    fun albumOfFolder(folder: String, albums: Collection<Album>): Album? =
        albums.firstOrNull { a -> a.folders.any { it.trim('/') == folder.trim('/') } }
            ?: albumIdOfFolder(folder)?.let { id -> albums.firstOrNull { it.id == id } ?: albumById(id) }

    /**
     * A release's picture: the copy of it in the library ("cover": "covers/img/<sha>.jpg"), with
     * YouTube Music's ("thumbnail") for when that one can't be had. Either may be a path of pCloud.
     */
    private fun pictureOf(o: JSONObject): String? =
        LibraryCoverLoad.join(SeriesCatalog.anyUrl(o.optString("cover")), SeriesCatalog.anyUrl(o.optString("thumbnail")))

    private fun infoOf(key: String, o: JSONObject): Info {
        val ys = o.optJSONArray("y")
        val rs = o.optJSONArray("releases")
        val releases = ArrayList<Release>()
        if (rs != null) for (i in 0 until rs.length()) {
            val r = rs.optJSONObject(i) ?: continue
            val id = r.optString("id").takeIf { it.isNotBlank() } ?: continue
            releases += Release(
                id = id,
                title = r.optString("title"),
                type = r.optString("type"),
                year = r.optInt("year", 0).takeIf { it > 0 },
                thumbnail = pictureOf(r),
                videoId = r.optString("y").takeIf { it.isNotBlank() },
                track = r.optInt("n", 0).takeIf { it > 0 },
            )
        }
        releases.sortWith(compareBy<Release>({ officialRank(it.id, it.title) }, { it.year ?: 9999 }))
        return Info(
            key = key,
            title = o.optString("t"),
            artist = o.optString("a"),
            file = o.optString("f").takeIf { it.isNotBlank() && it != "null" },
            ytm = if (ys == null) emptyList() else List(ys.length()) { ys.optString(it) }.filter { it.isNotBlank() },
            releases = releases,
        )
    }

    // ── BitChord Audio: albums (releases/albums/, folders/) — a folder of yours as its album ──

    class AlbumTrack(val disc: Int, val number: Int, val title: String, val videoId: String?, val seconds: Int?, val file: String?)

    class Album(
        /** "MPREb_…" (YouTube Music's album) or "dir:<folder>" (only in your library). */
        val id: String,
        val artist: String,
        val title: String,
        val type: String,
        val year: Int?,
        val thumbnail: String?,
        val folders: List<String>,
        val tracks: List<AlbumTrack>,
        /** "YYYY", "YYYY-MM" or "YYYY-MM-DD" when known (the Mac's "date"), for sorting. */
        val date: String? = null,
    ) {
        val onYouTube: Boolean get() = id.startsWith("MPREb")
        /** What it sorts by, newest first: its date, else its year; "" when neither is known. */
        val sortKey: String get() = date ?: year?.toString().orEmpty()
    }

    private fun albumOf(o: JSONObject): Album? {
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        val fs = o.optJSONArray("folders")
        val ts = o.optJSONArray("tracks")
        val tracks = ArrayList<AlbumTrack>()
        if (ts != null) for (i in 0 until ts.length()) {
            val t = ts.optJSONObject(i) ?: continue
            tracks += AlbumTrack(
                disc = t.optInt("d", 1).coerceAtLeast(1),
                number = t.optInt("n", i + 1),
                title = t.optString("t"),
                videoId = t.optString("y").takeIf { it.isNotBlank() && it != "null" },
                seconds = t.optDouble("s", 0.0).toInt().takeIf { it > 0 },
                file = t.optString("f").takeIf { it.isNotBlank() && it != "null" },
            )
        }
        return Album(
            id = id,
            artist = o.optString("artist"),
            title = o.optString("title"),
            type = o.optString("type"),
            year = o.optInt("year", 0).takeIf { it > 0 },
            thumbnail = pictureOf(o),
            folders = if (fs == null) emptyList() else List(fs.length()) { fs.optString(it) }.filter { it.isNotBlank() },
            tracks = tracks,
            date = o.optString("date").takeIf { DATE.matches(it) },
        )
    }

    private val DATE = Regex("""^\d{4}(-\d{2}(-\d{2})?)?$""")

    private fun albumIdOfFolder(folder: String): String? = runCatching {
        db()?.rawQuery("SELECT id FROM folders WHERE p = ? LIMIT 1", arrayOf(folder))?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    private fun albumById(id: String): Album? = runCatching {
        db()?.rawQuery("SELECT json FROM albums WHERE id = ? LIMIT 1", arrayOf(id))?.use { if (it.moveToFirst()) albumOf(JSONObject(it.getString(0))) else null }
    }.getOrNull()

    /** BitChord Audio: the album [id] as this phone has it, without asking for it. */
    fun cachedAlbum(id: String): Album? = if (helper == null) null else albumById(id)

    /** The album the Mac linked [folder] (relative to Biblioteca) to — this phone's copy only. */
    fun cachedAlbumOfFolder(folder: String): Album? = if (helper == null) null else albumIdOfFolder(folder)?.let(::albumById)

    /** Fetches what pCloud has newer about [folders]' albums (a few seconds at most), for [cachedAlbumOfFolder]. */
    suspend fun refreshFolders(folders: Collection<String>) {
        if (helper == null || folders.isEmpty()) return
        withTimeoutOrNull(8_000) {
            runCatching {
                folders.map(::shard2).distinct().forEach { ensure("folders", it) }
                folders.mapNotNull(::albumIdOfFolder).map(::shard2).distinct().forEach { ensure("albums", it) }
            }
        }
    }

    /** The Biblioteca folder (relative, NFC) of the library file [fileId], or null. */
    fun folderOf(fileId: String): String? {
        if (!com.music.bitchord.data.webdav.WebDavConfig.isWebDavId(fileId)) return null
        val url = fileId.removePrefix("webdav:")
        val decoded = runCatching { java.net.URLDecoder.decode(url.replace("+", "%2B"), "UTF-8") }.getOrDefault(url)
        val path = java.text.Normalizer.normalize(decoded.substringAfter("://").substringAfter('/'), java.text.Normalizer.Form.NFC)
        val rel = LibraryRoot.relative("/$path") ?: return null
        return rel.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
    }

    /** The album the Mac linked the folder most of [songs] are in to — this phone's copy only. */
    fun cachedAlbumFor(songs: List<Song>): Album? {
        if (helper == null) return null
        val folder = songs.mapNotNull { folderOf(it.videoId) }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: return null
        return albumIdOfFolder(folder)?.let(::albumById)
    }

    /**
     * The album the page [browseId], called [name], is of, its [songs] being these: itself for a folder's
     * ("dir:…"), else [cachedAlbumFor] when that is this page's ([isOf]).
     */
    fun cachedAlbumOfPage(browseId: String, name: String?, songs: List<Song>): Album? =
        if (isFolderAlbum(browseId)) cachedAlbum(browseId) else cachedAlbumFor(songs)?.takeIf { isOf(it.title, name, songs.mapNotNull { s -> folderOf(s.videoId) }) }

    /**
     * Whether the release [title], that of the folder most songs of the page [name] are in, is the page's.
     * There is one file of each song, so an album's songs may be in the folders of its singles: when they
     * are in several folders, the release has to be called as the page is.
     */
    internal fun isOf(title: String, name: String?, folders: List<String>): Boolean =
        name.isNullOrBlank() || folders.distinct().size <= 1 || com.music.bitchord.data.OwnLibrary.sameAlbum(title, name)

    /**
     * The album the Mac linked [songs]' folder to, fetching its two shards first when pCloud has
     * newer ones. Null for a folder not linked (yet): the page is then built as before.
     */
    suspend fun albumFor(songs: List<Song>, name: String? = null): Album? {
        if (helper == null) return null
        val all = songs.mapNotNull { folderOf(it.videoId) }
        val folder = all.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: return null
        withTimeoutOrNull(8_000) {
            runCatching {
                ensure("folders", shard2(folder))
                albumIdOfFolder(folder)?.let { ensure("albums", shard2(it)) }
            }
        }
        val album = albumIdOfFolder(folder)?.let(::albumById) ?: return null
        if (!isOf(album.title, name, all)) return null
        TrackLog.d(TAG, "album '$folder' → ${album.title} (${if (album.onYouTube) "YouTube Music" else "only yours"}, ${album.tracks.size} tracks, ${album.tracks.count { it.file != null }} your files)")
        return album
    }

    private const val FOLDER_ALBUM = "dir:"

    private val UNOFFICIAL_RELEASE = Regex(
        """(?i)\b(rarezas?|rarities|random|bootlegs?|unreleased|in[eé]ditas?|misc|otros|other|extras?|demos?|maquetas?|recopilatorios?|recopilatories|sueltas?|sin\s+[aá]lbum)\b"""
    )

    /** BitChord Audio: whether [text] (folder path or release name) looks like an unofficial/grab-bag collection. */
    fun isUnofficialName(text: String?): Boolean = !text.isNullOrBlank() && UNOFFICIAL_RELEASE.containsMatchIn(text)

    /**
     * BitChord Audio: official releases outweigh unofficial ones everywhere.
     * 0 = official (YouTube Music MPREb_, series catalog, or YouTube Music source not named unofficial)
     * 1 = regular library folder
     * 2 = unofficial / fan / gathering folder (Rarezas, Random, etc.)
     */
    fun officialRank(id: String?, title: String?, source: String? = null): Int = when {
        id?.startsWith("MPREb") == true || id?.startsWith("series:") == true ||
            (source == "YouTube Music" && !isUnofficialName(title)) -> 0
        !Gatherings.isPage(id) && !isUnofficialName(id) && !isUnofficialName(title) -> 1
        else -> 2
    }

    /** Whether [id] is an album only your library has: "dir:<its folder in Biblioteca>". */
    fun isFolderAlbum(id: String): Boolean = id.startsWith(FOLDER_ALBUM)

    /** The folder of the album [id], its name without the date in front, and whose it is filed under. */
    internal fun folderParts(id: String): Triple<String, String, String> {
        val folder = id.removePrefix(FOLDER_ALBUM).trim('/')
        return Triple(folder, folder.substringAfterLast('/').replace(DATED, "").trim(), folder.substringBefore('/'))
    }

    private val DATED = Regex("""^(?:19|20)\d{2}(?:[-.]\d{2}){0,2}\s+-\s+""")

    /**
     * The songs of the album [id] of your library: as the Mac mapped it, else the files in its
     * folder, else — the folder has another name since — your album called the same.
     */
    suspend fun folderAlbumSongs(id: String): List<Song> {
        albumsById(listOf(id))[id]?.let { songsOf(it) }?.withAnyToPlay()?.let { return it }
        val (folder, name, by) = folderParts(id)
        com.music.bitchord.data.webdav.WebDavRepository.inFolder(folder).takeIf { it.isNotEmpty() }
            ?.let { l -> return l.sortedWith(compareBy({ it.videoId.substringBeforeLast('/') }, { it.trackNumber ?: Int.MAX_VALUE }, { it.videoId })) }
        TrackLog.d(TAG, "album '$folder' isn't in the mapping nor in the library's list; looked for by name")
        val page = com.music.bitchord.data.OwnLibrary.pcloudAlbumPage(name, by) ?: return emptyList()
        return com.music.bitchord.data.LocalGroups.songsInLibrary(page)
    }

    /**
     * [album]'s page: its tracks in order — your file where you have one (the best copy), else
     * YouTube Music's track, else the track greyed in its place ([AlbumReference.isMissing]: looked
     * for when it is tapped) — one row per track, with the album's cover.
     */
    fun songsOf(album: Album): List<Song> = songsOf(album) { file ->
        LibraryLinks.fileIdOf(file)?.let { id -> com.music.bitchord.data.webdav.WebDavRepository.song(id) ?: LibraryLinks.songFor(id) }
    }

    internal fun songsOf(album: Album, own: (String) -> Song?): List<Song> = album.tracks.mapIndexedNotNull { i, t ->
        val cover = album.thumbnail
        val mine = t.file?.let(own)
        when {
            mine != null -> mine.copy(
                trackNumber = t.number,
                albumName = album.title,
                albumId = album.id.takeIf { album.onYouTube } ?: mine.albumId,
                thumbnailUrl = cover ?: mine.thumbnailUrl,
            )
            t.videoId != null -> Song(
                videoId = t.videoId,
                title = t.title,
                artist = album.artist,
                thumbnailUrl = cover,
                durationText = t.seconds?.let { "%d:%02d".format(it / 60, it % 60) },
                albumName = album.title,
                albumId = album.id.takeIf { album.onYouTube },
                trackNumber = t.number,
            )
            t.title.isBlank() -> null
            else -> AlbumReference.missing(
                place = "map|" + album.id,
                at = "${t.disc}:${t.number}:${t.title.hashCode().toString(16)}:$i",
                title = t.title, artist = album.artist, album = album.title,
                cover = cover, seconds = t.seconds, number = t.number,
            )
        }
    }

    /** [songs] when any of them is there to play; an album whose every track is greyed is no page. */
    internal fun List<Song>.withAnyToPlay(): List<Song>? = takeIf { l -> l.any { !AlbumReference.isMissing(it) } }
}
