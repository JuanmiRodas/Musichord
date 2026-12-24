package com.music.bitchord.data.webdav

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.names.OfficialNames
import com.music.bitchord.data.sources.JapaneseReading
import com.music.bitchord.data.text.NameText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BitChord Audio: the names of the library — its songs, artists and albums — in a small database of
 * their own, for the list shown while you type. It is asked at every letter, so it answers from the
 * file and nothing of it stays in memory. Made again, in the background, when the library changes.
 */
object TypedNames {

    private const val TAG = "BitChord"
    private const val DB = "typed_names.db"

    /** What the rows are made with: another number makes them all again. */
    private const val MADE = 1
    private const val BATCH = 1_000

    const val SONG = 0
    const val ARTIST = 1
    const val ALBUM = 2

    /** [id]: the file of a song; [songs]: how many the artist or album has. */
    class Row(val name: String, val artist: String, val id: String?, val songs: Int, val rank: Int)

    @Volatile private var helper: Helper? = null
    @Volatile private var prefs: SharedPreferences? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val making = AtomicBoolean(false)

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE names (made INTEGER, kind INTEGER, words TEXT, more TEXT, sounds TEXT, japanese INTEGER, " +
                    "songs INTEGER, name TEXT, artist TEXT, id TEXT)",
            )
            db.execSQL("CREATE INDEX names_kind ON names(made, kind)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    fun init(context: Context) {
        helper = Helper(context.applicationContext)
        prefs = context.applicationContext.getSharedPreferences("bitchord_typed_names", Context.MODE_PRIVATE)
    }

    /** The run whose rows are whole, or 0 while there is none. */
    private fun current(): Int = prefs?.getInt("made", 0) ?: 0

    /** The [kind] names that answer [query], best first; null while they were never made. */
    fun find(query: TypedQuery, kind: Int, limit: Int): List<Row>? {
        val made = current().takeIf { it > 0 } ?: return null
        if (query.isEmpty) return emptyList()
        val sql = query.sql()
        return runCatching {
            val out = ArrayList<Row>(limit)
            helper?.readableDatabase?.rawQuery(
                "SELECT name, artist, id, songs, ${sql.rank} AS place FROM names WHERE made = $made AND kind = $kind AND ${sql.where} " +
                    "ORDER BY place, songs DESC, length(words) LIMIT $limit",
                (sql.rankArgs + sql.whereArgs).toTypedArray(),
            )?.use { c -> while (c.moveToNext()) out += Row(c.getString(0), c.getString(1).orEmpty(), c.getString(2), c.getInt(3), c.getInt(4)) }
            out
        }.onFailure { TrackLog.w(TAG, "typed names: not read: ${it.message}") }.getOrNull()
    }

    /** Makes them again if the library is another one than they were made from. */
    fun refresh() {
        val library = LibraryIndex.signature()?.let { "$MADE|$it" } ?: return
        if (prefs?.getString("of", null) == library || !making.compareAndSet(false, true)) return
        scope.launch {
            try { make(library) } catch (e: Exception) { TrackLog.w(TAG, "typed names: not made: ${e.message}") } finally { making.set(false) }
        }
    }

    private class Album(val name: String, var songs: Int, val by: LinkedHashSet<String>)
    private class Artist(val name: String, var songs: Int)

    private fun make(library: String) {
        val db = helper?.writableDatabase ?: return
        val started = System.currentTimeMillis()
        // The readings, without which a Japanese title is only found in Japanese.
        if (JapaneseReading.tokenizerNow() == null) return
        val made = current() + 1
        db.delete("names", "made != ?", arrayOf("${current()}"))
        val artists = LinkedHashMap<String, Artist>()
        val albums = LinkedHashMap<String, Album>()
        val seen = HashSet<Long>()
        val batch = ArrayList<Array<Any?>>(BATCH)
        var rows = 0
        fun flush() {
            if (batch.isEmpty()) return
            db.beginTransaction()
            try {
                db.compileStatement("INSERT INTO names VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").use { st ->
                    for (r in batch) {
                        r.forEachIndexed { i, v -> when (v) { null -> st.bindNull(i + 1); is Int -> st.bindLong(i + 1, v.toLong()); else -> st.bindString(i + 1, v.toString()) } }
                        st.executeInsert()
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            rows += batch.size
            batch.clear()
        }
        fun add(kind: Int, name: String, artist: String, more: String, songs: Int, id: String?) {
            val t = TypedText.of(name, more)
            batch += arrayOf(made, kind, t.words, t.more, t.sounds, if (t.japanese) 1 else 0, songs, name, artist, id)
            if (batch.size >= BATCH) flush()
        }
        fun official(kind: OfficialNames.Kind, name: String, artist: String?): String =
            OfficialNames.get(kind, name, artist)?.takeIf { it.source.official }?.latin.orEmpty()
        LibraryIndex.scan { s ->
            for (name in com.music.bitchord.data.OwnLibrary.namesIn(s.artist)) {
                if (WebDavRepository.named(name)) artists.getOrPut(NameText.key(name).ifEmpty { name }) { Artist(name, 0) }.songs++
            }
            val album = s.albumName?.trim()?.takeIf { it.isNotEmpty() && WebDavRepository.named(it) && !WebDavRepository.discFolder(it) }
            if (album != null) albums.getOrPut(NameText.key(album).ifEmpty { album }) { Album(album, 0, LinkedHashSet()) }.let { a ->
                a.songs++
                if (a.by.size < 3) a.by += s.artist
            }
            val same = (NameText.key(s.title).hashCode().toLong() shl 32) xor (NameText.key(s.artist).hashCode().toLong() and 0xffffffffL)
            if (seen.add(same)) add(SONG, s.title, s.artist, "${s.artist} ${official(OfficialNames.Kind.TITLE, s.title, s.artist)}".trim(), 1, s.videoId)
            true
        }
        for (a in artists.values) add(ARTIST, a.name, "", official(OfficialNames.Kind.ARTIST, a.name, null), a.songs, null)
        for (a in albums.values) add(ALBUM, a.name, a.by.first(), a.by.joinToString(" "), a.songs, null)
        flush()
        prefs?.edit()?.putInt("made", made)?.putString("of", library)?.commit()
        db.delete("names", "made != ?", arrayOf("$made"))
        TrackLog.d(TAG, "typed names: $rows made (${artists.size} artists, ${albums.size} albums) in ${System.currentTimeMillis() - started} ms")
    }
}
