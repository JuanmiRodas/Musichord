package com.music.bitchord.data.sources

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.Http
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YouTubeLimit
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteTagStore
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.playback.YouTubeRefusals
import com.music.bitchord.playback.smart.AudioCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * BitChord Audio: whether a copy found by its name (a file of yours, JioSaavn's) may stand for a
 * YouTube song. A new take of a song has the same title, the same artist and nearly the same
 * length as the first one, so names never settle it: the lengths have to agree to
 * [MAX_APART_SEC] seconds, and then the two are heard ([AudioCheck.compare]) before anything links them.
 * Until then the song plays from YouTube. What was heard is kept, and two that turned out to be
 * different recordings are as apart as if you had said so ([NotSame]).
 */
object HeardLinks {
    private const val TAG = "BitChord"
    const val PREFS = "bitchord_heard_links"
    /** Two copies of a recording differ in length by this much at most. */
    const val MAX_APART_SEC = 3
    private const val HEAD_BYTES = 3 shl 20
    private const val PAUSE_MS = 4_000L
    /** One that couldn't be heard (offline, not decoded) is not tried again before this. */
    private const val RETRY_MS = 6 * 60 * 60_000L

    enum class Answer { YES, NO, ASK }

    private class Heard(val songId: String, val copyId: String, val what: AudioCheck.Verdict, val size: Long?)

    private var app: Context? = null
    private var prefs: SharedPreferences? = null
    private val heard = ConcurrentHashMap<String, Heard>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("HeardLinks"))
    private val lock = Mutex()
    private val asked = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        if (prefs != null) return
        app = context.applicationContext
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs?.all?.forEach { (_, v) -> (v as? String)?.let(::read)?.let { heard[key(it.songId, it.copyId)] = it } }
    }

    private fun key(songId: String, copyId: String) = songId + "|" + WebDavConfig.pathKey(copyId)

    // "SAME|<size or empty>|<song id>|<copy id>": the copy's address can hold anything, so it goes last.
    private fun read(v: String): Heard? {
        val p = v.split('|', limit = 4)
        if (p.size != 4) return null
        val what = runCatching { AudioCheck.Verdict.valueOf(p[0]) }.getOrNull() ?: return null
        return Heard(p[2], p[3], what, p[1].toLongOrNull())
    }

    private fun sizeOf(copyId: String): Long? =
        WebDavConfig.fileUrlOf(copyId)?.let { runCatching { RemoteTagStore.sizeOf(it) }.getOrNull() }

    /** What was heard of the two, as long as the file is the one that was heard. */
    private fun verdict(songId: String, copyId: String): AudioCheck.Verdict? {
        val h = heard[key(songId, copyId)] ?: return null
        val now = if (h.size == null) null else sizeOf(copyId)
        return h.what.takeIf { h.size == null || now == null || now == h.size }
    }

    private val _version = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** BitChord Audio: bumped whenever a new SAME verdict is heard. */
    val version: kotlinx.coroutines.flow.StateFlow<Int> = _version

    fun hasVerdict(songId: String, copyId: String): Boolean =
        verdict(songId, copyId) != null || verdict(copyId, songId) != null

    /**
     * BitChord Audio: whether [a] and [b] were confirmed to be the same recording by ear,
     * either directly or transitively through either song's mapped Biblioteca file.
     */
    fun isSameRecording(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.isBlank() || b.isBlank() || NotSame.blocked(a, b)) return false
        if (verdict(a, b) == AudioCheck.Verdict.SAME || verdict(b, a) == AudioCheck.Verdict.SAME) return true
        fun fileOf(id: String): String? = if (WebDavConfig.isWebDavId(id)) {
            id
        } else {
            runCatching { LibraryLinks.libraryFileFor(id) }.getOrNull()
                ?: runCatching { SourceMap.entry(id)?.file }.getOrNull()
        }
        val fileA = fileOf(a)
        val fileB = fileOf(b)
        if (fileB != null && (verdict(a, fileB) == AudioCheck.Verdict.SAME || verdict(fileB, a) == AudioCheck.Verdict.SAME)) return true
        if (fileA != null && (verdict(b, fileA) == AudioCheck.Verdict.SAME || verdict(fileA, b) == AudioCheck.Verdict.SAME)) return true
        return false
    }

    /** BitChord Audio: a Biblioteca file verified by ear to be the same recording as [songId]. */
    fun sameFileFor(songId: String): String? = heard.values.firstOrNull { h ->
        h.songId == songId &&
            h.what == AudioCheck.Verdict.SAME &&
            WebDavConfig.isWebDavId(h.copyId) &&
            verdict(h.songId, h.copyId) == AudioCheck.Verdict.SAME &&
            !NotSame.blocked(songId, h.copyId)
    }?.copyId

    internal fun recordForTest(songId: String, copyId: String, what: AudioCheck.Verdict) {
        heard[key(songId, copyId)] = Heard(songId, copyId, what, null)
    }

    internal fun clearForTest() {
        heard.clear()
        asked.clear()
        failed.clear()
    }

    /** The pairs heard to be two recordings, for [NotSame]. */
    internal fun apart(): List<Pair<String, String>> =
        heard.values.filter { it.what == AudioCheck.Verdict.DIFFERENT && verdict(it.songId, it.copyId) != null }.map { it.songId to it.copyId }

    /**
     * Whether [copy] may stand for the YouTube song [songId]: YES, NO, or ASK: not known until it
     * is heard. A song YouTube doesn't play here has nothing to be compared with: its names decide.
     */
    fun answer(songId: String?, seconds: Int?, album: String?, copy: Song): Answer {
        if (songId == null || songId == copy.videoId) return Answer.YES
        if (NotSame.blocked(songId, copy.videoId)) return Answer.NO
        if (!LocalLikes.isYouTubeId(songId) || LocalLikes.isYouTubeId(copy.videoId)) return Answer.YES
        if (LibraryLinks.isBlocked(songId) || YouTubeRefusals.has(songId)) return Answer.YES
        val rec = LibraryLinks.recFor(songId)
        val mapped = rec != null && WebDavConfig.isWebDavId(copy.videoId) &&
            LibraryLinks.fileIdOf(rec.file)?.let(WebDavConfig::pathKey) == WebDavConfig.pathKey(copy.videoId)
        return weigh(
            heard = verdict(songId, copy.videoId),
            sure = LibraryLinks.surelySame(songId, copy.videoId),
            seconds = seconds,
            copySeconds = RecordingIdentity.secondsOf(copy.durationText),
            // BitChord Audio: trust explicit song-links.json mappings even when the file lives in
            // its first single folder while YouTube Music lists it on an album or compilation.
            sameRelease = mapped,
        )
    }

    /** The rule: what was heard first, then the lengths, and never the names alone. */
    internal fun weigh(heard: AudioCheck.Verdict?, sure: Boolean, seconds: Int?, copySeconds: Int?, sameRelease: Boolean): Answer = when {
        heard == AudioCheck.Verdict.DIFFERENT || heard == AudioCheck.Verdict.UNKNOWN -> Answer.NO
        heard == AudioCheck.Verdict.SAME || sure -> Answer.YES
        seconds != null && copySeconds != null && abs(seconds - copySeconds) > MAX_APART_SEC -> Answer.NO
        // The Mac's own link, to the very release it was made from.
        sameRelease && seconds != null && copySeconds != null -> Answer.YES
        else -> Answer.ASK
    }

    /** Has the two heard, one pair at a time behind everything else: the next time, it is known. */
    fun ask(songId: String, title: String, copyId: String) {
        val k = key(songId, copyId)
        if (failed[k]?.let { System.currentTimeMillis() - it < RETRY_MS } == true || !asked.add(k)) return
        scope.launch {
            try {
                hear(songId, title, copyId)
                delay(PAUSE_MS)
            } finally {
                asked -= k
            }
        }
    }

    /** [answer], hearing the two now when it takes that. True only for the same recording. */
    suspend fun confirm(songId: String?, title: String, seconds: Int?, album: String?, copy: Song): Boolean =
        when (answer(songId, seconds, album, copy)) {
            Answer.YES -> true
            Answer.NO -> false
            Answer.ASK -> {
                hear(songId!!, title, copy.videoId)
                answer(songId, seconds, album, copy) == Answer.YES
            }
        }

    /** Both openings heard, on Wi-Fi. Null when either couldn't be, and nothing is kept then. */
    suspend fun hear(songId: String, title: String, copyId: String): AudioCheck.Verdict? = lock.withLock {
        verdict(songId, copyId)?.let { return it }
        val ctx = app ?: return null
        if (AppSettings.meteredConnection.value != false || YouTubeLimit.active()) return null
        val k = key(songId, copyId)
        val dir = File(ctx.cacheDir, "heard-links").apply { mkdirs() }
        val song = File(dir, "song.audio")
        val copy = File(dir, "copy.audio")
        val size = sizeOf(copyId)
        val told = try {
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(60_000) {
                    if (!fetchCopy(copyId, copy) || !AudioCheck.fetchYouTube(songId, song)) null else AudioCheck.compare(song, copy)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "links: '$title' couldn't be heard: ${e.javaClass.simpleName} ${e.message}")
            null
        } finally {
            song.delete()
            copy.delete()
        }
        if (told == null) {
            failed[k] = System.currentTimeMillis()
            return null
        }
        TrackLog.d(TAG, "links: '$title' ($songId) and ${copyId.substringAfterLast('/')}: ${told.what} (bit error ${"%.2f".format(told.ber)}, its worst 10 s ${"%.2f".format(told.worst)})")
        heard[k] = Heard(songId, copyId, told.what, size)
        prefs?.edit()?.putString(k, "${told.what}|${size ?: ""}|$songId|$copyId")?.apply()
        if (told.what == AudioCheck.Verdict.DIFFERENT) NotSame.heardApart()
        if (told.what == AudioCheck.Verdict.SAME) {
            _version.value++
            runCatching { com.music.bitchord.data.AlbumAppearances.invalidate(clearContext = false) }
            runCatching { com.music.bitchord.download.DownloadedCopies.invalidate() }
        }
        return told.what
    }

    private suspend fun fetchCopy(copyId: String, to: File): Boolean {
        // BitChord Audio: reuse a local download first (zero network).
        runCatching { com.music.bitchord.download.Downloads.localCopyOf(copyId) }.getOrNull()?.let { localUri ->
            val ok = runCatching {
                val input = if (localUri.startsWith("file:")) {
                    File(java.net.URI(localUri)).inputStream()
                } else {
                    app?.contentResolver?.openInputStream(android.net.Uri.parse(localUri))
                } ?: return@runCatching false
                input.use { stream ->
                    to.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var got = 0
                        while (got < HEAD_BYTES) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                        }
                        got > 0
                    }
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        WebDavConfig.fileUrlOf(copyId)?.let { url ->
            to.writeBytes(WebDavClient.readHead(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, HEAD_BYTES).getOrNull() ?: return false)
            return true
        }
        val (configId, trackId) = SourceRegistry.parseTrackKey(copyId) ?: return if (LocalLikes.isYouTubeId(copyId)) {
            AudioCheck.fetchYouTube(copyId, to)
        } else {
            false
        }
        val stream = SourceRegistry.instance(configId)?.stream(trackId, StreamRequest.Best) ?: return false
        val req = Request.Builder().url(stream.url).apply { stream.headers.forEach { (k, v) -> header(k, v) } }
            .header("Range", "bytes=0-${HEAD_BYTES - 1}").build()
        return Http.client.newCall(req).execute().use { r ->
            val body = r.body
            if (r.code !in 200..299 || body == null) return@use false
            to.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                val input = body.byteStream()
                var got = 0
                while (got < HEAD_BYTES) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    got += n
                }
            }
            true
        }
    }

    /**
     * The links made by name before anything was heard, the latest likes first: up to [most] of them
     * heard while [goOn]. Those that were two recordings come apart by themselves.
     */
    suspend fun review(liked: List<Song>, most: Int, goOn: suspend () -> Boolean) {
        var same = 0
        val other = ArrayList<String>()
        var unsure = 0
        var tried = 0
        for (s in liked) {
            if (tried >= most) break
            if (!LocalLikes.isYouTubeId(s.videoId) || s.isVideo || com.music.bitchord.data.SongVersions.looksLikeVideo(s)) continue
            val e = SourceMap.entry(s.videoId) ?: continue
            val fileSong = e.file?.let(SourceMap::fileSong)
            val ownedInLibrary = LibraryLinks.libraryFileFor(s.videoId, s) != null ||
                (fileSong != null && answer(s.videoId, RecordingIdentity.secondsOf(s.durationText), s.albumName, fileSong) == Answer.YES)
            // BitChord Audio: never download/fingerprint JioSaavn when Biblioteca already owns the song.
            val copies = listOfNotNull(
                fileSong,
                if (!ownedInLibrary) e.saavn?.let { s.copy(videoId = it) } else null,
            )
            for (c in copies) {
                if (failed[key(s.videoId, c.videoId)]?.let { System.currentTimeMillis() - it < RETRY_MS } == true) continue
                if (answer(s.videoId, RecordingIdentity.secondsOf(s.durationText), s.albumName, c) != Answer.ASK) continue
                if (!goOn() || AppSettings.meteredConnection.value != false) return
                tried++
                when (hear(s.videoId, s.title, c.videoId)) {
                    AudioCheck.Verdict.SAME -> same++
                    AudioCheck.Verdict.DIFFERENT -> other += "'${s.title}'"
                    AudioCheck.Verdict.UNKNOWN -> unsure++
                    null -> Unit
                }
                delay(PAUSE_MS)
            }
        }
        if (tried > 0) TrackLog.d(TAG, "links: $tried older ones heard: $same the same, $unsure not clear, ${other.size} were other recordings and are apart now ${other.take(20)}")
    }
}
