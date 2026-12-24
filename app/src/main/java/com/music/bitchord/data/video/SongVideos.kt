package com.music.bitchord.data.video

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.VersionTimeMap
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BitChord Audio: the music video YouTube Music pairs with each song (its Song/Video switch), kept
 * for good as it is told: every watch queue the app asks for brings the pairs of all its songs, so
 * most cost no request. "None" is kept too, for some months.
 *
 * They live in a database, read one song at a time. And they go to the Mac, for song-links.json, in
 * `Biblioteca/.bitchord-library/song-videos/<device>.jsonl`, a line per song:
 * `{"y": "<song id>", "mv": "<video id>" | null, "mvt": [[ms in the song, ms in the video, length in ms], …], "at": ms}`.
 */
object SongVideos {
    private const val TAG = "VideoMode"
    private const val DIR = ".bitchord-library/song-videos/"
    private const val SENT_AT = "sent_at"
    private const val JOINED = "joined"
    private const val SEND_EVERY_MS = 6 * 60 * 60_000L
    private const val NONE_FOR_MS = 120L * 24 * 60 * 60_000L

    /** What YouTube Music pairs with a song: [video] null when it is known to pair none. */
    class Pair(val video: String?, val map: VersionTimeMap?)

    @Volatile private var helper: Helper? = null
    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var cacheDir: File? = null
    private val sending = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("SongVideos"))

    private class Helper(context: Context) : SQLiteOpenHelper(context, "song_videos.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE pairs (y TEXT PRIMARY KEY, mv TEXT, mvt TEXT, at INTEGER NOT NULL, sent INTEGER NOT NULL) WITHOUT ROWID")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    fun init(context: Context) {
        if (helper != null) return
        helper = Helper(context.applicationContext)
        prefs = context.getSharedPreferences("bitchord_song_videos", Context.MODE_PRIVATE)
        cacheDir = context.cacheDir
        Innertube.onSongVideos = { found -> scope.launch { runCatching { note(found) }.onFailure { TrackLog.w(TAG, "song videos: not kept: ${it.message}") } }.also { waitFor = it } }
    }

    /** The last answer being written, for [of] right after asking. */
    @Volatile private var waitFor: kotlinx.coroutines.Job? = null

    /** The pair of the song [songId], or null when it isn't known. */
    suspend fun of(songId: String): Pair? {
        waitFor?.join()
        return runCatching {
            helper?.readableDatabase?.rawQuery("SELECT mv, mvt, at FROM pairs WHERE y = ?", arrayOf(songId))?.use { c ->
                if (!c.moveToFirst()) return@use null
                val video = c.getString(0)
                if (video == null && System.currentTimeMillis() - c.getLong(2) > NONE_FOR_MS) null
                else Pair(video, mapOf(c.getString(1)?.let(::JSONArray)))
            }
        }.getOrNull()
    }

    /**
     * The time map YouTube Music gave of the video [videoId] with its song, whichever song that is:
     * for a file of yours, known only by that video. An empty [Pair] when it was asked and has none.
     */
    suspend fun ofVideo(videoId: String): Pair? {
        waitFor?.join()
        return runCatching {
            helper?.readableDatabase?.rawQuery("SELECT mvt FROM pairs WHERE mv = ? ORDER BY mvt IS NULL LIMIT 1", arrayOf(videoId))?.use { c ->
                if (c.moveToFirst()) Pair(videoId, mapOf(c.getString(0)?.let(::JSONArray))) else null
            }
        }.getOrNull()
    }

    /** [videoId] was asked about and is a video with no song: kept as its own video, and not sent to the Mac. */
    fun noteAlone(videoId: String) {
        runCatching {
            helper?.writableDatabase?.insertWithOnConflict("pairs", null, ContentValues().apply {
                put("y", videoId); put("mv", videoId); put("at", System.currentTimeMillis()); put("sent", 1)
            }, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    /** "mvt" as it is written: `[[ms in the song, ms in the video, length in ms], …]`. */
    fun mapOf(a: JSONArray?): VersionTimeMap? {
        if (a == null) return null
        val segments = List(a.length()) { a.optJSONArray(it) }.mapNotNull { s ->
            if (s == null || s.length() < 3) return@mapNotNull null
            VersionTimeMap.Segment(s.optLong(0), s.optLong(1), s.optLong(2)).takeIf { it.durationMs > 0 }
        }
        return segments.takeIf { it.isNotEmpty() }?.let(::VersionTimeMap)
    }

    private fun textOf(map: VersionTimeMap): String =
        map.segments.joinToString(",", "[", "]") { "[${it.fromStartMs},${it.toStartMs},${it.durationMs}]" }

    private fun note(found: List<InnertubeParser.SongVideo>) {
        val db = helper?.writableDatabase ?: return
        val now = System.currentTimeMillis()
        var new = 0
        db.beginTransaction()
        try {
            for (f in found) {
                val mvt = f.timeMap?.let(::textOf)
                val same = db.rawQuery("SELECT mv, mvt, at FROM pairs WHERE y = ?", arrayOf(f.songId)).use { c ->
                    // A pair stays when a later answer leaves it out: it is not taken back by a "none".
                    c.moveToFirst() && if (f.videoId == null) !c.isNull(0) || now - c.getLong(2) < NONE_FOR_MS
                    else c.getString(0) == f.videoId && (mvt == null || c.getString(1) == mvt)
                }
                if (same) continue
                db.insertWithOnConflict("pairs", null, ContentValues().apply {
                    put("y", f.songId); put("mv", f.videoId); put("mvt", mvt); put("at", now); put("sent", 0)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                new++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (new > 0) sendSoon()
    }

    /** The new ones to pCloud, on Wi-Fi and at most every few hours. */
    private fun sendSoon() {
        val p = prefs ?: return
        if (System.currentTimeMillis() - p.getLong(SENT_AT, 0L) < SEND_EVERY_MS || !sending.compareAndSet(false, true)) return
        scope.launch {
            try {
                // The rest of what is being told goes along.
                delay(3 * 60_000L)
                if (AppSettings.meteredConnection.value == false) send(p)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "song videos: not sent yet: ${e.message}")
            } finally {
                sending.set(false)
            }
        }
    }

    private suspend fun send(p: SharedPreferences) {
        val db = helper?.writableDatabase ?: return
        val lib = SeriesCatalog.libraryUrl() ?: return
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val name = "phone-" + (Build.MODEL ?: "android").lowercase().replace(Regex("[^a-z0-9_-]+"), "_") + ".jsonl"
        val dir = lib + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"
        val url = dir + SeriesCatalog.encodePath(name)
        val tmp = File(cacheDir ?: return, "song-videos.jsonl")
        try {
            val listed = WebDavClient.listFiles(dir, user, pass).getOrElse { e ->
                // No such folder yet: made with the first ones. Anything else: nothing is known, nothing is written.
                if ("404" !in e.message.orEmpty()) throw e
                WebDavClient.ensureCollection(dir, user, pass).getOrThrow()
                emptyList()
            }
            // The app installed again: what it had sent before is taken back first, not written over.
            if (!p.getBoolean(JOINED, false)) {
                if (listed.any { it.displayName == name }) {
                    WebDavClient.download(url, user, pass, tmp).getOrThrow()
                    takeBack(db, tmp)
                }
                p.edit().putBoolean(JOINED, true).apply()
            }
            val upTo = System.currentTimeMillis()
            var all = 0
            tmp.bufferedWriter().use { out ->
                db.rawQuery("SELECT y, mv, mvt, at FROM pairs WHERE at <= ? AND (mv IS NULL OR mv <> y) ORDER BY at", arrayOf(upTo.toString())).use { c ->
                    while (c.moveToNext()) {
                        out.write(line(c.getString(0), c.getString(1), c.getString(2), c.getLong(3)))
                        out.write("\n")
                        all++
                    }
                }
            }
            tmp.inputStream().use { WebDavClient.putFile(url, it, tmp.length(), "application/x-ndjson", user, pass, overwrite = true).getOrThrow() }
            val new = db.update("pairs", ContentValues().apply { put("sent", 1) }, "sent = 0 AND at <= ?", arrayOf(upTo.toString()))
            p.edit().putLong(SENT_AT, upTo).apply()
            TrackLog.d(TAG, "song videos: $new new sent for the Mac ($all in all)")
        } finally {
            tmp.delete()
        }
    }

    private fun line(y: String, mv: String?, mvt: String?, at: Long): String =
        JSONObject().put("y", y).put("mv", mv ?: JSONObject.NULL).apply { mvt?.let { put("mvt", JSONArray(it)) } }.put("at", at).toString()

    private fun takeBack(db: SQLiteDatabase, file: File) {
        db.beginTransaction()
        try {
            file.forEachLine { l ->
                val o = runCatching { JSONObject(l) }.getOrNull() ?: return@forEachLine
                val y = o.optString("y").ifBlank { return@forEachLine }
                db.insertWithOnConflict("pairs", null, ContentValues().apply {
                    put("y", y); put("mv", if (o.isNull("mv")) null else o.optString("mv")); put("mvt", o.optJSONArray("mvt")?.toString())
                    put("at", o.optLong("at")); put("sent", 1)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
