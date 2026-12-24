package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: «Historial de Me gusta» — every like and un-like the app made or saw, with
 * where it came from (this phone, the Mac, the Mac's import of Spotify's likes, YouTube Music
 * outside the app, a backup). Kept on the phone only, the newest [MAX] of them, in a small
 * file read when the screen opens. Each entry is in the log too.
 */
object LikeHistory {

    private const val TAG = "BitChord"
    private const val FILE = "like_history.jsonl"
    private const val MAX = 1000

    enum class Op { LIKE, UNLIKE }

    enum class From {
        /** A heart tapped in this app. */
        PHONE,
        /** BitChord Likes from the Mac (liked or un-liked there). */
        MAC,
        /** YouTube Music seen by the Mac (BitChord Likes, via "ytm"). */
        MAC_YOUTUBE,
        /** The Mac's likes-import (Spotify's likes, the reviewer). */
        IMPORT,
        /** New in YouTube's Liked Music without any of the above: another app, the website. */
        YOUTUBE,
        /** Un-liked here and still listed by YouTube: un-liked there again. */
        UNLIKED_AGAIN,
        /** pCloud's backup of this phone's likes. */
        BACKUP,
        /** Another device's BitChord Likes. */
        OTHER;

        companion object {
            /** The origin of a BitChord Likes line, by its `via` and the file it is in. */
            fun of(via: String?, file: String): From = when {
                via == "ytm" -> MAC_YOUTUBE
                via == "import" -> IMPORT
                via == "mac" || file.startsWith("mac") -> MAC
                else -> OTHER
            }
        }
    }

    data class Entry(val at: Long, val op: Op, val title: String, val artist: String, val from: From, val detail: String?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("LikeHistory"))
    @Volatile private var file: File? = null
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    @Volatile private var loaded = false

    /** Newest first; empty until [load]. */
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    fun init(context: Context) {
        if (file == null) file = File(context.filesDir, FILE)
    }

    fun add(op: Op, song: Song, from: From, detail: String? = null) = add(op, song.title, song.artist, from, detail)

    fun add(op: Op, title: String, artist: String, from: From, detail: String? = null) {
        val e = Entry(System.currentTimeMillis(), op, title, artist, from, detail)
        TrackLog.d(TAG, "like history: ${if (op == Op.LIKE) "liked" else "un-liked"} '$title' · $artist — from ${from.name.lowercase()}${detail?.let { " ($it)" } ?: ""}")
        if (loaded) _entries.value = (listOf(e) + _entries.value).take(MAX)
        val f = file ?: return
        scope.launch {
            synchronized(this@LikeHistory) {
                runCatching {
                    f.appendText(JSONObject().put("at", e.at).put("op", op.name).put("t", title).put("a", artist)
                        .put("from", from.name).apply { detail?.let { put("d", it) } }.toString() + "\n")
                    // Trimmed now and then, not at every line.
                    if (f.length() > 400_000) {
                        val keep = f.readLines().takeLast(MAX)
                        f.writeText(keep.joinToString("\n", postfix = "\n"))
                    }
                }
            }
        }
    }

    /** Entries since [since], newest first — read from the file when not loaded yet (background use only). */
    fun recent(since: Long): List<Entry> {
        if (!loaded) readNow()
        return _entries.value.takeWhile { it.at >= since }
    }

    /** Reads the file for the screen (once). */
    fun load() {
        if (loaded) return
        scope.launch { readNow() }
    }

    private fun readNow() {
        if (loaded) return
        val f = file ?: return
        run {
            val list = synchronized(this@LikeHistory) {
                runCatching { if (f.isFile) f.readLines() else emptyList() }.getOrDefault(emptyList())
            }.takeLast(MAX).mapNotNull { line ->
                runCatching {
                    val o = JSONObject(line)
                    Entry(
                        at = o.getLong("at"),
                        op = Op.valueOf(o.getString("op")),
                        title = o.optString("t"),
                        artist = o.optString("a"),
                        from = runCatching { From.valueOf(o.getString("from")) }.getOrDefault(From.OTHER),
                        detail = o.optString("d").takeIf { it.isNotBlank() },
                    )
                }.getOrNull()
            }.asReversed()
            _entries.value = list
            loaded = true
        }
    }
}
