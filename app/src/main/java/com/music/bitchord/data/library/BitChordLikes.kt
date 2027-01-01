package com.music.bitchord.data.library

import android.content.Context
import android.os.Build
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * BitChord Audio: BitChord Likes, the master list of liked songs shared by the phone and the Mac
 * (LIBRARY_LINK.md, «BitChord Likes»): `Biblioteca/.bitchord-library/likes/<device>.jsonl`, one
 * append-only file per device; the latest operation per song wins.
 *
 * - Every like and un-like made here is added to `likes/phone-<model>.jsonl` (kept in a queue
 *   and sent a few seconds after the change, on any connection: only the new lines travel,
 *   added at the end of the file through pCloud's API; on Wi-Fi, the whole file is written
 *   again when that fails). Each line names every id of the recording (`ids`), so the Mac
 *   knows it whichever copy it liked.
 * - Operations from the other devices (the Mac) go to the one list of likes ([LikeBook]), which
 *   goes by the dates: a like later than an un-like made here brings the song back, an older one
 *   doesn't.
 */
object BitChordLikes {

    private const val TAG = "BitChord"
    private const val DIR = ".bitchord-library/likes/"
    private const val PREFS = "bitchord_likes_master"
    private const val PENDING = "pending"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("BitChordLikes"))
    private val lock = Mutex()
    @Volatile private var prefs: android.content.SharedPreferences? = null
    private var soon: Job? = null
    /** BitChord Audio: what this phone has sent, kept here too: what the server's file lacks is put back in it. */
    @Volatile private var kept: java.io.File? = null

    private val device: String
        get() = "phone-" + (Build.MODEL ?: "android").lowercase().replace(Regex("[^a-z0-9_-]+"), "_")

    fun init(context: Context) {
        if (prefs != null) return
        LikeHistory.init(context)
        kept = java.io.File(context.filesDir, "bitchord_likes_sent.jsonl")
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // BitChord Audio: what was waiting for a connection goes as soon as there is one.
        scope.launch {
            AppSettings.meteredConnection.collect { metered ->
                if (metered != null && !prefs?.getString(PENDING, "").isNullOrBlank()) {
                    delay(5_000)
                    runCatching { send() }.onFailure { TrackLog.w(TAG, "BitChord Likes: not sent yet: ${it.message}") }
                }
            }
        }
        scope.launch {
            delay(120_000)
            while (true) {
                if (AppSettings.meteredConnection.value == false) runCatching { sync() }
                    .onFailure { TrackLog.w(TAG, "BitChord Likes: ${it.message}") }
                delay(30 * 60_000L)
            }
        }
    }

    /** A like or un-like made here ([song]: a YouTube song or one of your files). */
    fun record(song: Song, like: Boolean) {
        val p = prefs ?: return
        val id = song.videoId
        val o = JSONObject().put("at", System.currentTimeMillis()).put("op", if (like) "like" else "unlike").put("via", "phone")
        val rec = LibraryLinks.recFor(id)?.takeUnless { LibraryLinks.isOtherArtist(it.artist, song.artist) }
        when {
            LocalLikes.isYouTubeId(id) -> o.put("y", id).put("key", rec?.id ?: "y:$id")
            rec != null -> o.put("f", rec.file).put("key", rec.id)
            else -> return // Not a file of Biblioteca nor a YouTube song (an old copy): nothing to share.
        }
        song.title.takeIf { it.isNotBlank() }?.let { o.put("t", it) }
        song.artist.takeIf { it.isNotBlank() }?.let { o.put("a", it) }
        song.albumName?.let { o.put("l", it) }
        // BitChord Audio: every id of the recording (song-links), so an un-like of one copy is
        // known for the copy the Mac liked too.
        val ids = (setOf(id) + runCatching { LibraryLinks.membersOf(id, song) }.getOrDefault(emptySet()))
            .filterNot(LibraryLinks::isReference)
        if (ids.size > 1) o.put("ids", org.json.JSONArray(ids.toList()))
        synchronized(this) {
            val before = p.getString(PENDING, "") ?: ""
            p.edit().putString(PENDING, before + o.toString() + "\n").apply()
        }
        LikeHistory.add(if (like) LikeHistory.Op.LIKE else LikeHistory.Op.UNLIKE, song, LikeHistory.From.PHONE)
        // BitChord Audio: to the sync server too, once one is set up.
        SyncServer.queue(o)
        soon?.cancel()
        soon = scope.launch {
            delay(5_000)
            // BitChord Audio: on any connection (it is a line or two); was a minute later, on Wi-Fi only.
            if (AppSettings.meteredConnection.value != null) runCatching { send() }
                .onFailure { TrackLog.w(TAG, "BitChord Likes: not sent yet: ${it.message}") }
        }
    }

    /**
     * BitChord Audio: what was done here, added to this device's file. Through pCloud's API
     * only the new lines go up; when that can't be done, the file is read and written whole —
     * on Wi-Fi only, since it grows with every like.
     */
    private suspend fun send() = sendLock.withLock {
        val p = prefs ?: return@withLock
        val pending = synchronized(this) { p.getString(PENDING, "") ?: "" }
        if (pending.isBlank()) return@withLock
        val lib = SeriesCatalog.libraryUrl() ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val dir = lib + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"
        val mine = dir + SeriesCatalog.encodePath("$device.jsonl")
        val count = pending.lines().count { it.isNotBlank() }
        // pCloud refuses file_open to this app's session (2003 «Access denied»): once refused,
        // not asked again this run.
        val appended = if (appendRefused) Result.failure(IllegalStateException("refused before")) else
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                com.music.bitchord.data.webdav.PcloudApiBridge.append(mine, pending.toByteArray())
            }.onFailure { if ("2003" in it.message.orEmpty()) appendRefused = true }
        val sent = if (appended.isSuccess) {
            TrackLog.d(TAG, "BitChord Likes: $count changes added to $device.jsonl (pCloud API, only the new lines)")
            true
        } else {
            TrackLog.d(TAG, "BitChord Likes: adding through pCloud's API failed (${appended.exceptionOrNull()?.message})")
            // On any connection: the file is some tens of KB.
            WebDavClient.ensureCollection(dir, user, pass)
            // BitChord Audio: empty only when the folder says there is no such file: a read that failed
            // passed for an empty file, and the new lines were written over all the older ones.
            val listed = WebDavClient.listFiles(dir, user, pass).getOrThrow()
            val existing = if (listed.none { it.displayName == "$device.jsonl" }) "" else
                WebDavClient.readText(mine, user, pass, 16 * 1024 * 1024).getOrThrow()
            // And what was sent before and isn't in the copy read (an older one) goes again.
            val there = existing.lineSequence().toHashSet()
            val lost = kept?.takeIf { it.exists() }?.readLines().orEmpty().filter { it.isNotBlank() && it !in there }
            if (lost.isNotEmpty()) TrackLog.d(TAG, "BitChord Likes: ${lost.size} changes sent before weren't in the file read — put back")
            val text = (if (existing.isEmpty() || existing.endsWith("\n")) existing else existing + "\n") +
                lost.joinToString("") { it + "\n" } + pending
            val bytes = text.toByteArray()
            WebDavClient.putFile(mine, bytes.inputStream(), bytes.size.toLong(), "application/x-ndjson", user, pass, overwrite = true)
                .isSuccess.also { if (it) TrackLog.d(TAG, "BitChord Likes: $count changes sent (file written whole)") }
        }
        if (sent) synchronized(this) {
            runCatching { kept?.appendText(pending) }.onFailure { TrackLog.w(TAG, "BitChord Likes: not kept here: ${it.message}") }
            val now = p.getString(PENDING, "") ?: ""
            p.edit().putString(PENDING, now.removePrefix(pending)).apply()
        }
    }

    /**
     * BitChord Audio: one operation made on another device (a line of its BitChord Likes file,
     * or one the sync server passed on). [source] names where it came from. Only [LikeBook]
     * decides what it changes, by the dates.
     */
    internal fun applyOther(o: JSONObject, at: Long, source: String) = LikeBook.other(o, at, source)

    private val sendLock = Mutex()
    @Volatile private var appendRefused = false

    suspend fun sync() = lock.withLock {
        val p = prefs ?: return@withLock
        val lib = SeriesCatalog.libraryUrl() ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val dir = lib + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"

        // 1. What was done here, added to this device's file (see [send]).
        runCatching { send() }.onFailure { TrackLog.w(TAG, "BitChord Likes: not sent yet: ${it.message}") }

        // 2. What the other devices did. Left for later until the one list of likes is there to take it.
        if (!LikeBook.leads) return@withLock
        val files = WebDavClient.listFiles(dir, user, pass).getOrNull() ?: return@withLock
        for (entry in files) {
            val name = entry.displayName
            if (!name.endsWith(".jsonl") || name == "$device.jsonl") continue
            val stamp = "${entry.size}|${entry.modified}"
            if (p.getString("stamp:$name", null) == stamp) continue
            val text = WebDavClient.readText(dir + SeriesCatalog.encodePath(name), user, pass, 16 * 1024 * 1024).getOrNull() ?: continue
            val cursor = p.getLong("at:$name", 0L)
            var last = cursor
            for (l in text.lineSequence()) {
                val o = runCatching { JSONObject(l) }.getOrNull() ?: continue
                val at = o.optLong("at")
                if (at <= cursor) continue
                last = maxOf(last, at)
                applyOther(o, at, name)
            }
            p.edit().putString("stamp:$name", stamp).putLong("at:$name", last).apply()
        }
    }
}
