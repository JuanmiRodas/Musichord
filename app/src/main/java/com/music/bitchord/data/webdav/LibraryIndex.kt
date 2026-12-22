package com.music.bitchord.data.webdav

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.music.bitchord.data.SongListStore
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import org.json.JSONObject

/**
 * BitChord Audio: your pCloud library on the phone as a database (SQLite), not as a list held in
 * memory. 33,000 songs kept in memory all the time took 50–70 MB, and reading the saved copy
 * (one JSON of every song) took far more for a moment. Here each song is a row, found by its id,
 * its album, its artist or its words (full-text index), and read only when it is asked for —
 * how music apps keep a collection.
 *
 * Written whole after each listing of the library ([replaceAll]); read a row or a page at a time.
 */
object LibraryIndex {

    private const val TAG = "BitChord"
    private const val DB = "library_index.db"
    private const val VERSION = 2

    @Volatile private var helper: Helper? = null

    fun init(context: Context) {
        if (helper == null) helper = Helper(context.applicationContext)
        if (prefs == null) prefs = context.getSharedPreferences("bitchord_library_index", Context.MODE_PRIVATE)
    }

    @Volatile private var prefs: android.content.SharedPreferences? = null

    /** The fingerprint of what was written last; null before the first write. */
    fun signature(): String? = prefs?.getString("signature", null)?.takeIf { count() > 0 }

    /** Whether the library has the file [id]. */
    fun has(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        return runCatching {
            db()?.rawQuery("SELECT 1 FROM songs WHERE id = ? OR path_key = ? LIMIT 1", arrayOf(id, WebDavConfig.pathKey(id)))?.use { it.moveToFirst() } == true
        }.getOrDefault(false)
    }

    /** A fingerprint of [songs] as written: ids, names, albums, covers, lengths, in order. */
    fun signatureOf(songs: List<Song>): String {
        var h = 1125899906842597L
        for (s in songs) {
            h = 31 * h + s.videoId.hashCode()
            h = 31 * h + s.title.hashCode()
            h = 31 * h + s.artist.hashCode()
            h = 31 * h + (s.albumName?.hashCode() ?: 0)
            h = 31 * h + (s.thumbnailUrl?.hashCode() ?: 0)
            h = 31 * h + (s.durationText?.hashCode() ?: 0)
            h = 31 * h + (s.sourceQuality?.hashCode() ?: 0)
        }
        return "$VERSION:${songs.size}:$h"
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB, null, VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE songs (id TEXT PRIMARY KEY, pos INTEGER, title TEXT, artist TEXT, album TEXT, " +
                    "album_key TEXT, artist_key TEXT, folder TEXT, json TEXT NOT NULL, path_key TEXT)",
            )
            db.execSQL("CREATE INDEX songs_path ON songs(path_key)")
            db.execSQL("CREATE INDEX songs_album ON songs(album_key)")
            db.execSQL("CREATE INDEX songs_artist ON songs(artist_key)")
            db.execSQL("CREATE INDEX songs_folder ON songs(folder)")
            db.execSQL("CREATE INDEX songs_pos ON songs(pos)")
            db.execSQL("CREATE VIRTUAL TABLE songs_fts USING fts4(id, title, artist, album, tokenize=unicode61)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 2: the file by its path, however its address is written. Filled by the next listing.
            if (oldVersion == 1) {
                db.execSQL("ALTER TABLE songs ADD COLUMN path_key TEXT")
                db.execSQL("CREATE INDEX songs_path ON songs(path_key)")
                return
            }
            db.execSQL("DROP TABLE IF EXISTS songs")
            db.execSQL("DROP TABLE IF EXISTS songs_fts")
            onCreate(db)
        }
    }

    private fun db(): SQLiteDatabase? = runCatching { helper?.writableDatabase }.getOrNull()

    /** Lower case, accents gone, only letters and digits: how albums and artists are compared. */
    fun key(s: String?): String {
        if (s.isNullOrBlank()) return ""
        val n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
        return buildString { n.lowercase().forEach { if (it.isLetterOrDigit()) append(it) } }
    }

