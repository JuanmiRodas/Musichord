package com.music.bitchord.data.covers

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.PlaylistPageCache
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.edits.TagWriter
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.Downloads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: covers of downloaded songs, kept on the phone and used in
 * every list, so they show offline. Lists ask for a cover by its web address
 * (a different size per screen); [key] reduces any of those to the picture
 * itself, and [Interceptor] answers with the copy kept here when there is one —
 * online too, which is quicker and saves data.
 *
 * [sweep] fills them in for every downloaded song, always with the picture its
 * address gives, and writes the cover into the downloaded file itself when the
 * file has none. The picture kept beside a download is not used for this: a
 * download made from your own file has that file's cover, not the address's,
 * and kept under the address it hid the real one everywhere, even when picked.
 */
object OfflineCovers {

    private const val TAG = "BitChord"
    private var dir: File? = null
    private val loaded = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val have = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("OfflineCovers"))
    @Volatile private var job: Job? = null
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        val d = File(context.filesDir, "offline-art").apply { mkdirs() }
        dir = d
        prefs = context.getSharedPreferences("bitchord_offline_covers", Context.MODE_PRIVATE)
        scope.launch {
            d.list()?.forEach { have += it.removeSuffix(".jpg") }
            loaded.complete(Unit)
        }
    }

    /** Pictures let go of in this run ([forget]): the same address must be loaded again. */
    private val forgotten = ConcurrentHashMap.newKeySet<String>()

    /**
     * The copy kept of [url] dropped, for a cover just picked: what is drawn is then the
     * picture picked, from its address. [sweep] keeps it again. One already known to be its
     * address's own is left.
     */
    fun forget(url: String) {
        if (!url.startsWith("http")) return
        val n = name(url)
        if (prefs?.getBoolean(CHECKED + n, false) == true || !have.remove(n)) return
        dir?.let { File(it, "$n.jpg").delete() }
        forgotten += n
    }

    /** Once: the same for the covers picked before this was put right. */
    suspend fun forgetPicks(urls: Collection<String>) {
        if (urls.isEmpty()) return
        kotlinx.coroutines.withTimeoutOrNull(20_000) { loaded.await() } ?: return
        val p = prefs ?: return
        if (p.getBoolean(PICKS_DONE, false)) return
        val before = have.size
        urls.toSet().forEach(::forget)
        p.edit().putBoolean(PICKS_DONE, true).apply()
        TrackLog.d(TAG, "covers: ${before - have.size} kept copies of picked covers let go of, to load the real ones")
    }

    private const val REAL = "#picked"

    /** [url] always from its address, never the copy kept here: what the cover picker offers. */
    fun real(url: String): String = if (url.startsWith("http") && '#' !in url) url + REAL else url

    /** [url] for a view to load: told apart from before when its kept copy was let go of. */
    fun fresh(url: String): String =
        if (url.startsWith("http") && name(url) in forgotten) real(url) else url

    /** Marks a kept copy known to be its address's own picture. */
    private const val CHECKED = "checked:"
    private const val PICKS_DONE = "picks-reloaded"

    private val YT_IMG_REGEX = Regex("""ytimg\.com/vi(?:_webp)?/([A-Za-z0-9_-]{6,})/""")

    /** The picture behind [url], whatever size it was asked at. */
    fun key(url: String): String {
        val u = url.trim().substringBefore('#')
        YT_IMG_REGEX.find(u)?.let { return "yt:" + it.groupValues[1] }
        if ("googleusercontent.com" in u || "ggpht.com" in u) return u.substringBefore('=').substringBefore('?')
        return u
    }

    private fun name(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(key(url).toByteArray()).joinToString("") { "%02x".format(it) }.take(40)

    fun localFor(url: String): File? {
        if (!url.startsWith("http") || url.endsWith(REAL)) return null
        val n = name(url)
        if (n !in have) return null
        return dir?.let { File(it, "$n.jpg") }?.takeIf { it.isFile }
    }

    class CoilInterceptor : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val url = chain.request.data.toString()
            val local = if (url.startsWith("http")) localFor(url) else null
            return if (local != null) {
                chain.withRequest(chain.request.newBuilder().data(local).build()).proceed()
            } else {
                chain.proceed()
            }
        }
    }

    /** Covers (and embedded covers) for every downloaded song; run again whenever the lists change. */
    fun sweep(context: Context, afterMs: Long = 15_000) {
        val app = context.applicationContext
        if (job?.isActive == true) return
        job = scope.launch {
            delay(afterMs)
            com.music.bitchord.data.NightShift.work("covers of downloads", quiet = true) {
            val saved = Downloads.saved.value
            if (saved.isEmpty()) return@work
            val songs = (LikedMusicCache.likedSongs.value + runCatching { PlaylistPageCache.all() }.getOrDefault(emptyList()))
                .filter { it.videoId in saved }
                .distinctBy { it.videoId }
            var kept = 0
            var embedded = 0
            for (s in songs) {
                if (!com.music.bitchord.data.NightShift.breathe()) break
                val url = s.artworkAt(544) ?: continue
                // The picture inside your own file: the download made from it has it too.
                if (url.startsWith(com.music.bitchord.data.remote.RemoteArtworkStore.EMBEDDED)) continue
                // Copies kept before were often the download's own picture: each is replaced by
                // its address's once, on Wi-Fi; the old one stays until the new one is here.
                val had = localFor(url)
                val again = had != null && AppSettings.meteredConnection.value == false &&
                    prefs?.getBoolean(CHECKED + name(url), false) == false
                val cover = if (had != null && !again) had else {
                    runCatching { keep(s, url) }.getOrNull()?.also { kept++ } ?: had ?: continue
                }
                if (runCatching { embed(app, s, saved[s.videoId], cover) }.getOrDefault(false)) embedded++
            }
            if (kept + embedded > 0) TrackLog.d(TAG, "covers: $kept kept for offline, $embedded written into downloads (of ${songs.size} downloaded songs)")
            }
        }
    }

    private suspend fun keep(song: Song, url: String): File? {
        val d = dir ?: return null
        if (url.startsWith("http") && AppSettings.meteredConnection.value == null) return null
        val source = song.artworkAt(1200) ?: url
        val image = CoverWriter.fetch(source) ?: return null
        val n = name(url)
        val f = File(d, "$n.jpg")
        val tmp = File(d, "$n.tmp")
        tmp.writeBytes(image.bytes)
        if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) { tmp.delete(); return null } }
        have += n
        prefs?.edit()?.putBoolean(CHECKED + n, true)?.apply()
        return f
    }

    /** The cover written into the downloaded file when it carries none. True when written. */
    private suspend fun embed(context: Context, song: Song, uri: String?, cover: File): Boolean {
        if (uri == null || song.isVideo) return false
        val p = prefs ?: return false
        if (p.getBoolean(song.videoId, false)) return false
        val parsed = Uri.parse(uri)
        if (parsed.scheme != "file" && parsed.scheme != "content") return false
        val hasOne = runCatching {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(context, parsed)
                r.embeddedPicture != null
            } finally {
                r.release()
            }
        }.getOrDefault(true)
        if (hasOne) {
            p.edit().putBoolean(song.videoId, true).apply()
            return false
        }
        val image = CoverWriter.fetch(Uri.fromFile(cover).toString()) ?: return false
        val outcome = TagWriter.intoDownload(context, uri, TagWriter.Change(cover = image))
        if (outcome !is CoverWriter.Outcome.Failed) p.edit().putBoolean(song.videoId, true).apply()
        return outcome is CoverWriter.Outcome.Saved
    }
}
