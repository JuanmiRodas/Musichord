package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: likes reviewed on the Mac (Spotify's likes matched to the library, songs the
 * review marked liked) brought into the app's likes — `Biblioteca/.bitchord-library/likes-import.json`
 * (LIBRARY_LINK.md, «likes-import»):
 *
 * ```
 * { "version": 1, "updated": <ms>, "likes": [ {
 *     "key": "spotify:track:…",      // stable id of the like (applied once)
 *     "f": "Artist/Album/01 - ….m4a",  // the file in Biblioteca, when there is one
 *     "id": "<BITCHORD_ID>",           // optional
 *     "y": "<YouTube Music videoId>",  // the song in YouTube Music, when there is one
 *     "t": "…", "a": "…", "l": "…", "s": 186.9, "from": "spotify"
 * } ] }
 * ```
 *
 * Each like is applied once: liked in YouTube Music when it has a YouTube song (one at a
 * time, 4 s apart, on Wi-Fi), with your file tied to it; a local like on your file when
 * YouTube Music hasn't the song. A song you un-liked in the app is left alone. The file is
 * read again only when pCloud's size or date for it changes.
 */
object LikesImport {

    private const val TAG = "BitChord"
    private const val PATH = ".bitchord-library/likes-import.json"
    private const val PREFS = "bitchord_likes_import"
    private const val YT_PAUSE_MS = 4_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    @Volatile private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        scope.launch {
            delay(90_000)
            while (true) {
                if (AppSettings.meteredConnection.value == false) runCatching { run() }
                delay(30 * 60_000L)
            }
        }
    }

    /** Reads the file when pCloud has a new one, and applies the likes not applied yet. */
    suspend fun run(force: Boolean = false) = lock.withLock {
        val p = prefs ?: return@withLock
        val lib = SeriesCatalog.libraryUrl() ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val folder = lib + SeriesCatalog.encodePath(PATH.substringBeforeLast('/')) + "/"
        val entry = WebDavClient.listFiles(folder, user, pass).getOrNull()
            ?.firstOrNull { it.displayName == PATH.substringAfterLast('/') } ?: return@withLock
        val stamp = "${entry.size}|${entry.modified}"
        if (!force && p.getString("stamp", null) == stamp && p.getBoolean("done", false)) return@withLock
        val text = WebDavClient.readText(lib + SeriesCatalog.encodePath(PATH), user, pass, 8 * 1024 * 1024)
            .onFailure { TrackLog.w(TAG, "likes import: reading it failed: ${it.message}") }
            .getOrNull() ?: return@withLock
        val likes = runCatching { JSONObject(text).optJSONArray("likes") }.getOrNull() ?: run {
            TrackLog.w(TAG, "likes import: not readable (${text.length} chars)")
            return@withLock
        }
        p.edit().putString("stamp", stamp).putBoolean("done", false).apply()
        var onYouTube = 0; var local = 0; var already = 0; var unliked = 0; var nowhere = 0; var failed = 0
        val liked = LikedMusicCache.likedIds.value
        for (i in 0 until likes.length()) {
            val o = likes.optJSONObject(i) ?: continue
            val key = o.optString("key").ifBlank { o.optString("f").ifBlank { o.optString("y") } }.takeIf { it.isNotBlank() } ?: continue
            if (p.getBoolean("k:$key", false)) continue
            val file = fileSongOf(o)
            val yt = o.optString("y").takeIf { it.length == 11 }
                ?: file?.let { LibraryLinks.youTubeIdsOf(it.videoId).firstOrNull() }
            when {
                (yt != null && LikedMusicCache.wasUnliked(yt)) || (file != null && LikedMusicCache.wasUnliked(file.videoId)) -> unliked++
                yt != null && yt in liked -> {
                    already++
                    file?.let { LocalLikes.link(it, songOf(o, yt)) }
                }
                yt != null -> {
                    // Wi-Fi only, one at a time: a request per like to YouTube.
                    if (AppSettings.meteredConnection.value != false) return@withLock
                    val ok = YtMusicRepository.rate(yt, LikeStatus.LIKE).isSuccess
                    if (!ok) { failed++; delay(YT_PAUSE_MS); continue }
                    onYouTube++
                    file?.let { LocalLikes.link(it, songOf(o, yt)) }
                    delay(YT_PAUSE_MS)
                }
                file != null -> {
                    if (LocalLikes.liked.value.containsKey(file.videoId)) already++ else { LocalLikes.setLocal(file, true); local++ }
                }
                else -> nowhere++
            }
            p.edit().putBoolean("k:$key", true).apply()
        }
        p.edit().putBoolean("done", true).apply()
        TrackLog.d(
            TAG,
            "likes import: $onYouTube liked in YouTube Music, $local liked here (your files), $already liked already, " +
                "$unliked left alone (you un-liked them), $nowhere with neither a file nor a YouTube song, $failed failed (tried again later)",
        )
    }

    private fun fileSongOf(o: JSONObject): Song? {
        o.optString("id").takeIf { it.isNotBlank() }?.let { LibraryLinks.songFor("id:$it") }?.let { return it }
        val path = o.optString("f").takeIf { it.isNotBlank() } ?: return null
        LibraryLinks.fileIdOf(path)?.let { LibraryLinks.songFor(it) }?.let { return it }
        val url = SeriesCatalog.libraryFileUrl(path) ?: return null
        return WebDavConfig.songFor(url, o.optString("l").takeIf { it.isNotBlank() }).copy(
            title = o.optString("t").ifBlank { path.substringAfterLast('/').substringBeforeLast('.') },
            artist = o.optString("a"),
        )
    }

    private fun songOf(o: JSONObject, yt: String) = Song(
        videoId = yt,
        title = o.optString("t"),
        artist = o.optString("a"),
        thumbnailUrl = "https://i.ytimg.com/vi/$yt/hqdefault.jpg",
        albumName = o.optString("l").takeIf { it.isNotBlank() },
    )
}
