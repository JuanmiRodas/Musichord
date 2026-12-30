package com.music.bitchord.data.dna

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Deflater
import java.util.zip.Inflater

private const val SCAN_PAGE = 300

/**
 * BitChord Audio: entries kept compressed in a WAL-mode SQLite database (when [attachDisk] is
 * called) and decoded one at a time on demand, with a small in-memory LRU of recently opened
 * values. Previously all compressed blobs lived in Java heap (~220 MB across Song DNA, People,
 * Song Family and Remote Tags), pushing the app against its 512 MB limit and causing OOM crashes.
 *
 * When [keepMetaInMemory] is true, only the small [slim] summary and [freshUntil] timestamp are
 * kept in RAM (never the compressed JSON blobs). When false (e.g. [DnaPeople], which never scans
 * slims), zero per-entry metadata is kept in RAM at all.
 *
 * Without [attachDisk] (e.g. JVM unit tests), falls back transparently to in-memory storage.
 */
internal class PackedMap<T : Any, S : Any>(
    private val encode: (T) -> JSONObject,
    private val decode: (JSONObject) -> T,
    private val slim: (T) -> S,
    private val freshUntil: (T) -> Long,
    private val recent: Int = 48,
    private val keepMetaInMemory: Boolean = true,
    private val slimEncode: ((S) -> String)? = null,
    private val slimDecode: ((String) -> S)? = null,
) {
    private class RamEntry<S>(val blob: ByteArray, val slim: S, val until: Long)
    private class Meta<S>(val slim: S, val until: Long)

    private val ramMap = ConcurrentHashMap<String, RamEntry<S>>()
    private val metaMap = ConcurrentHashMap<String, Meta<S>>()
    private val lru = object : LinkedHashMap<String, T>(recent * 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>?): Boolean = size > recent
    }

    @Volatile private var helper: Helper? = null
    @Volatile private var cachedDbCount: Int = -1

    private class Helper(context: Context, dbName: String) : SQLiteOpenHelper(context, dbName, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE entries (k TEXT PRIMARY KEY, blob BLOB NOT NULL, until INTEGER NOT NULL, slim TEXT) WITHOUT ROWID")
            db.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT NOT NULL) WITHOUT ROWID")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS entries")
            db.execSQL("DROP TABLE IF EXISTS meta")
            onCreate(db)
        }
    }

    private fun db(): SQLiteDatabase? = runCatching { helper?.writableDatabase }.getOrNull()

    /** Attaches a WAL-mode SQLite file so blobs live on disk rather than Java heap. */
    fun attachDisk(context: Context, dbName: String) {
        if (helper == null) helper = Helper(context.applicationContext, dbName)
    }

    fun getMeta(key: String): String? = runCatching {
        db()?.rawQuery("SELECT v FROM meta WHERE k = ? LIMIT 1", arrayOf(key))?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    fun putMeta(key: String, value: String) {
        runCatching {
            val db = db() ?: return@runCatching
            db.compileStatement("INSERT OR REPLACE INTO meta (k, v) VALUES (?, ?)").use { st ->
                st.bindString(1, key)
                st.bindString(2, value)
                st.executeInsert()
            }
        }
    }

    private fun fileStamp(file: File): String = "${file.length()}|${file.lastModified()}"

    /** Entries kept, asked of the database itself: nothing is loaded for it. */
    val stored: Int get() = db()?.let(::dbCount) ?: ramMap.size

    /** Whether the entries live in the database: each is there as soon as it is set. */
    val onDisk: Boolean get() = db() != null

    /**
     * Removes [file], the JSON this store used to be, once the database holds all of it. It was
     * written whole again (130 MB for the people) each time something was learnt.
     */
    fun dropFile(file: File?) {
        val db = db() ?: return
        if (file == null || !file.isFile || getMeta("stamp") != fileStamp(file) || dbCount(db) == 0) return
        val kb = file.length() / 1024
        if (file.delete()) com.music.bitchord.data.TrackLog.d("BitChord", "stores: ${file.name} ($kb KB) removed; its database has it all")
    }

    /**
     * Ensures the SQLite store is up to date with [file].
     * - If SQLite already holds this exact version of [file], skips parsing the JSON altogether
     *   (loading only lightweight [slim] metadata if [keepMetaInMemory] is true).
     * - Otherwise streams [file] into SQLite in one transaction without retaining blobs in RAM.
     */
    fun importIfNeeded(
        file: File?,
        reader: (onEntry: (String, JSONObject) -> Unit) -> Boolean,
    ): Boolean {
        val db = db()
        if (db == null) {
            if (file == null || !file.isFile) return false
            return reader { k, o -> putJson(k, o) }
        }
        val stamp = file?.takeIf { it.isFile }?.let(::fileStamp)
        val savedStamp = getMeta("stamp")
        val existingCount = dbCount(db)
        if ((stamp == null && existingCount > 0) || (stamp != null && stamp == savedStamp && existingCount > 0)) {
            if (keepMetaInMemory && metaMap.isEmpty() && slimDecode != null) {
                loadMetaFromDb(db)
            }
            return true
        }
        if (file == null || !file.isFile) return existingCount > 0
        var n = 0
        var ok = false
        db.beginTransaction()
        try {
            val st = db.compileStatement("INSERT OR REPLACE INTO entries (k, blob, until, slim) VALUES (?, ?, ?, ?)")
            try {
                ok = reader { k, o ->
                    val value = decode(o)
                    val s = slim(value)
                    val until = freshUntil(value)
                    val blob = deflate(o.toString())
                    st.bindString(1, k)
                    st.bindBlob(2, blob)
                    st.bindLong(3, until)
                    val encodedSlim = slimEncode?.invoke(s)
                    if (encodedSlim != null) st.bindString(4, encodedSlim) else st.bindNull(4)
                    st.executeInsert()
                    st.clearBindings()
                    if (keepMetaInMemory) metaMap[k] = Meta(s, until)
                    n++
                }
            } finally {
                st.close()
            }
            if (ok) {
                db.compileStatement("INSERT OR REPLACE INTO meta (k, v) VALUES (?, ?)").use { m ->
                    m.bindString(1, "stamp")
                    m.bindString(2, stamp!!)
                    m.executeInsert()
                }
                db.setTransactionSuccessful()
            }
        } finally {
            runCatching { db.endTransaction() }
        }
        if (ok) {
            synchronized(lru) { lru.clear() }
            cachedDbCount = dbCount(db)
        }
        return ok
    }

    private fun loadMetaFromDb(db: SQLiteDatabase) {
        val dec = slimDecode ?: return
        runCatching {
            db.rawQuery("SELECT k, until, slim FROM entries", null).use { c ->
                while (c.moveToNext()) {
                    val k = c.getString(0)
                    val until = c.getLong(1)
                    val slimStr = if (c.isNull(2)) null else c.getString(2)
                    if (slimStr != null) {
                        runCatching { dec(slimStr) }.getOrNull()?.let { s ->
                            metaMap[k] = Meta(s, until)
                        }
                    }
                }
            }
        }
    }

    private fun dbCount(db: SQLiteDatabase): Int = runCatching {
        db.rawQuery("SELECT COUNT(*) FROM entries", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }.getOrDefault(0).also { cachedDbCount = it }

    val size: Int
        get() {
            if (helper == null) return ramMap.size
            if (keepMetaInMemory) return metaMap.size
            val c = cachedDbCount
            if (c >= 0) return c
            return db()?.let(::dbCount) ?: 0
        }

    operator fun get(key: String): T? {
        synchronized(lru) { lru[key]?.let { return it } }
        val blob = if (helper != null) {
            runCatching {
                db()?.rawQuery("SELECT blob FROM entries WHERE k = ? LIMIT 1", arrayOf(key))?.use { c ->
                    if (c.moveToFirst()) c.getBlob(0) else null
                }
            }.getOrNull()
        } else {
            ramMap[key]?.blob
        } ?: return null
        val v = runCatching { decode(JSONObject(inflate(blob))) }.getOrNull() ?: return null
        synchronized(lru) { lru[key] = v }
        return v
    }

    operator fun set(key: String, value: T) {
        val s = slim(value)
        val until = freshUntil(value)
        val blob = deflate(encode(value).toString())
        val db = db()
        if (db != null) {
            runCatching {
                db.compileStatement("INSERT OR REPLACE INTO entries (k, blob, until, slim) VALUES (?, ?, ?, ?)").use { st ->
                    st.bindString(1, key)
                    st.bindBlob(2, blob)
                    st.bindLong(3, until)
                    val encodedSlim = slimEncode?.invoke(s)
                    if (encodedSlim != null) st.bindString(4, encodedSlim) else st.bindNull(4)
                    st.executeInsert()
                }
            }
            if (keepMetaInMemory) {
                metaMap[key] = Meta(s, until)
            } else {
                cachedDbCount = -1
            }
        } else {
            ramMap[key] = RamEntry(blob, s, until)
        }
        synchronized(lru) { lru[key] = value }
    }

    /** Read from a JSON entry: written to SQLite when attached, else kept compressed in RAM. */
    fun putJson(key: String, json: JSONObject) {
        val value = decode(json)
        val s = slim(value)
        val until = freshUntil(value)
        val blob = deflate(json.toString())
        val db = db()
        if (db != null) {
            runCatching {
                db.compileStatement("INSERT OR REPLACE INTO entries (k, blob, until, slim) VALUES (?, ?, ?, ?)").use { st ->
                    st.bindString(1, key)
                    st.bindBlob(2, blob)
                    st.bindLong(3, until)
                    val encodedSlim = slimEncode?.invoke(s)
                    if (encodedSlim != null) st.bindString(4, encodedSlim) else st.bindNull(4)
                    st.executeInsert()
                }
            }
            if (keepMetaInMemory) metaMap[key] = Meta(s, until) else cachedDbCount = -1
        } else {
            ramMap[key] = RamEntry(blob, s, until)
        }
        synchronized(lru) { lru.remove(key) }
    }

    /**
     * BitChord Audio: whether [key] is to be looked up again by [now]. An entry kept with an earlier
     * rule is held to today's: when it still stands, it is kept so and isn't opened for this again.
     */
    fun due(key: String, now: Long): Boolean = due(freshUntil(key), now) {
        get(key)?.let { value -> freshUntil(value).also { today -> if (today > now) set(key, value) } }
    }

    /** When [key]'s entry stops being fresh (0: unknown). */
    fun freshUntil(key: String): Long {
        if (helper == null) return ramMap[key]?.until ?: 0L
        if (keepMetaInMemory) return metaMap[key]?.until ?: 0L
        return runCatching {
            db()?.rawQuery("SELECT until FROM entries WHERE k = ? LIMIT 1", arrayOf(key))?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            } ?: 0L
        }.getOrDefault(0L)
    }

    /** Has the entries findable by the text [field] of their slim form, [length] letters long ([keyWith]). */
    fun indexSlim(field: String, length: Int) {
        runCatching { db()?.execSQL("CREATE INDEX IF NOT EXISTS slim_$field ON entries(${slimField(field, length)})") }
    }

    /** The keys of the entries whose slim form has [value] in [field] (see [indexSlim]). */
    fun keyWith(field: String, value: String): String? = runCatching {
        db()?.rawQuery("SELECT k FROM entries WHERE ${slimField(field, value.length)} = ? LIMIT 1", arrayOf(value))?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    /** The value after "field":" in the JSON kept as the slim form. */
    private fun slimField(field: String, length: Int) = "substr(slim, instr(slim, '\"$field\":\"') + ${field.length + 4}, $length)"

    /** [key]'s slim form, without opening the entry. */
    fun slimOf(key: String): S? {
        if (helper == null) return ramMap[key]?.slim
        if (keepMetaInMemory) return metaMap[key]?.slim
        val dec = slimDecode ?: return null
        return runCatching {
            db()?.rawQuery("SELECT slim FROM entries WHERE k = ? LIMIT 1", arrayOf(key))?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) dec(c.getString(0)) else null
            }
        }.getOrNull()
    }

    fun containsKey(key: String): Boolean {
        if (helper == null) return ramMap.containsKey(key)
        if (keepMetaInMemory) return metaMap.containsKey(key)
        return runCatching {
            db()?.rawQuery("SELECT 1 FROM entries WHERE k = ? LIMIT 1", arrayOf(key))?.use { it.moveToFirst() } == true
        }.getOrDefault(false)
    }

    /** Every entry's key and slim form (a copy). */
    fun slimEntries(): List<Pair<String, S>> =
        if (helper == null) ramMap.entries.map { (k, e) -> k to e.slim }
        else metaMap.entries.map { (k, m) -> k to m.slim }

    /**
     * BitChord Audio: every entry's slim form in turn, read from the database a page at a time
     * and let go of. What a store too big to hold (Song DNA) is looked through with.
     */
    fun forEachSlim(block: (S) -> Unit) {
        val db = db()
        val dec = slimDecode
        if (db == null || dec == null) { slims().forEach(block); return }
        var last = ""
        while (true) {
            val page = ArrayList<String?>(SCAN_PAGE)
            val read = runCatching {
                db.rawQuery("SELECT k, slim FROM entries WHERE k > ? ORDER BY k LIMIT $SCAN_PAGE", arrayOf(last)).use { c ->
                    while (c.moveToNext()) { last = c.getString(0); page += if (c.isNull(1)) null else c.getString(1) }
                }
            }.isSuccess
            for (s in page) if (s != null) runCatching { dec(s) }.getOrNull()?.let(block)
            if (!read || page.size < SCAN_PAGE) return
        }
    }

    /** The slim form of every entry (a copy). */
    fun slims(): List<S> =
        if (helper == null) ramMap.values.map { it.slim }
        else metaMap.values.map { it.slim }

    /** Every entry as JSON, streamed page by page from SQLite (for writing backup JSON). */
    fun jsonEntries(): Sequence<Pair<String, JSONObject>> {
        val db = db() ?: return ramMap.entries.asSequence()
            .mapNotNull { (k, e) -> runCatching { k to JSONObject(inflate(e.blob)) }.getOrNull() }
        return sequence {
            var lastKey: String? = null
            while (true) {
                val page = ArrayList<Pair<String, ByteArray>>(200)
                val sql = if (lastKey == null) {
                    "SELECT k, blob FROM entries ORDER BY k LIMIT 200"
                } else {
                    "SELECT k, blob FROM entries WHERE k > ? ORDER BY k LIMIT 200"
                }
                val args = if (lastKey == null) null else arrayOf(lastKey)
                runCatching {
                    db.rawQuery(sql, args).use { c ->
                        while (c.moveToNext()) page += c.getString(0) to c.getBlob(1)
                    }
                }
                if (page.isEmpty()) break
                for ((k, blob) in page) {
                    lastKey = k
                    val obj = runCatching { JSONObject(inflate(blob)) }.getOrNull() ?: continue
                    yield(k to obj)
                }
                if (page.size < 200) break
            }
        }
    }

    private fun deflate(s: String): ByteArray {
        val input = s.toByteArray(Charsets.UTF_8)
        val d = Deflater(Deflater.DEFAULT_COMPRESSION)
        return try {
            d.setInput(input)
            d.finish()
            val out = ByteArrayOutputStream(maxOf(64, input.size / 4))
            val buf = ByteArray(8 * 1024)
            while (!d.finished()) out.write(buf, 0, d.deflate(buf))
            out.toByteArray()
        } finally {
            d.end()
        }
    }

    private fun inflate(b: ByteArray): String {
        val i = Inflater()
        return try {
            i.setInput(b)
            val out = ByteArrayOutputStream(b.size * 4)
            val buf = ByteArray(8 * 1024)
            while (!i.finished()) {
                val n = i.inflate(buf)
                if (n == 0 && (i.needsInput() || i.needsDictionary())) break
                out.write(buf, 0, n)
            }
            out.toString(Charsets.UTF_8.name())
        } finally {
            i.end()
        }
    }
}

/** Whether an entry kept as good [until] a date is due by [now]; [today]: that date by today's rule, asked only once it has passed. */
internal fun due(until: Long, now: Long, today: () -> Long?): Boolean = when {
    until > now -> false
    until <= 0L -> true
    else -> (today() ?: 0L) <= now
}
