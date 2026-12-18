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
 *   and sent on Wi-Fi, a minute after the change or every 30 minutes).
 * - Operations from the other devices (the Mac) on songs that are only files of Biblioteca are
 *   applied as local likes here. YouTube Music songs need nothing: the Mac likes them in
 *   YouTube Music, and the app reads Liked Music from there.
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
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
        synchronized(this) {
            val before = p.getString(PENDING, "") ?: ""
            p.edit().putString(PENDING, before + o.toString() + "\n").apply()
        }
        soon?.cancel()
        soon = scope.launch {
            delay(60_000)
            if (AppSettings.meteredConnection.value == false) runCatching { sync() }
        }
    }

    suspend fun sync() = lock.withLock {
        val p = prefs ?: return@withLock
        val lib = SeriesCatalog.libraryUrl() ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val dir = lib + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"
        WebDavClient.ensureCollection(dir, user, pass)

        // 1. What was done here: appended to this device's file (read, add, write whole).
        val pending = synchronized(this) { p.getString(PENDING, "") ?: "" }
        if (pending.isNotBlank()) {
            val mine = dir + SeriesCatalog.encodePath("$device.jsonl")
            val existing = WebDavClient.readText(mine, user, pass, 16 * 1024 * 1024).getOrNull() ?: ""
            val text = (if (existing.isEmpty() || existing.endsWith("\n")) existing else existing + "\n") + pending
            val bytes = text.toByteArray()
            val sent = WebDavClient.putFile(mine, bytes.inputStream(), bytes.size.toLong(), "application/x-ndjson", user, pass, overwrite = true)
            if (sent.isSuccess) {
                synchronized(this) {
                    val now = p.getString(PENDING, "") ?: ""
                    p.edit().putString(PENDING, now.removePrefix(pending)).apply()
                }
                TrackLog.d(TAG, "BitChord Likes: ${pending.lines().count { it.isNotBlank() }} changes sent")
            }
        }

        // 2. What the other devices did to songs that are only your files.
        val files = WebDavClient.listFiles(dir, user, pass).getOrNull() ?: return@withLock
        var liked = 0; var unliked = 0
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
                    val path = o.optString("f").takeIf { it.isNotBlank() } ?: continue
                    // A song YouTube Music has is liked there by the Mac: Liked Music brings it.
                    val fileId = LibraryLinks.fileIdOf(path) ?: continue
                    if (LibraryLinks.youTubeIdsOf(fileId).isNotEmpty() || o.optString("y").length == 11) continue
                    val song = LibraryLinks.songFor(fileId) ?: continue
                    val isLiked = LocalLikes.liked.value.containsKey(song.videoId)
                    if (o.optString("op") == "like" && !isLiked && !LikedMusicCache.wasUnliked(song.videoId)) {
                        LocalLikes.setLocal(song, true); liked++
                    } else if (o.optString("op") == "unlike" && isLiked) {
                        LocalLikes.setLocal(song, false); unliked++
                    }
                }
            } finally {
                applying = false
            }
            p.edit().putString("stamp:$name", stamp).putLong("at:$name", last).apply()
        }
        if (liked + unliked > 0) TrackLog.d(TAG, "BitChord Likes: $liked liked and $unliked un-liked here from the other devices")
    }
}
