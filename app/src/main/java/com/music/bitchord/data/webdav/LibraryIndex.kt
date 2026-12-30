package com.music.bitchord.data.webdav

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.music.bitchord.data.SongListStore
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.text.NameText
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
    private const val VERSION = 3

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
                    "album_key TEXT, artist_key TEXT, folder TEXT, json TEXT NOT NULL, path_key TEXT, words TEXT)",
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
            if (oldVersion < 2) {
                db.execSQL("ALTER TABLE songs ADD COLUMN path_key TEXT")
                db.execSQL("CREATE INDEX songs_path ON songs(path_key)")
            }
            // 3: the words a search looks in, ready made. Filled in the background ([fillWords]).
            if (oldVersion < 3) db.execSQL("ALTER TABLE songs ADD COLUMN words TEXT")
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
            songs.forEachIndexed { i, s -> insert(db, i, s, row, fts) }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            TrackLog.w(TAG, "library index: writing failed: ${e.message}")
            return false
        } finally {
            runCatching { db.endTransaction() }
            cachedCount = -1
        }
        wordsReady = true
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
        TrackLog.d(TAG, "library index: ${out.size} files taken out, ${kept.size} songs left")
        return out.size
    }

    /** BitChord Audio: the files under the library's folder [folder] (path from the top of the drive): path key → id. */
    fun under(folder: String): Map<String, String> {
        val from = "w:" + java.text.Normalizer.normalize(folder.trim('/'), java.text.Normalizer.Form.NFC) + "/"
        val out = LinkedHashMap<String, String>()
        runCatching {
            // '0' is the character after '/': everything that starts with the folder, by the index.
            db()?.rawQuery("SELECT path_key, id FROM songs WHERE path_key >= ? AND path_key < ? ORDER BY path_key", arrayOf(from, from.dropLast(1) + "0"))
                ?.use { c -> while (c.moveToNext()) out[c.getString(0)] = c.getString(1) }
        }
        return out
    }

    /** BitChord Audio: every folder of the library with music in it, relative to it. */
    fun folders(): Set<String> {
        val top = "w:" + com.music.bitchord.data.library.LibraryRoot.name + "/"
        val out = HashSet<String>()
        runCatching {
            db()?.rawQuery("SELECT path_key FROM songs WHERE path_key >= ? AND path_key < ?", arrayOf(top, top.dropLast(1) + "0"))
                ?.use { c -> while (c.moveToNext()) out += c.getString(0).removePrefix(top).substringBeforeLast('/', "") }
        }
        return out
    }

    /** BitChord Audio: [songs] added after the ones there, without writing the rest again. */
    fun add(songs: List<Song>): Boolean {
        val db = db() ?: return false
        if (songs.isEmpty()) return false
        val from = count()
        val done = runCatching {
            db.beginTransaction()
            try {
                songs.forEachIndexed { i, s -> insert(db, from + i, s) }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }.onFailure { TrackLog.w(TAG, "library index: new songs not added: ${it.message}") }.isSuccess
        cachedCount = -1
        // Not what a whole listing would write: the next one replaces it all.
        if (done) prefs?.edit()?.putString("signature", "${count()}:added ${songs.map { it.videoId }.hashCode()}")?.apply()
        return done
    }

    /** BitChord Audio: [songs] already there written again where they are (their files changed). */
    fun rewrite(songs: List<Song>): Boolean {
        val db = db() ?: return false
        if (songs.isEmpty()) return false
        val done = runCatching {
            db.beginTransaction()
            try {
                for (s in songs) {
                    val pos = db.rawQuery("SELECT pos FROM songs WHERE id = ?", arrayOf(s.videoId)).use { c -> if (c.moveToFirst()) c.getInt(0) else null } ?: continue
                    db.delete("songs_fts", "id = ?", arrayOf(s.videoId))
                    insert(db, pos, s)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }.onFailure { TrackLog.w(TAG, "library index: changed songs not written: ${it.message}") }.isSuccess
        if (done) prefs?.edit()?.putString("signature", "${count()}:changed ${signatureOf(songs)}")?.apply()
        return done
    }

    private fun insert(db: SQLiteDatabase, pos: Int, s: Song, row: ContentValues = ContentValues(), fts: ContentValues = ContentValues()) {
        row.clear()
        row.put("id", s.videoId)
        row.put("pos", pos)
        row.put("title", s.title)
        row.put("artist", s.artist)
        row.put("album", s.albumName)
        row.put("album_key", key(s.albumName))
        row.put("artist_key", key(s.artist))
        row.put("folder", folderOf(s.videoId))
        row.put("path_key", WebDavConfig.pathKey(s.videoId))
        row.put("json", SongListStore.json(s).toString())
        row.put("words", wordsOf(s.title, s.artist, s.albumName))
        db.insertWithOnConflict("songs", null, row, SQLiteDatabase.CONFLICT_REPLACE)
        fts.clear()
        fts.put("id", s.videoId)
        fts.put("title", s.title)
        fts.put("artist", s.artist)
        fts.put("album", s.albumName.orEmpty())
        db.insert("songs_fts", null, fts)
    }

    /**
     * BitChord Audio: songs written on an album that isn't theirs
     * ([com.music.bitchord.data.library.LibraryNames.realAlbums]) put on the right one, or on none.
     * Returns whether any changed.
     */
    fun realAlbums(official: Map<String, Pair<String, String?>>): Boolean {
        val names = ArrayList<Song>()
        scan { names += it; true }
        if (names.isEmpty()) return false
        // Also what tells the library's series apart until it is listed again.
        val real = com.music.bitchord.data.library.LibraryNames.realAlbums(names, official)
        if (real.isEmpty()) return false
        val db = db() ?: return false
        val done = runCatching {
            // The full-text table finds a row by its number only: by its id it goes through all of it each time.
            val rows = HashMap<String, Long>()
            db.rawQuery("SELECT docid, id FROM songs_fts", null).use { c -> while (c.moveToNext()) c.getString(1).let { if (it in real) rows[it] = c.getLong(0) } }
            db.beginTransaction()
            try {
                for ((id, album) in real) {
                    val s = read("SELECT json FROM songs WHERE id = ?", arrayOf(id)).firstOrNull()?.copy(albumName = album) ?: continue
                    db.update("songs", ContentValues().apply {
                        put("album", album)
                        put("album_key", key(album))
                        put("json", SongListStore.json(s).toString())
                        put("words", wordsOf(s.title, s.artist, album))
                    }, "id = ?", arrayOf(id))
                    rows[id]?.let { row -> db.update("songs_fts", ContentValues().apply { put("album", album.orEmpty()) }, "docid = ?", arrayOf("$row")) }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }.onFailure { TrackLog.w(TAG, "library index: albums not put right: ${it.message}") }.isSuccess
        if (!done) return false
        prefs?.edit()?.putString("signature", "${count()}:albums ${real.hashCode()}")?.apply()
        TrackLog.d(TAG, "library index: ${real.size} songs put on their own release, or on none")
        return true
    }

    @Volatile private var cachedCount = -1

    fun count(): Int = known() ?: 0

    /**
     * How many songs the database holds, or null when it can't be asked (not opened yet). Only a
     * real answer is remembered: "0" kept from before [init] made the app take the library for an
     * empty one at every start, and put an old copy of it back.
     */
    fun known(): Int? {
        cachedCount.let { if (it >= 0) return it }
        val n = runCatching {
            db()?.rawQuery("SELECT COUNT(*) FROM songs", null)?.use { c -> if (c.moveToFirst()) c.getInt(0) else null }
        }.getOrNull() ?: return null
        cachedCount = n
        return n
    }

    // ── The words of each song, for the searches ──

    private fun wordsOf(title: String?, artist: String?, album: String?): String =
        NameText.searchable("${title.orEmpty()} ${artist.orEmpty()} ${album.orEmpty()}")

    @Volatile private var wordsReady = false

    /** The words of songs written before they were kept, worked out once. */
    fun fillWords() {
        val db = db() ?: return
        runCatching {
            while (true) {
                val batch = ArrayList<Pair<String, String>>(500)
                db.rawQuery("SELECT id, title, artist, album FROM songs WHERE words IS NULL LIMIT 500", null).use { c ->
                    while (c.moveToNext()) batch += c.getString(0) to wordsOf(c.getString(1), c.getString(2), c.getString(3))
                }
                if (batch.isEmpty()) break
                db.beginTransaction()
                try {
                    db.compileStatement("UPDATE songs SET words = ? WHERE id = ?").use { st ->
                        for ((id, words) in batch) { st.bindString(1, words); st.bindString(2, id); st.executeUpdateDelete() }
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            wordsReady = true
        }.onFailure { TrackLog.w(TAG, "library index: words not filled in: ${it.message}") }
    }

    /**
     * The songs whose title, artist and album hold every one of [words] (each as
     * [NameText.searchable] writes it), in library order. Null while the words are not all there.
     */
    fun withWords(words: List<String>, limit: Int): List<Song>? {
        if (!wordsReady) return null
        if (words.isEmpty()) return emptyList()
        return read(
            "SELECT json FROM songs WHERE " + words.joinToString(" AND ") { "instr(words, ?) > 0" } + " ORDER BY pos LIMIT $limit",
            words.toTypedArray(),
        )
    }

    /** Every album name in the library with the artist credits on it. */
    fun albumCredits(): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        runCatching {
            db()?.rawQuery("SELECT album, artist FROM songs WHERE album IS NOT NULL AND album != '' GROUP BY album, artist ORDER BY MIN(pos)", null)?.use { c ->
                while (c.moveToNext()) out.getOrPut(c.getString(0)) { ArrayList(1) } += c.getString(1).orEmpty()
            }
        }
        return out
    }

    /** The songs whose album is written exactly [album]. */
    fun albumNamed(album: String): List<Song> =
        read("SELECT json FROM songs WHERE album_key = ? AND album = ? ORDER BY pos", arrayOf(key(album), album))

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

    /** BitChord Audio: the song whose id is written exactly [id]. */
    fun exact(id: String): Song? = read("SELECT json FROM songs WHERE id = ?", arrayOf(id)).firstOrNull()

    /** BitChord Audio: the songs [ids], in their order, some hundreds in each question. */
    fun songs(ids: List<String>): List<Song> = ids.chunked(400).flatMap { some ->
        val found = read("SELECT json FROM songs WHERE id IN (${some.joinToString(",") { "?" }})", some.toTypedArray()).associateBy { it.videoId }
        some.mapNotNull(found::get)
    }

    /** BitChord Audio: every file's place in the library and its path key, without the songs. */
    fun forEachPath(block: (pos: Int, pathKey: String) -> Unit) {
        runCatching {
            db()?.rawQuery("SELECT pos, path_key FROM songs ORDER BY pos", null)?.use { c -> while (c.moveToNext()) block(c.getInt(0), c.getString(1).orEmpty()) }
        }
    }

    /** BitChord Audio: every file's id, without the songs. */
    fun forEachId(block: (String) -> Unit) {
        runCatching { db()?.rawQuery("SELECT id FROM songs", null)?.use { c -> while (c.moveToNext()) block(c.getString(0)) } }
    }

    /** BitChord Audio: every song's place and its length as kept ("3:45"), without reading the rest of it. */
    fun forEachLength(block: (pos: Int, length: String) -> Unit) {
        runCatching {
            db()?.rawQuery("SELECT pos, json FROM songs ORDER BY pos", null)?.use { c ->
                while (c.moveToNext()) lengthIn(c.getString(1))?.let { block(c.getInt(0), it) }
            }
        }
    }

    /** BitChord Audio: the songs at the places [pos], whole. */
    fun at(pos: List<Int>): List<Song> = pos.chunked(400).flatMap { read("SELECT json FROM songs WHERE pos IN (${it.joinToString(",")}) ORDER BY pos", emptyArray()) }

    /** BitChord Audio: the songs at the places [pos] by their names only, as in [scan]. */
    fun namesAt(pos: List<Int>, block: (pos: Int, song: Song) -> Unit) {
        for (some in pos.chunked(400)) runCatching {
            db()?.rawQuery("SELECT pos, id, title, artist, album FROM songs WHERE pos IN (${some.joinToString(",")}) ORDER BY pos", null)?.use { c ->
                while (c.moveToNext()) block(c.getInt(0), Song(c.getString(1), c.getString(2).orEmpty(), c.getString(3).orEmpty(), null, albumName = c.getString(4)))
            }
        }
    }

    private const val LENGTH = "\"durationText\":\""

    /** The length in a song's kept text; a quote inside a name is written \", so it can't be taken for it. */
    internal fun lengthIn(json: String): String? {
        val at = json.indexOf(LENGTH).takeIf { it >= 0 } ?: return null
        return json.substring(at + LENGTH.length, json.indexOf('"', at + LENGTH.length).takeIf { it >= 0 } ?: return null)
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

    /** BitChord Audio: whether all the files in the folder of the file [id] are of one album. */
    fun oneAlbumBeside(id: String): Boolean = runCatching {
        db()?.rawQuery("SELECT COUNT(*) FROM (SELECT DISTINCT album_key FROM songs WHERE folder = ? LIMIT 2)", arrayOf(folderOf(id)))
            ?.use { c -> c.moveToFirst() && c.getInt(0) == 1 }
    }.getOrNull() ?: false

    /** The songs in [folder] (the file's folder address, without the id prefix) and below it. */
    fun inFolder(folder: String): List<Song> {
        val f = folder.removePrefix("webdav:").trimEnd('/')
        return read("SELECT json FROM songs WHERE folder = ? OR folder LIKE ? ORDER BY pos", arrayOf(f, "$f/%"))
    }

    /** Songs whose title, artist or album hold every word of [text], up to [limit]. */
    fun search(text: String, limit: Int = 200): List<Song> {
        val words = text.lowercase().split(NameText.NOT_WORD).filter { it.isNotBlank() }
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
