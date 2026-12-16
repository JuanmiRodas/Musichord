package com.music.bitchord.data.library

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.JsonReader
import android.util.JsonToken
import com.music.bitchord.data.StreamJson
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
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
 *     recordings/<first hex of sha1(key)>.json  { "<key>": { t, a, f?, y: [videoIds], releases: [ {id, title, type, year, thumbnail, y, n} ] } }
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
    private const val DB_VERSION = 1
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
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE videos (v TEXT PRIMARY KEY, k TEXT NOT NULL, s TEXT NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE INDEX videos_s ON videos(s)")
            db.execSQL("CREATE TABLE recs (k TEXT PRIMARY KEY, json TEXT NOT NULL, s TEXT NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE INDEX recs_s ON recs(s)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS videos")
            db.execSQL("DROP TABLE IF EXISTS recs")
            onCreate(db)
        }
    }

    fun init(context: Context) {
        if (helper != null) return
        helper = Helper(context.applicationContext)
        prefs = context.getSharedPreferences("bitchord_song_releases", Context.MODE_PRIVATE)
        dir = context.cacheDir
    }

    private fun db(): SQLiteDatabase? = runCatching { helper?.writableDatabase }.getOrNull()

    private fun videoShard(videoId: String): String {
        val c = videoId.firstOrNull()?.lowercaseChar() ?: '_'
        return if (c in 'a'..'z' || c in '0'..'9') c.toString() else "_"
    }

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

    /** Biblioteca's file id of the recording [videoId] is, when the Mac mapped it. */
    fun fileIdFor(videoId: String?): String? = cached(videoId)?.file?.let(LibraryLinks::fileIdOf)

    /** Another YouTube id of the same recording that is in Liked Music (its heart), or null. */
    fun likedCopyOf(videoId: String?): String? {
        val info = cached(videoId) ?: return null
        val liked = com.music.bitchord.data.LikedMusicCache.likedIds.value
        return info.ytm.firstOrNull { it != videoId && it in liked }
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
            val rows = if (folder == "videos") importVideos(tmp, shard) else importRecordings(tmp, shard)
            if (rows >= 0) {
                prefs?.edit()?.putString(prefKey, stamp)?.apply()
                cache.evictAll()
                TrackLog.d(TAG, "song releases: $folder/$name — $rows entries")
            }
        } finally {
            tmp.delete()
        }
    }

    /** `{ "<videoId>": "<key>" }` into the database, replacing the shard's rows. -1 if unreadable. */
    private fun importVideos(file: File, shard: String): Int {
        val db = db() ?: return -1
        var n = 0
        db.beginTransaction()
        try {
            db.delete("videos", "s = ?", arrayOf(shard))
            val st = db.compileStatement("INSERT OR REPLACE INTO videos (v, k, s) VALUES (?, ?, ?)")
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
            TrackLog.w(TAG, "song releases: videos/$shard.json not readable: ${e.message}")
            return -1
        } finally {
            db.endTransaction()
        }
        return n
    }

    /** `{ "<key>": {…} }` into the database, replacing the shard's rows. -1 if unreadable. */
    private fun importRecordings(file: File, shard: String): Int {
        val db = db() ?: return -1
        var n = 0
        db.beginTransaction()
        try {
            db.delete("recs", "s = ?", arrayOf(shard))
            val ok = StreamJson.readRootEntries(file) { k, o ->
                db.insertWithOnConflict("recs", null, ContentValues().apply {
                    put("k", k); put("json", o.toString()); put("s", shard)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                n++
            }
            if (!ok) {
                TrackLog.w(TAG, "song releases: recordings/$shard.json not readable")
                return -1
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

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
                thumbnail = r.optString("thumbnail").takeIf { it.isNotBlank() && it != "null" },
                videoId = r.optString("y").takeIf { it.isNotBlank() },
                track = r.optInt("n", 0).takeIf { it > 0 },
            )
        }
        return Info(
            key = key,
            title = o.optString("t"),
            artist = o.optString("a"),
            file = o.optString("f").takeIf { it.isNotBlank() && it != "null" },
            ytm = if (ys == null) emptyList() else List(ys.length()) { ys.optString(it) }.filter { it.isNotBlank() },
            releases = releases,
        )
    }
}
