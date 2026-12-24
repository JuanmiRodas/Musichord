package com.music.bitchord.data.sources

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.music.bitchord.data.JobCost
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BitChord Audio: the readings [JapaneseReading] has worked out, kept on the phone: a title is read
 * in the dictionary once, not once each time the app opens. With them the dictionary (32 MB in
 * memory) is only opened for a name never seen before.
 */
internal class ReadingStore(context: Context) {

    /** [ROMAJI]: the text in romaji; [WORDS]: a name's words, one by one. */
    enum class Kind { ROMAJI, WORDS }

    private class Helper(context: Context) : SQLiteOpenHelper(context, "japanese_readings.db", null, MADE) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE readings (t TEXT NOT NULL, kind INTEGER NOT NULL, r TEXT NOT NULL, PRIMARY KEY (t, kind)) WITHOUT ROWID")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS readings")
            onCreate(db)
        }
    }

    private val helper = Helper(context.applicationContext)
    private val waiting = ConcurrentHashMap<Pair<String, Kind>, String>()
    private val writing = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + JobCost("ReadingStore"))

    /** Whether there are readings kept from another time. */
    val filled: Boolean = runCatching {
        helper.readableDatabase.rawQuery("SELECT 1 FROM readings LIMIT 1", null).use { it.moveToFirst() }
    }.getOrDefault(false)

    fun get(text: String, kind: Kind): String? = waiting[text to kind] ?: runCatching {
        helper.readableDatabase.rawQuery("SELECT r FROM readings WHERE t = ? AND kind = ${kind.ordinal}", arrayOf(text)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    /** Kept with the others of the next seconds, in one go. */
    fun put(text: String, kind: Kind, reading: String) {
        if (text.length > MAX_CHARS) return
        waiting[text to kind] = reading
        if (writing.compareAndSet(false, true)) scope.launch {
            delay(3_000)
            writing.set(false)
            runCatching { write() }.onFailure { TrackLog.w("BitChord", "readings: not kept: ${it.message}") }
        }
    }

    @Synchronized
    internal fun write() {
        val batch = waiting.toMap()
        if (batch.isEmpty()) return
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement("INSERT OR REPLACE INTO readings VALUES (?, ?, ?)").use { st ->
                for ((k, r) in batch) {
                    st.bindString(1, k.first); st.bindLong(2, k.second.ordinal.toLong()); st.bindString(3, r)
                    st.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        batch.forEach { (k, r) -> waiting.remove(k, r) }
    }

    private companion object {
        /** Raised when names are read in another way ([JapaneseReading], [TrackMatcher.romajiOf]): all are read again. */
        const val MADE = 1

        /** A title or a name, not a page of text. */
        const val MAX_CHARS = 300
    }
}
