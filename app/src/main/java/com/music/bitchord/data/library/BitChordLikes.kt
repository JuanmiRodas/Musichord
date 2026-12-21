package com.music.bitchord.data.library

import android.content.Context
import android.os.Build
import com.music.bitchord.data.LikedMusicCache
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
 * - Operations from the other devices (the Mac) on songs that are only files of Biblioteca are
 *   applied as local likes here. YouTube Music songs need nothing: the Mac likes them in
 *   YouTube Music, and the app reads Liked Music from there. A like from another device later
 *   than an un-like made here brings the song back (the only way besides a like in the app).
 */
object BitChordLikes {

    private const val TAG = "BitChord"
    private const val DIR = ".bitchord-library/likes/"
    private const val PREFS = "bitchord_likes_master"
    private const val PENDING = "pending"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var applying = false
    private var soon: Job? = null

    private val device: String
        get() = "phone-" + (Build.MODEL ?: "android").lowercase().replace(Regex("[^a-z0-9_-]+"), "_")

    fun init(context: Context) {
        if (prefs != null) return
        LikeHistory.init(context)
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
        if (applying) return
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
            .filterNot { Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(it) }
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
            val existing = WebDavClient.readText(mine, user, pass, 16 * 1024 * 1024).getOrNull() ?: ""
            val text = (if (existing.isEmpty() || existing.endsWith("\n")) existing else existing + "\n") + pending
            val bytes = text.toByteArray()
            WebDavClient.putFile(mine, bytes.inputStream(), bytes.size.toLong(), "application/x-ndjson", user, pass, overwrite = true)
                .isSuccess.also { if (it) TrackLog.d(TAG, "BitChord Likes: $count changes sent (file written whole)") }
        }
        if (sent) synchronized(this) {
            val now = p.getString(PENDING, "") ?: ""
            p.edit().putString(PENDING, now.removePrefix(pending)).apply()
        }
    }

    enum class Applied { LIKED, UNLIKED, BACK, NOTHING }

    /**
     * BitChord Audio: one operation made on another device (a line of its BitChord Likes file,
     * or one the sync server passed on), applied here. [source] names where it came from.
     */
    internal fun applyOther(o: JSONObject, at: Long, source: String): Applied {
        LikeBook.other(o, at, source)
        if (LikeBook.leads) return Applied.NOTHING // It decides, by the dates.
        var result = Applied.NOTHING
        // A like made there later than an un-like made here brings the song back here — every
        // id it names, and every id of its recording. Not a `via: "ytm"` line: that only
        // mirrors what YouTube Music listed (an un-like that hadn't reached it yet), which this
        // phone reads from YouTube itself.
        if (o.optString("op") == "like" && o.optString("via") != "ytm") {
            val ids = HashSet<String>()
            o.optJSONArray("ids")?.let { a -> for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let(ids::add) }
            o.optString("y").takeIf { it.length == 11 }?.let { ids += it; ids += LibraryLinks.membersOf(it) }
            o.optString("f").takeIf { it.isNotBlank() }?.let(LibraryLinks::fileIdOf)?.let { ids += it; ids += LibraryLinks.membersOf(it) }
            val back = LikedMusicCache.likedLaterAt(ids, at, source.removeSuffix(".jsonl"))
            if (back.isNotEmpty()) {
                result = Applied.BACK
                LikeHistory.add(LikeHistory.Op.LIKE, o.optString("t"), o.optString("a"), LikeHistory.From.of(o.optString("via"), source))
            }
        }
        val path = o.optString("f").takeIf { it.isNotBlank() } ?: return result
        // A song YouTube Music has is liked there by the Mac: Liked Music brings it.
        val fileId = LibraryLinks.fileIdOf(path) ?: return result
        if (LibraryLinks.youTubeIdsOf(fileId).isNotEmpty() || o.optString("y").length == 11) return result
        val song = LibraryLinks.songFor(fileId) ?: return result
        val isLiked = LocalLikes.liked.value.containsKey(song.videoId)
        val wasApplying = applying
        applying = true
        try {
            if (o.optString("op") == "like" && !isLiked && !LikedMusicCache.wasUnliked(song.videoId)) {
                LocalLikes.setLocal(song, true)
                LikeHistory.add(LikeHistory.Op.LIKE, song, LikeHistory.From.of(o.optString("via"), source))
                return Applied.LIKED
            } else if (o.optString("op") == "unlike" && isLiked) {
                LocalLikes.setLocal(song, false)
                LikeHistory.add(LikeHistory.Op.UNLIKE, song, LikeHistory.From.of(o.optString("via"), source))
                return Applied.UNLIKED
            }
        } finally {
            applying = wasApplying
        }
        return result
    }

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

        // 2. What the other devices did to songs that are only your files.
        val files = WebDavClient.listFiles(dir, user, pass).getOrNull() ?: return@withLock
        var liked = 0; var unliked = 0; var again = 0
        for (entry in files) {
            val name = entry.displayName
            if (!name.endsWith(".jsonl") || name == "$device.jsonl") continue
            val stamp = "${entry.size}|${entry.modified}"
            if (p.getString("stamp:$name", null) == stamp) continue
            val text = WebDavClient.readText(dir + SeriesCatalog.encodePath(name), user, pass, 16 * 1024 * 1024).getOrNull() ?: continue
            val cursor = p.getLong("at:$name", 0L)
            var last = cursor
            applying = true
            try {
                for (line in text.lineSequence()) {
                    val o = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    val at = o.optLong("at")
                    if (at <= cursor) continue
                    last = maxOf(last, at)
                    when (applyOther(o, at, name)) {
                        Applied.LIKED -> liked++
                        Applied.UNLIKED -> unliked++
                        Applied.BACK -> again++
                        Applied.NOTHING -> {}
                    }
                }
            } finally {
                applying = false
            }
            p.edit().putString("stamp:$name", stamp).putLong("at:$name", last).apply()
        }
        if (liked + unliked + again > 0) TrackLog.d(TAG, "BitChord Likes: $liked liked and $unliked un-liked here from the other devices; $again un-likes undone by a later like there")
    }
}