    private fun folderOf(id: String): String =
        id.removePrefix("webdav:").substringBeforeLast('/')

    /**
     * The whole library, as listed: every row replaced in one transaction. BitChord Audio: only
     * when it differs from what was written last (it was written whole — 3.5 s, and the
     * memory of every row — on every start and every tag read). Returns whether it wrote.
     */
    fun replaceAll(songs: List<Song>): Boolean {
        val db = db() ?: return false
        val signature = signatureOf(songs)
        if (prefs?.getString("signature", null) == signature && count() == songs.size) return false
        val started = System.currentTimeMillis()
        db.beginTransaction()
        try {
            db.delete("songs", null, null)
            db.delete("songs_fts", null, null)
            val row = ContentValues()
            val fts = ContentValues()
            songs.forEachIndexed { i, s ->
                row.clear()
                row.put("id", s.videoId)
                row.put("pos", i)
                row.put("title", s.title)
                row.put("artist", s.artist)
                row.put("album", s.albumName)
                row.put("album_key", key(s.albumName))
                row.put("artist_key", key(s.artist))
                row.put("folder", folderOf(s.videoId))
                row.put("path_key", WebDavConfig.pathKey(s.videoId))
                row.put("json", SongListStore.json(s).toString())
                db.insertWithOnConflict("songs", null, row, SQLiteDatabase.CONFLICT_REPLACE)
                fts.clear()
                fts.put("id", s.videoId)
                fts.put("title", s.title)
                fts.put("artist", s.artist)
                fts.put("album", s.albumName.orEmpty())
                db.insert("songs_fts", null, fts)
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            TrackLog.w(TAG, "library index: writing failed: ${e.message}")
        } finally {
            runCatching { db.endTransaction() }
        }
        cachedCount = -1
        prefs?.edit()?.putString("signature", signature)?.apply()
        TrackLog.d(TAG, "library index: ${songs.size} songs written in ${System.currentTimeMillis() - started} ms")
        return true
    }

    /** BitChord Audio: the songs whose id [gone] picks, taken out. Returns how many. */
    fun removeAll(gone: (String) -> Boolean): Int {
        val db = db() ?: return 0
        val out = HashSet<String>()
        val kept = ArrayList<String>()
        runCatching {
            db.rawQuery("SELECT id FROM songs ORDER BY pos", null).use { c ->
                while (c.moveToNext()) c.getString(0).let { if (gone(it)) out += it else kept += it }
            }
        }
        if (out.isEmpty()) return 0
        val done = runCatching {
            db.beginTransaction()
            try {
                db.compileStatement("DELETE FROM songs WHERE id = ?").use { st -> out.forEach { st.bindString(1, it); st.executeUpdateDelete() } }
                // The places stay without gaps: the pages are read by them ([forEachPage]).
                db.compileStatement("UPDATE songs SET pos = ? WHERE id = ?").use { st ->
                    kept.forEachIndexed { i, id -> st.bindLong(1, i.toLong()); st.bindString(2, id); st.executeUpdateDelete() }
                }
                db.execSQL("DELETE FROM songs_fts WHERE id NOT IN (SELECT id FROM songs)")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }.onFailure { TrackLog.w(TAG, "library index: not taken out: ${it.message}") }.isSuccess
        cachedCount = -1
        if (!done) return 0
        prefs?.edit()?.putString("signature", "${kept.size}:without ${out.size}")?.apply()
        TrackLog.d(TAG, "library index: ${out.size} files from outside the library folder taken out, ${kept.size} songs left")
        return out.size
    }

    @Volatile private var cachedCount = -1

    fun count(): Int {
        if (cachedCount >= 0) return cachedCount
        val n = runCatching {
            db()?.rawQuery("SELECT COUNT(*) FROM songs", null)?.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 } ?: 0
        }.getOrDefault(0)
        cachedCount = n
        return n
    }

    private fun read(sql: String, args: Array<String>): List<Song> = runCatching {
        val out = ArrayList<Song>()
        db()?.rawQuery(sql, args)?.use { c ->
            while (c.moveToNext()) runCatching { out += SongListStore.songFrom(JSONObject(c.getString(0))) }
        }
        out
    }.getOrDefault(emptyList())

    /**
     * The song with this id, or null. A file found by its path when its address is written another
     * way comes under the id asked for.
     */
    fun song(id: String?): Song? {
        if (id.isNullOrBlank()) return null
        read("SELECT json FROM songs WHERE id = ?", arrayOf(id)).firstOrNull()?.let { return it }
        if (!WebDavConfig.isWebDavId(id)) return null
        return read("SELECT json FROM songs WHERE path_key = ? LIMIT 1", arrayOf(WebDavConfig.pathKey(id))).firstOrNull()?.copy(videoId = id)
    }

    /** The songs of the album named [album] (compared by [key]), in library order. */
    fun album(album: String?): List<Song> {
        val k = key(album).takeIf { it.isNotEmpty() } ?: return emptyList()
        return read("SELECT json FROM songs WHERE album_key = ? ORDER BY pos", arrayOf(k))
    }

    /** Whether any song is on an album named [album]. */
    fun hasAlbum(album: String?): Boolean {
        val k = key(album).takeIf { it.isNotEmpty() } ?: return false
        return runCatching {
            db()?.rawQuery("SELECT 1 FROM songs WHERE album_key = ? LIMIT 1", arrayOf(k))?.use { it.moveToFirst() } == true
        }.getOrDefault(false)
    }

    /** The songs credited to [artist] exactly (compared by [key]). */
    fun artist(artist: String?): List<Song> {
        val k = key(artist).takeIf { it.isNotEmpty() } ?: return emptyList()
        return read("SELECT json FROM songs WHERE artist_key = ? ORDER BY pos", arrayOf(k))
    }

    /** The songs in [folder] (the file's folder address, without the id prefix) and below it. */
    fun inFolder(folder: String): List<Song> {
        val f = folder.removePrefix("webdav:").trimEnd('/')
        return read("SELECT json FROM songs WHERE folder = ? OR folder LIKE ? ORDER BY pos", arrayOf(f, "$f/%"))
    }

    /** Songs whose title, artist or album hold every word of [text], up to [limit]. */
    fun search(text: String, limit: Int = 200): List<Song> {
        val words = text.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val match = words.joinToString(" ") { "$it*" }
        return read(
            "SELECT s.json FROM songs_fts f JOIN songs s ON s.id = f.id WHERE songs_fts MATCH ? ORDER BY s.pos LIMIT $limit",
            arrayOf(match),
        )
    }

    /**
     * BitChord Audio: every song by its names only (id, title, artist, album — no cover, no
     * length), one at a time and without parsing each row, until [block] says stop. For the
     * jobs that look for a few songs among all of them.
     */
    fun scan(block: (Song) -> Boolean) {
        runCatching {
            db()?.rawQuery("SELECT id, title, artist, album FROM songs ORDER BY pos", null)?.use { c ->
                while (c.moveToNext()) {
                    val s = Song(
                        videoId = c.getString(0),
                        title = c.getString(1).orEmpty(),
                        artist = c.getString(2).orEmpty(),
                        thumbnailUrl = null,
                        albumName = c.getString(3),
                    )
                    if (!block(s)) break
                }
            }
        }
    }

    /** Every song, a page at a time: for the few jobs that do go through all of them. */
    fun forEachPage(pageSize: Int = 500, block: (List<Song>) -> Unit) {
        var from = 0
        while (true) {
            val page = read("SELECT json FROM songs WHERE pos >= ? AND pos < ? ORDER BY pos", arrayOf("$from", "${from + pageSize}"))
            if (page.isEmpty()) {
                if (from >= count()) return
            } else block(page)
            from += pageSize
            if (from >= count()) return
        }
    }
}
