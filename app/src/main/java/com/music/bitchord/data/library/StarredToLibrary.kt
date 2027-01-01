package com.music.bitchord.data.library

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.music.bitchord.R
import com.music.bitchord.data.LikeLookup
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.MemoryWatch
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.SongListStore
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.catalog.SeriesLinker
import com.music.bitchord.data.catalog.SongSeries
import com.music.bitchord.data.cleanup.FilingAssistant
import com.music.bitchord.data.cleanup.Transcoder
import com.music.bitchord.data.cleanup.UploadNames
import com.music.bitchord.data.covers.CoverTags
import com.music.bitchord.data.covers.CoverWriter
import com.music.bitchord.data.edits.MetadataEdits
import com.music.bitchord.data.edits.TagWriter
import com.music.bitchord.data.library.LibraryFiling.Found
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UploadCredits
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.JapaneseNames
import com.music.bitchord.data.sources.JapaneseReading
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.webdav.CloudCopies
import com.music.bitchord.data.webdav.LibraryIndex
import com.music.bitchord.data.webdav.LibraryQuality
import com.music.bitchord.data.webdav.PcloudPreset
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import com.music.bitchord.data.webdav.WebDavUploads
import com.music.bitchord.download.DownloadLayout
import com.music.bitchord.download.Downloads
import com.music.bitchord.download.Mp4Tagger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.text.Normalizer

/**
 * BitChord Audio: a song given a star goes into your library in pCloud too, where it belongs: its
 * main artist's folder, the album or single it is on, named as the library names its files
 * ([LibraryFiling]). The other artists credited get an alias where they already have a folder,
 * made by the Mac ([LibraryAdds]).
 *
 * By itself, once the song is downloaded and on the connection copies to pCloud are allowed on
 * ([CloudCopies.wifiOnly]). A song the library has already is left alone; nothing in it is ever
 * written over, moved or deleted, and taking the star away only forgets a song still waiting.
 * What the folders don't tell is asked of the assistant ([FilingAssistant]); with no clear answer
 * the song waits and is looked at again later.
 *
 * Every download goes the same way, starred or not ([noticeDownloads]): what pCloud has already is
 * only linked, and what isn't clear stays on the list in Settings until you say ([decide], [dismiss]).
 */
object StarredToLibrary {
    private const val TAG = "BitChord"
    private const val VERSION = "version"
    private const val LISTED_AFTER_MS = 20_000L
    private const val PREFS = "bitchord_starred_library"
    private const val CHANNEL = "starred_library"
    private const val ON = "on"
    private const val NEW_ARTISTS = "new_artists"
    private const val WAITING = "q:"
    private const val SEEN = "downloads_seen"
    private const val SAY = "say:"
    private const val ALB_CAND = "alb_cand:"
    private const val ALB_AT = "alb_at:"
    private const val ALB_DONE = "alb_done:"
    /** The one notification of the downloads that wait. */
    private const val DOWNLOADS_ID = 1
    /** Between two songs looked up: YouTube Music is asked about each. */
    private const val PAUSE_MS = 4_000L
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR
    private const val ALB_RECHECK_MS = 12 * HOUR
    private const val FOLDERS_SURE_MS = 10 * MINUTE
    /** The list is some 11 requests: once a day, unless an artist isn't in it or a song couldn't be put where it says. */
    private const val FOLDERS_FRESH_MS = 24 * HOUR
    /** A folder's listing takes some memory for a moment. */
    private const val MEMORY_MB = 430

    /** Why a song isn't in the library yet, as the settings and the notification say it. */
    enum class Why(val text: Int, /** Nothing but a folder made or a name put right will change it. */ val stuck: Boolean = false) {
        TURN(R.string.starred_library_why_turn),
        DOWNLOAD(R.string.starred_library_why_download),
        NO_FOLDER(R.string.starred_library_why_no_folder, stuck = true),
        ARTIST(R.string.starred_library_why_artist, stuck = true),
        RELEASE(R.string.starred_library_why_release, stuck = true),
        /** Its download was taken back by its file's name, and hasn't been heard yet. */
        HEAR(R.string.starred_library_why_hear),
        /** Heard, and maybe a karaoke or another mix of it. */
        UNSURE(R.string.starred_library_why_unsure, stuck = true),
        /** A channel's upload, and the assistant isn't sure of what song it is or who sings it. */
        NAMES(R.string.starred_library_why_names, stuck = true),
        FAILED(R.string.starred_library_why_failed),
    }

    /** What you say of a song that waits. */
    enum class Say(val text: Int, val of: Why) {
        /** With no release known: among its artist's singles. */
        SINGLE(R.string.starred_library_say_single, Why.RELEASE),
        /** Its download is the song. */
        SURE(R.string.starred_library_say_sure, Why.UNSURE),
    }

    data class Waiting(val id: String, val title: String, val artist: String, val why: Why)

    data class State(val waiting: List<Waiting> = emptyList(), val last: String? = null)

    private class Item(val song: Song, val at: Long, val tries: Int = 0, val next: Long = 0L, val why: Why = Why.TURN, /** Here because it was downloaded, not for a star. */ val down: Boolean = false)

    private sealed interface Outcome {
        data class There(val path: String) : Outcome
        data class Added(val path: String) : Outcome
        /** [counts]: tried and not clear, so the next look is further away each time. */
        data class Later(val why: Why, val detail: String, val counts: Boolean = true) : Outcome
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("StarredToLibrary"))
    private val running = Mutex()
    @Volatile private var app: Context? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null

    private val _on = MutableStateFlow(true)
    val on: StateFlow<Boolean> = _on.asStateFlow()
    private val _newArtists = MutableStateFlow(true)
    /** Whether a main artist with no folder gets one, among "Otros artistas". */
    val newArtists: StateFlow<Boolean> = _newArtists.asStateFlow()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private val nudge = MutableStateFlow(0)

    @OptIn(FlowPreview::class)
    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _on.value = p.getBoolean(ON, true)
        _newArtists.value = p.getBoolean(NEW_ARTISTS, true)
        LibraryAdds.init(context)
        // BitChord Audio: what stopped a song may be fixed in a new version: it is looked at then, not
        // days later. Its tries stay counted, so nothing is said twice.
        if (p.getInt(VERSION, 0) != com.music.bitchord.BuildConfig.VERSION_CODE) {
            items().filter { it.next > 0L }.forEach { keep(Item(it.song, it.at, it.tries, why = it.why, down = it.down)) }
            p.edit().putInt(VERSION, com.music.bitchord.BuildConfig.VERSION_CODE).apply()
        }
        count()
        scope.launch {
            delay(45_000)
            // A download that lands, Wi-Fi, a new star: a few seconds later, all at once.
            combine(Downloads.saved, AppSettings.meteredConnection, CloudCopies.wifiOnly, nudge) { s, m, w, n -> listOf(s.size, m, w, n) }
                .debounce(8_000).collect { launch { noticeDownloads(); run() } }
        }
        scope.launch {
            while (true) {
                delay(30 * MINUTE)
                run()
            }
        }
    }

    fun setOn(on: Boolean) {
        _on.value = on
        prefs?.edit()?.putBoolean(ON, on)?.apply()
        nudge.value++
    }

    fun setNewArtists(on: Boolean) {
        _newArtists.value = on
        prefs?.edit()?.putBoolean(NEW_ARTISTS, on)?.apply()
        retry()
    }

    /** Every song waiting, looked at again now. */
    fun retry() {
        scope.launch {
            items().forEach { keep(Item(it.song, it.at, why = it.why, down = it.down)) }
            nudge.value++
        }
    }

    private fun tell(ctx: Context, song: Song, why: Why) {
        runCatching {
            val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.starred_library_waiting_title), NotificationManager.IMPORTANCE_LOW))
            val text = ctx.getString(why.text) + ". " + ctx.getString(R.string.starred_library_where)
            manager.notify(
                CHANNEL, song.videoId.hashCode(),
                NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_notification_logo)
                    .setContentTitle(ctx.getString(R.string.starred_library_not_saved, song.title))
                    .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setSilent(true).setAutoCancel(true).build(),
            )
        }
    }

    /** The downloads that wait for you, all in one notification. */
    private fun tellDownloads(ctx: Context) {
        val n = items().count { it.down && it.why.stuck }
        if (n > 0) runCatching {
            val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.starred_library_waiting_title), NotificationManager.IMPORTANCE_LOW))
            manager.notify(
                CHANNEL, DOWNLOADS_ID,
                NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_notification_logo)
                    .setContentTitle(ctx.resources.getQuantityString(R.plurals.starred_library_unclear, n, n))
                    .setContentText(ctx.getString(R.string.starred_library_where))
                    .setSilent(true).setAutoCancel(true).build(),
            )
        }
    }

    // ── What waits ─────────────────────────────────────────────────────────

    /** A star given to [id]. YouTube's songs only: a file of yours is in the library, or has its YouTube song starred with it. */
    fun starred(id: String, song: Song?) {
        val p = prefs ?: return
        if (!_on.value || !LocalLikes.isYouTubeId(id)) return
        LibraryFiling.youtubeAlbum(song?.albumId)?.let { noteAlbumCandidate(it, recheck = true) }
        if (p.contains(WAITING + id)) return
        keep(Item(song?.copy(videoId = id) ?: Song(videoId = id, title = "", artist = "", thumbnailUrl = null), System.currentTimeMillis()))
        nudge.value++
    }

    /** BitChord Audio: marks [albumId] to be checked for the >40% liked-album completion rule. */
    private fun noteAlbumCandidate(albumId: String, recheck: Boolean = false) {
        val p = prefs ?: return
        val e = p.edit().putBoolean(ALB_CAND + albumId, true)
        if (recheck) e.remove(ALB_AT + albumId).remove(ALB_DONE + albumId)
        e.apply()
    }

    /** BitChord Audio: true when strictly more than 40% of a real album (>= 3 tracks) is liked. */
    internal fun shouldCompleteAlbum(likedCount: Int, totalTracks: Int): Boolean =
        totalTracks >= 3 && likedCount * 100 > totalTracks * 40

    /** The star taken away: a song still waiting isn't sent. What is in pCloud stays. */
    fun unstarred(id: String) {
        val p = prefs ?: return
        if (!p.contains(WAITING + id) || id in Downloads.saved.value) return // Downloaded, it goes all the same.
        forget(id)
    }

    /**
     * Each download is looked at once: one that isn't in the library waits here as a starred song
     * does. The first time, what the copy to "Music" sent already is left out: those files were gone
     * through one by one with you, and some you chose not to keep.
     */
    @Synchronized
    private fun noticeDownloads() {
        val p = prefs ?: return
        if (!_on.value) return
        val saved = Downloads.saved.value
        if (saved.isEmpty()) return
        val before = p.getStringSet(SEEN, null)
        val new = unseen(saved, before, sentToMusic()::contains).filterTo(LinkedHashSet(), LocalLikes::isYouTubeId)
        if (before != null && new.isEmpty()) return
        val songs = if (new.isEmpty()) emptyList() else Downloads.savedMetadataSongs().filter { it.videoId in new }
        // One whose record isn't written yet is seen the next time.
        val told = songs.mapTo(HashSet()) { it.videoId }
        val now = System.currentTimeMillis()
        songs.filter { !p.contains(WAITING + it.videoId) }
            .forEach { p.edit().putString(WAITING + it.videoId, text(Item(it.copy(localUri = null), now, down = true))).apply() }
        val seen = before.orEmpty() + if (before == null) saved.keys.filter { it !in new || it in told } else told
        p.edit().putStringSet(SEEN, seen).apply()
        if (songs.isNotEmpty()) count()
        TrackLog.d(TAG, "downloads to pCloud: ${songs.size} new to look for in the library" + if (before == null) " (${saved.size - new.size} from before left as they are)" else "")
    }

    /** The phone's files the copy to "Music" had sent when it was taken out: it kept them noted here. */
    private fun sentToMusic(): Set<String> =
        app?.getSharedPreferences("bitchord_phone_backup", Context.MODE_PRIVATE)?.getStringSet("sent", null).orEmpty()

    /** The downloads not looked at yet; the first time ([seen] null), those not [sent] to "Music" either. */
    internal fun unseen(saved: Map<String, String>, seen: Set<String>?, sent: (String) -> Boolean): Set<String> =
        if (seen == null) saved.filterValues { !sent(it) }.keys else saved.keys - seen

    /** You said what [id] is: looked at again now with that. */
    fun decide(id: String, say: Say) {
        prefs?.edit()?.putString(SAY + id, say.name)?.apply()
        scope.launch {
            items().firstOrNull { it.song.videoId == id }?.let { keep(Item(it.song, it.at, why = Why.TURN, down = it.down)) }
            nudge.value++
        }
    }

    /** [id] isn't to be kept in pCloud: off the list, and not looked at again. */
    fun dismiss(id: String) {
        TrackLog.d(TAG, "downloads to pCloud: $id is not to be kept, you said")
        forget(id)
    }

    /** [id] has its names now: looked at again. */
    fun lookAgain(id: String) {
        scope.launch {
            items().firstOrNull { it.song.videoId == id }?.let { keep(Item(it.song, it.at, down = it.down)); nudge.value++ }
        }
    }

    /** The song that waits as [id]. */
    fun songOf(id: String): Song? = items().firstOrNull { it.song.videoId == id }?.song

    private fun said(id: String): Say? = prefs?.getString(SAY + id, null)?.let { n -> Say.entries.firstOrNull { it.name == n } }

    private fun keep(i: Item) {
        prefs?.edit()?.putString(WAITING + i.song.videoId, text(i))?.apply()
        count()
    }

    private fun text(i: Item): String =
        JSONObject().put("at", i.at).put("tries", i.tries).put("next", i.next).put("why", i.why.name).put("down", i.down).put("song", SongListStore.json(i.song)).toString()

    private fun forget(id: String) {
        prefs?.edit()?.remove(WAITING + id)?.remove(SAY + id)?.apply()
        runCatching { app?.getSystemService(NotificationManager::class.java)?.cancel(CHANNEL, id.hashCode()) }
        count()
    }

    private fun items(): List<Item> = prefs?.all.orEmpty().filterKeys { it.startsWith(WAITING) }.values.mapNotNull { v ->
        runCatching {
            val o = JSONObject(v as String)
            Item(SongListStore.songFrom(o.getJSONObject("song")), o.getLong("at"), o.optInt("tries"), o.optLong("next"), Why.entries.firstOrNull { it.name == o.optString("why") } ?: Why.TURN, o.optBoolean("down"))
        }.getOrNull()
    }.sortedBy { it.at }

    private fun count() {
        _state.value = _state.value.copy(waiting = items().map { Waiting(it.song.videoId, it.song.title.ifBlank { it.song.videoId }, it.song.artist, it.why) })
    }

    // ── The work ───────────────────────────────────────────────────────────

    suspend fun run() {
        val ctx = app ?: return
        if (!_on.value || !CloudCopies.allowedNow() || !WebDavRepository.isConfigured()) return
        if (!running.tryLock()) return
        try {
            runCatching { LibraryAdds.send() }.onFailure { if (it is CancellationException) throw it; TrackLog.w(TAG, "library adds: not sent yet: ${it.message}") }
            var added = false
            var unclear = 0
            for (i in items()) {
                val now = System.currentTimeMillis()
                if (i.next > now) continue
                if (!_on.value || !CloudCopies.allowedNow() || MemoryWatch.usedMb() > MEMORY_MB) break
                val id = i.song.videoId
                // Neither starred nor downloaded any more: nothing to keep.
                if (id !in Downloads.saved.value) {
                    val status = LikeLookup.status(id)
                    if (status == LikeStatus.INDIFFERENT || (i.down && status != LikeStatus.LIKE)) {
                        forget(id)
                        prefs?.let { p -> p.edit().putStringSet(SEEN, p.getStringSet(SEEN, emptySet()).orEmpty() - id).apply() }
                        continue
                    }
                }
                val out = try {
                    file(ctx, i.song)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // A folder renamed since they were listed, perhaps.
                    if (System.currentTimeMillis() - foldersAt > FOLDERS_SURE_MS) foldersAt = 0L
                    Outcome.Later(Why.FAILED, e.message ?: e.javaClass.simpleName)
                }
                // Un-starred meanwhile: nothing more to do about it.
                val left = prefs?.contains(WAITING + id) == true
                when (out) {
                    is Outcome.There -> {
                        TrackLog.d(TAG, "starred to pCloud: '${i.song.title}' is there already: ${out.path}")
                        forget(id)
                    }
                    is Outcome.Added -> {
                        added = true
                        _state.value = _state.value.copy(last = out.path)
                        forget(id)
                    }
                    is Outcome.Later -> if (left) {
                        val tries = if (out.counts) i.tries + 1 else i.tries
                        if (out.counts) TrackLog.d(TAG, "starred to pCloud: '${i.song.title}' · ${i.song.artist} waits (try $tries): ${out.detail}")
                        keep(Item(i.song, i.at, tries, if (out.counts) now + pause(tries) else 0L, out.why, i.down))
                        // Said once: the first time it is stuck, or when it has failed for hours.
                        if (out.counts && (if (out.why.stuck) i.why != out.why else tries == 3)) {
                            if (i.down) unclear++ else tell(ctx, i.song, out.why)
                        }
                    }
                }
                if (out is Outcome.Added || (out is Outcome.Later && out.counts)) delay(PAUSE_MS)
            }
            if (unclear > 0) tellDownloads(ctx)
            if (added) runCatching { LibraryAdds.send() }.onFailure { if (it is CancellationException) throw it; TrackLog.w(TAG, "library adds: not sent yet: ${it.message}") }
            completeLikedAlbums(ctx)
        } finally {
            running.unlock()
        }
    }

    /**
     * BitChord Audio: when strictly more than 40% of an album's tracks are liked, downloads the
     * remaining tracks transparently and files them into pCloud (using [FilingAssistant] — Gemini
     * or Experiential Labs — whenever folder disambiguation is needed). Temporary local downloads
     * for non-liked tracks are removed right after verified upload to pCloud.
     */
    private suspend fun completeLikedAlbums(ctx: Context) {
        val p = prefs ?: return
        if (!_on.value || !CloudCopies.allowedNow() || !WebDavRepository.isConfigured()) return
        if (LibraryIndex.count() == 0 || MemoryWatch.usedMb() > MEMORY_MB) return
        val now = System.currentTimeMillis()
        val candidates = p.all.keys
            .filter { it.startsWith(ALB_CAND) }
            .map { it.removePrefix(ALB_CAND) }
            .filter { !p.getBoolean(ALB_DONE + it, false) && now - p.getLong(ALB_AT + it, 0L) >= ALB_RECHECK_MS }
        if (candidates.isEmpty()) return
        var anyAdded = false
        for (albumId in candidates) {
            if (!_on.value || !CloudCopies.allowedNow() || MemoryWatch.usedMb() > MEMORY_MB) break
            val page = runCatching { YtMusicRepository.browseSongs(albumId).getOrNull() }
                .onFailure { if (it is CancellationException) throw it }.getOrNull()
            if (page == null) {
                p.edit().putLong(ALB_AT + albumId, now).apply()
                delay(PAUSE_MS)
                continue
            }
            val tracks = page.songs
            if (tracks.size < 3) {
                p.edit().putBoolean(ALB_DONE + albumId, true).apply()
                delay(PAUSE_MS)
                continue
            }
            val likedCount = tracks.count { LikeLookup.isLiked(it) }
            if (!shouldCompleteAlbum(likedCount, tracks.size)) {
                p.edit().putLong(ALB_AT + albumId, now).apply()
                delay(PAUSE_MS)
                continue
            }
            val albumTitle = page.header?.title?.takeIf { it.isNotBlank() } ?: tracks.firstOrNull()?.albumName
            val albumArtist = tracks.firstOrNull()?.artist?.takeUnless { VARIOUS.matches(it) || UploadCredits.isNobody(it) }
            TrackLog.d(TAG, "album to pCloud: '${albumTitle ?: albumId}' ($likedCount/${tracks.size} liked, >40%) -> completing in pCloud")
            var missing = 0
            for ((index, raw) in tracks.withIndex()) {
                if (!_on.value || !CloudCopies.allowedNow() || MemoryWatch.usedMb() > MEMORY_MB) { missing++; break }
                val track = raw.copy(
                    trackNumber = raw.trackNumber ?: (index + 1),
                    albumId = albumId,
                    albumName = albumTitle ?: raw.albumName,
                )
                if (inLibrary(track) != null) continue
                val wasDownloaded = Downloads.localCopyOf(track.videoId) != null
                if (!wasDownloaded) {
                    Downloads.downloadNow(ctx, listOf(track), from = null)
                    if (Downloads.localCopyOf(track.videoId) == null) { missing++; delay(PAUSE_MS); continue }
                }
                val out = try {
                    file(ctx, track, albumArtist)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    TrackLog.w(TAG, "album to pCloud: '${track.title}' failed: ${e.message}")
                    Outcome.Later(Why.FAILED, e.message ?: e.javaClass.simpleName)
                }
                when (out) {
                    is Outcome.Added -> { anyAdded = true }
                    is Outcome.There -> Unit
                    is Outcome.Later -> missing++
                }
                if ((out is Outcome.Added || out is Outcome.There) && !wasDownloaded && !LikeLookup.isLiked(track)) {
                    runCatching { Downloads.delete(ctx, track.videoId) }
                }
                delay(PAUSE_MS)
            }
            if (missing == 0) p.edit().putBoolean(ALB_DONE + albumId, true).apply()
            else p.edit().putLong(ALB_AT + albumId, now).apply()
        }
        if (anyAdded) runCatching { LibraryAdds.send() }.onFailure { if (it is CancellationException) throw it; TrackLog.w(TAG, "library adds: not sent yet: ${it.message}") }
    }

    /** Half an hour, then hours, then once a week. */
    internal fun pause(tries: Int): Long = when (tries) { 0, 1 -> 30 * MINUTE; 2 -> 3 * HOUR; 3 -> 12 * HOUR; 4, 5 -> DAY; else -> 7 * DAY }

    private fun seconds(s: Song): Int? = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    /** Where the library has [song] already: put there by this phone, by the Mac's links, or found by its names and length. */
    private fun inLibrary(song: Song): String? {
        val id = song.videoId
        LibraryAdds.pathOf(id)?.let { p -> if (LibraryLinks.fileIdOf(p)?.let(LibraryIndex::has) == true) return p }
        DownloadLayout.libraryPathOf(id)?.let { return it }
        if (song.title.isBlank()) return null
        return OwnFileMatcher.matches(song.title, song.artist, seconds(song), song.albumName).firstNotNullOfOrNull { LibraryNames.pathOf(it.videoId) }
    }

    private val VARIOUS = Regex("""(?i)\b(various|varios)\b.*|unknown.*|desconocido.*""")

    /**
     * [song], downloaded already, put in the library as a starred one is: for a copy asked for by
     * hand. [albumArtist]: whose album is being copied, so that its songs stay together. True when
     * it was sent, false when it was there; what stops it is thrown as the settings say it.
     */
    suspend fun put(ctx: Context, song: Song, albumArtist: String?): Boolean = running.withLock {
        val main = albumArtist?.let { LibraryFiling.credited(it).firstOrNull() }?.takeUnless { VARIOUS.matches(it) || UploadCredits.isNobody(it) }
        when (val out = file(ctx.applicationContext, song, main)) {
            is Outcome.Added -> true
            is Outcome.There -> {
                TrackLog.d(TAG, "copy to pCloud: '${song.title}' is there already: ${out.path}")
                false
            }
            is Outcome.Later -> {
                TrackLog.d(TAG, "copy to pCloud: '${song.title}' · ${song.artist} not sent: ${out.detail}")
                throw WebDavClient.WebDavException(ctx.getString(out.why.text))
            }
        }
    }

    /** What was put in the library, told to the Mac; what can't be sent now goes later. */
    suspend fun tellMac() {
        runCatching { LibraryAdds.send() }.onFailure { if (it is CancellationException) throw it; TrackLog.w(TAG, "library adds: not sent yet: ${it.message}") }
    }

    private suspend fun file(ctx: Context, starred: Song, albumArtist: String? = null): Outcome {
        inLibrary(starred)?.let { return Outcome.There(it) }
        val saved = Downloads.localCopyOf(starred.videoId) ?: return Outcome.Later(Why.DOWNLOAD, "not downloaded yet", counts = false)
        if (LibraryIndex.count() == 0) return Outcome.Later(Why.TURN, "the library isn't listed yet", counts = false)
        val base = SeriesCatalog.libraryUrl() ?: return Outcome.Later(Why.FAILED, "no library in pCloud")
        if (PcloudPreset.hostOf(base) == null) return Outcome.Later(Why.FAILED, "no library in pCloud")

        val song = whole(starred).let { s ->
            // Kept as its channel put it up: under the names found for it, or given to it by you.
            val n = UploadNames.named(s, NAMES_WAIT_MS)
            if (n === s) s else n.copy(albumName = n.albumName.takeIf { n.albumId != null } ?: MetadataEdits.get(s)?.album)
        }
        val upload = starred.upload ?: song.upload
        // A fan's edit, a dub, a cover: a recording of its own, whatever it sounds like.
        val alone = UploadNames.alone(song)
        fun theirs(path: String) = !alone || LibraryNames.of(path).artist?.let { OwnFileMatcher.sameArtist(song.artist, it) } == true
        if (song.title.isBlank() || song.artist.isBlank()) return Outcome.Later(Why.FAILED, "YouTube Music doesn't say what it is")
        if (UploadCredits.isNobody(song.artist)) return Outcome.Later(Why.NAMES, "only the channel that put it up is known, not who sings it")
        if (song != starred) inLibrary(song)?.let { return Outcome.There(it) }
        // A file taken back by its name may have another song in it: only once it has been heard.
        val say = said(starred.videoId)
        val local = LibraryQuality.heard(ctx, saved) ?: saved.takeIf { say == Say.SURE && LibraryQuality.unsure(it) } ?: return if (LibraryQuality.unsure(Downloads.localCopyOf(starred.videoId) ?: saved)) {
            Outcome.Later(Why.UNSURE, "its download may be another version of the song")
        } else {
            Outcome.Later(Why.HEAR, "its download was taken back by its name and isn't known to be the song yet")
        }
        // The series it is of comes before its artist: its song there, or its folder.
        // An upload the catalog doesn't have: by the series the assistant said it is of, when it has a page.
        val series = runCatching { SongSeries.of(song) ?: UploadNames.seriesOf(song.videoId)?.takeIf { alone }?.let { SeriesLinker.pageOf(it) } }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        series?.rec?.takeIf(SongSeries::isLibraryRec)?.let { SongSeries.songOfRec(it) }?.let { f ->
            if (LibraryIndex.has(f.videoId)) LibraryNames.pathOf(f.videoId)?.let { return Outcome.There(it) }
        }
        LibraryQuality.alreadyThere(ctx, song, local)?.let { f ->
            LibraryNames.pathOf(f.videoId)?.takeIf(::theirs)?.let { p ->
                LibraryAdds.add(song.videoId, p, DownloadLayout.display(song.title), song.artist, namedBy(p.substringBeforeLast('/')), seconds(song), emptyList())
                return Outcome.There(p)
            }
        }
        val year = MetadataEdits.get(starred)?.year?.toIntOrNull()
        LibraryFiling.youtubeAlbum(song.albumId)?.let { noteAlbumCandidate(it) }
        val release = releaseOf(song) ?: LibraryFiling.Release(DownloadLayout.display(song.title), year.takeIf { alone }, single = true)
            // What a fan put together came out on nothing: it goes as a single.
            .takeIf { say == Say.SINGLE || alone }
        val drive = Drive(base, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value)
        val folders = folders(drive)
        if (folders.isEmpty()) return Outcome.Later(Why.FAILED, "the library couldn't be listed")
        val names = folders.keys.toList()
        val credits = LibraryFiling.credited(song.artist, song.artists.map { it.name }).let { c ->
            if (albumArtist == null) c else listOf(c.firstOrNull { OwnLibrary.samePerson(it, albumArtist) } ?: albumArtist) + c.filterNot { OwnLibrary.samePerson(it, albumArtist) }
        }

        val seriesRoot = series?.let { t -> SongSeries.foldersOf(t.page).firstNotNullOfOrNull { f -> drive.address(f)?.let { f to it } } }

        // 1. The main artist's folder. A group's name may read like a list ("Simon & Garfunkel"): whole first.
        var fresh: String? = null
        val root = seriesRoot?.first ?: when (val f = LibraryFiling.folderOf(albumArtist ?: song.artist, names, OwnLibrary::samePerson, ::filesIn).takeIf { it is Found.One } ?: artistFolder(credits.first(), names)) {
            is Found.One -> f.path
            is Found.Several -> {
                val path = FilingAssistant.artistFolder(song, credits, f.paths)?.path
                    ?: return Outcome.Later(Why.ARTIST, "which folder of ${f.paths} isn't clear")
                if (theirs(song, credits, path) != true) return Outcome.Later(Why.ARTIST, "'$path' isn't surely the folder of '${credits.first()}'")
                path
            }
            Found.None -> {
                // BitChord Audio: from a list of some hours ago: they may have a folder by now.
                if (System.currentTimeMillis() - foldersAt > FOLDERS_SURE_MS) { foldersAt = 0L; return file(ctx, starred, albumArtist) }
                val said = FilingAssistant.artistFolder(song, credits, names) ?: return Outcome.Later(Why.ARTIST, "no folder found for '${credits.first()}', and the assistant doesn't say")
                val own = said.path?.let { p ->
                    val sure = theirs(song, credits, p) ?: return Outcome.Later(Why.ARTIST, "'$p' isn't surely the folder of '${credits.first()}'")
                    if (!sure) TrackLog.d(TAG, "starred to pCloud: '$p' isn't the folder of '${credits.first()}', looked at twice")
                    p.takeIf { sure }
                }
                own ?: newArtistFolder(drive, song, credits)?.also { fresh = it } ?: return Outcome.Later(Why.NO_FOLDER, "'${credits.first()}' has no folder in the library")
            }
        }

        // 2. The album or single in it.
        val tree = if (fresh != null) emptyList() else drive.tree(seriesRoot?.second ?: folders.getValue(root))
        val files = tree.filterNot { it.isCollection }.mapNotNull { drive.pathOf(it.url) }.filter { "/." !in it }
        val dirs = tree.filter { it.isCollection }.mapNotNull { e -> drive.pathOf(e.url)?.let { it to e.url } }.toMap()
        val releases = LibraryFiling.releaseFolders(root, files)
        val title = DownloadLayout.display(song.title)
        val target: String
        val on: LibraryFiling.Release
        // Sung in another language, in a series that keeps those apart: there, as the others are.
        val dubs = if (seriesRoot != null && alone) LibraryFiling.dubsFolder(root, dirs.keys, OwnFileMatcher.dubTags(title)) else null
        val mapped = song.albumId?.let { id -> Releases.albumsById(listOf(id))[id]?.folders?.map { nfc(it.trim('/')) }?.filter { it in releases } }.orEmpty()
        if (dubs != null) { target = dubs; on = LibraryFiling.Release("${series!!.title} ${LibraryFiling.inLanguage(dubs)}", year, single = false) }
        else when (val f = if (mapped.size == 1) Found.One(mapped[0]) else release?.let { LibraryFiling.releaseFolder(releases, it) }) {
            is Found.One -> { target = f.path; on = release ?: namedBy(f.path) }
            Found.None -> if (seriesRoot != null) {
                on = release!!
                target = LibraryFiling.seriesFolder(root, dirs.keys, series.section, title, DownloadLayout.display(song.artist), on.copy(title = DownloadLayout.display(on.title)))
            } else { on = release!!; target = LibraryFiling.newReleaseFolder(root, dirs.keys, on.copy(title = DownloadLayout.display(on.title))) }
            is Found.Several, null -> {
                val offered = (f as? Found.Several)?.paths ?: releases
                val said = if (say == Say.SINGLE) FilingAssistant.Answer(null) else if (offered.isEmpty()) null else FilingAssistant.releaseFolder(song, credits, release, offered)
                val path = said?.path
                // Nothing to compare its name with: what is in it has to agree too.
                if (path != null && release == null &&
                    FilingAssistant.sameRelease(song, credits, path, files.filter { it.startsWith("$path/") }.map { it.substringAfterLast('/') }.take(40)) != true
                ) return Outcome.Later(Why.RELEASE, "'$path' isn't surely the release it is on")
                when {
                    path != null -> { target = path; on = release ?: namedBy(path) }
                    // It is none of them, and what it came out on is known.
                    said != null && release != null -> { on = release; target = LibraryFiling.newReleaseFolder(root, dirs.keys, on.copy(title = DownloadLayout.display(on.title))) }
                    else -> return Outcome.Later(Why.RELEASE, "the release it is on isn't clear")
                }
            }
        }

        // 3. The other artists who have a folder: an alias there, made by the Mac.
        // In a series' folder, the main one's too.
        val aliases = credits.drop(if (seriesRoot != null) 0 else 1).mapNotNull { (artistFolder(it, names) as? Found.One)?.path }.filter { it != root }.distinct()

        // 4. The file, unless that very song is in the folder under some other name.
        val here = files.filter { it.substringBeforeLast('/') == target }
        (LibraryFiling.sameSong(song.title, here) ?: LibraryFiling.sameSong(title, here))?.takeIf(::theirs)?.let { p ->
            if (!p.endsWith(".alias", ignoreCase = true)) LibraryAdds.add(song.videoId, p, title, song.artist, on, seconds(song), aliases)
            return Outcome.There(p)
        }
        // Or in another of theirs, under a name written in another way: as long as this one, and the same sound.
        LibraryQuality.sameSound(ctx, song.videoId, seconds(song), local, LibraryIndex.under(LibraryRoot.name + "/" + root).values.toList())?.let { f ->
            LibraryNames.pathOf(f.videoId)?.takeIf(::theirs)?.let { p ->
                LibraryAdds.add(song.videoId, p, title, song.artist, namedBy(p.substringBeforeLast('/')), seconds(song), emptyList())
                return Outcome.There(p)
            }
        }
        val ready = prepare(ctx, song, local, title, credits.first(), on) ?: return Outcome.Later(Why.FAILED, "its file couldn't be made ready")
        try {
            val number = if (dubs != null) null else DownloadLayout.lookUpTrackNumber(song) ?: 1.takeIf { on.single }
            val name = LibraryFiling.fileName(number, title, DownloadLayout.display(song.artist), on, ready.extension, noAlbum = dubs != null)
            val path = "$target/$name"
            // Before a new artist's folder is made: whatever happens next, theirs is found, not made again in another kind.
            val known = dirs + folders + kinds + listOfNotNull(seriesRoot)
            if (fresh != null) forgetFolders()
            val dir = drive.folder(target, known)
            val url = WebDavClient.joinUrl(dir, name)
            val was = WebDavClient.exists(url, drive.user, drive.pass).getOrThrow()
            if (!was) {
                val result = ready.inputStream().use { s ->
                    WebDavClient.putFile(url, s, ready.length(), WebDavUploads.mimeFor(ready.extension), drive.user, drive.pass, overwrite = false).getOrThrow()
                }
                if (result == WebDavClient.PutResult.AlreadyExists) return Outcome.There(path)
                if (WebDavClient.arrived(url, ready) == false) {
                    WebDavClient.delete(url, drive.user, drive.pass) // Its own, put there a moment ago.
                    return Outcome.Later(Why.FAILED, "it didn't arrive in pCloud as it was sent")
                }
            }
            LibraryAdds.add(song.videoId, path, title, song.artist, on, seconds(song), aliases, upload, alone, MetadataEdits.get(starred)?.comment)
            TrackLog.d(TAG, "starred to pCloud: '${song.title}' put in $path" + if (aliases.isEmpty()) "" else " — alias asked for in ${aliases.joinToString()}")
            // The library knows it from now on, without waiting for the night.
            // pCloud takes some seconds to list a file in a folder just made: then once more.
            runCatching { if (!WebDavRepository.lookAt(root)) { delay(LISTED_AFTER_MS); WebDavRepository.lookAt(root) } }.onFailure { if (it is CancellationException) throw it }
            return if (was) Outcome.There(path) else Outcome.Added(path)
        } finally {
            ready.delete()
        }
    }

    private fun nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

    /** The release a folder is, by its own name. */
    private fun namedBy(folder: String): LibraryFiling.Release {
        val name = folder.substringAfterLast('/')
        val year = Regex("""^((?:19|20)\d{2})\s+-\s+""").find(name)
        return LibraryFiling.Release(name.removePrefix(year?.value.orEmpty()), year?.groupValues?.get(1)?.toInt(), LibraryNames.inSingles("$folder/x"))
    }

    // ── What the song is ───────────────────────────────────────────────────

    /** [s] with its artists and album, from YouTube Music when the row it was starred on didn't say; a video as the song it is of. */
    private suspend fun whole(s: Song): Song {
        // BitChord Audio: starred on a series' page, its album is the page's, which YouTube Music doesn't know.
        var song = s.copy(albumId = LibraryFiling.youtubeAlbum(s.albumId))
        if (song.isVideo) YtMusicRepository.songReleaseOf(song)?.let { song = it.copy(videoId = s.videoId) }
        if (song.title.isBlank() || UploadCredits.isNobody(song.artist) || song.albumId == null || song.artists.isEmpty()) {
            val l = YtMusicRepository.trackLinks(song.videoId).getOrThrow()
            song = song.copy(
                title = song.title.ifBlank { l.title },
                artist = song.artist.takeUnless(UploadCredits::isNobody) ?: l.artist,
                artists = song.artists.ifEmpty { l.artists },
                albumId = song.albumId ?: l.albumId,
                albumName = song.albumName ?: l.albumName,
                durationText = song.durationText ?: l.durationText,
                thumbnailUrl = song.thumbnailUrl ?: l.thumbnailUrl,
                upload = song.upload ?: l.upload,
            )
        }
        return song
    }

    /** The assistant searches the web: it may take a while, and nobody is waiting for it. */
    private const val NAMES_WAIT_MS = 150_000L

    private val YEAR = Regex("""\b(?:19|20)\d{2}\b""")
    private val SINGLE = Regex("""(?i)\b(single|sencillo)\b""")

    /** What [song] came out on: the Mac's mapping, else its page on YouTube Music. Null when it isn't on a release. */
    private suspend fun releaseOf(song: Song): LibraryFiling.Release? {
        val id = song.albumId ?: return null
        Releases.cachedAlbum(id)?.takeIf { it.year != null && it.title.isNotBlank() }?.let {
            return LibraryFiling.Release(it.title, it.year, SINGLE.containsMatchIn(it.type))
        }
        val page = YtMusicRepository.browseSongs(id).getOrThrow()
        val title = page.header?.title?.takeIf { it.isNotBlank() } ?: song.albumName ?: return null
        val line = page.header?.subtitle.orEmpty()
        val single = SINGLE.containsMatchIn(line) || (page.songs.size == 1 && OwnFileMatcher.key(title) == OwnFileMatcher.key(song.title))
        return LibraryFiling.Release(title, YEAR.findAll(line).lastOrNull()?.value?.toInt(), single)
    }

    // ── The library's folders ──────────────────────────────────────────────

    internal class Drive(base: String, val user: String, val pass: String) {
        val base = base.trimEnd('/') + "/"

        /** The path in the library of an address pCloud gave. */
        fun pathOf(url: String): String? =
            LibraryRoot.relative("/" + WebDavConfig.pathKey(WebDavConfig.idFor(url.trimEnd('/'))).removePrefix("w:"))?.takeIf { it.isNotEmpty() }

        suspend fun inside(url: String): Map<String, String> =
            WebDavClient.listFolders(url.trimEnd('/') + "/", user, pass).getOrThrow().mapNotNull { e -> pathOf(e.url)?.let { it to e.url } }.toMap()

        /** The address pCloud gives the folder [path]; null when there is none. */
        suspend fun address(path: String): String? {
            var url = base
            val p = path.split('/')
            for (depth in 1..p.size) url = inside(url)[p.take(depth).joinToString("/")] ?: return null
            return url
        }

        suspend fun tree(url: String): List<WebDavClient.Entry> = WebDavClient.wholeTree(url.trimEnd('/') + "/", user, pass).getOrThrow()

        /** The address of the folder [path], made with the ones above it when it isn't there; those in [known] by the address pCloud gave them. */
        suspend fun folder(path: String, known: Map<String, String>): String {
            known[path]?.let { return it.trimEnd('/') }
            val above = path.substringBeforeLast('/', "")
            val at = if (above.isEmpty()) base.trimEnd('/') else folder(above, known)
            return WebDavClient.joinUrl(at, path.substringAfterLast('/')).also { WebDavClient.ensureCollection(it, user, pass).getOrThrow() }
        }
    }

    @Volatile private var folders: Map<String, String> = emptyMap()
    @Volatile private var kinds: Map<String, String> = emptyMap()
    @Volatile private var foldersAt = 0L

    /** Every artist's folder in the library as pCloud has them now, with its address. */
    private suspend fun folders(drive: Drive): Map<String, String> {
        fun known() = folders.isNotEmpty() && System.currentTimeMillis() - foldersAt in 0 until FOLDERS_FRESH_MS
        if (known()) return folders
        if (foldersAt == 0L && !foldersRead) {
            foldersRead = true
            readFolders(drive.base)
            if (known()) return folders
        }
        JapaneseReading.prepare() // The names in kanji are compared by their reading.
        val top = drive.inside(drive.base)
        val all = LinkedHashMap(top)
        val sorts = LinkedHashMap<String, String>()
        for ((path, url) in top) if (ArtistFolders.isOtherArtists(path)) {
            val inside = drive.inside(url)
            all += inside
            for ((kind, address) in inside) if (LibraryNames.isSorting(kind.substringAfterLast('/'))) {
                sorts[kind] = address
                all += drive.inside(address)
            }
        }
        // Side projects, wherever the library's files or the Mac's links have some.
        val parents = (LibraryLinks.folders() + LibraryIndex.folders()).mapNotNull { f ->
            val p = f.split('/')
            p.indexOfFirst(LibraryFiling::isProjects).takeIf { it > 0 }?.let { p.take(it + 1).joinToString("/") }
        }.distinct()
        for (parent in parents) {
            var url = top[parent.substringBefore('/')] ?: continue
            for (depth in 2..parent.count { it == '/' } + 1) url = drive.inside(url)[parent.split('/').take(depth).joinToString("/")] ?: break
            if (drive.pathOf(url) == parent) all += drive.inside(url)
        }
        val artists = LibraryFiling.artistFolders(all.keys, LibraryNames::isSeries)
        kinds = sorts
        folders = artists.mapNotNull { a -> all[a]?.let { a to it } }.toMap()
        foldersAt = System.currentTimeMillis()
        saveFolders(drive.base)
        TrackLog.d(TAG, "starred to pCloud: ${folders.size} artists' folders in the library")
        return folders
    }

    @Volatile private var foldersRead = false
    private fun foldersFile() = app?.let { File(it.filesDir, "library_folders.json") }

    /** BitChord Audio: the folders as listed in an earlier run, for the same library. */
    private fun readFolders(base: String) {
        runCatching {
            val o = org.json.JSONObject(foldersFile()?.takeIf { it.isFile }?.readText() ?: return)
            if (o.optString("base") != base) return
            fun map(k: String) = o.getJSONObject(k).let { m -> m.keys().asSequence().associateWith { m.getString(it) } }
            kinds = map("kinds")
            folders = map("folders")
            foldersAt = o.getLong("at")
        }
    }

    /** The folders are listed again before the next song, also after a restart. */
    private fun forgetFolders() {
        foldersAt = 0L
        foldersRead = true
        foldersFile()?.let { f -> if (f.exists() && !f.delete()) f.writeText("") }
    }

    private fun saveFolders(base: String) {
        runCatching {
            foldersFile()?.writeText(
                org.json.JSONObject().put("base", base).put("at", foldersAt)
                    .put("kinds", org.json.JSONObject(kinds)).put("folders", org.json.JSONObject(folders)).toString(),
            )
        }
    }

    private fun filesIn(folder: String): Int = LibraryIndex.under(LibraryRoot.name + "/" + folder).size

    /** [artist]'s folder: by its name in any script, else the one the Mac's mapping and the library's files put their music in. */
    private suspend fun artistFolder(artist: String, names: List<String>): Found {
        val same = OwnLibrary::samePerson
        val found = LibraryFiling.folderOf(artist, names, same, ::filesIn)
        if (found != Found.None) return found
        // Their own songs, not those they only take part in; and most of what the folder has.
        val theirs = OwnLibrary.songsBy(artist).filter { s -> same(artist, LibraryFiling.credited(s.artist).firstOrNull().orEmpty()) }
            .mapNotNull { Releases.folderOf(it.videoId) }
        val albums = Releases.artistFor(artist)?.albums?.take(60)?.let { Releases.albumsById(it).values }.orEmpty()
            .filter { same(artist, it.artist) }.flatMap { it.folders }.map { nfc(it.trim('/')) }
        for (paths in listOf(theirs, albums)) {
            val (folder, n) = paths.mapNotNull { LibraryFiling.under(it, names) }.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: continue
            val whole = if (paths === theirs) filesIn(folder) else paths.size
            if (n >= 3 && n * 2 > whole) return Found.One(folder)
        }
        // A name in kanji the catalogues give for a romaji one may be somebody else's: only for the assistant to choose from.
        val maybe = runCatching { JapaneseNames.ofArtist(artist) }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
            .flatMap { other -> names.filter { same(other, it.substringAfterLast('/')) } }.distinct()
        return if (maybe.isEmpty()) Found.None else Found.Several(maybe)
    }

    /** Whether the folder [path] the assistant chose is the main artist's: by its name, else by a second look at whose music is in it. Null: not clear. */
    private suspend fun theirs(song: Song, credits: List<String>, path: String): Boolean? {
        if (OwnLibrary.samePerson(credits.first(), path.substringAfterLast('/'))) return true
        val inside = LibraryIndex.under(LibraryRoot.name + "/" + path).values.asSequence().take(400)
            .mapNotNull { WebDavRepository.song(it)?.artist?.takeIf(String::isNotBlank) }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(15).map { it.key }
        return FilingAssistant.sameArtist(song, credits, path, inside)
    }

    /** A folder for a main artist who has none, unless you turned it off: among the other artists, in the kind it belongs to. */
    private suspend fun newArtistFolder(drive: Drive, song: Song, credits: List<String>): String? {
        if (!_newArtists.value) return null
        if (kinds.isEmpty()) folders(drive)
        val kind = FilingAssistant.kindFolder(song, credits, kinds.keys.toList())?.path ?: return null
        return "$kind/" + LibraryFiling.clean(DownloadLayout.display(credits.first()), 150)
    }

    // ── The file ───────────────────────────────────────────────────────────

    private val LOSSLESS = setOf("audio/flac", "audio/alac", "audio/raw", "audio/x-wav")
    private val OPUS = setOf("audio/opus", "audio/vorbis")

    private fun formatOf(f: File): String? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(f.absolutePath)
            (0 until ex.trackCount).firstNotNullOfOrNull { i -> ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.takeIf { it.startsWith("audio/") } }
        } catch (e: Exception) {
            null
        } finally {
            ex.release()
        }
    }

    private fun lengthOf(f: File): Long = MediaMetadataRetriever().let { r ->
        try {
            r.setDataSource(f.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            r.release()
        }
    }

    private fun hasPicture(f: File): Boolean = MediaMetadataRetriever().let { r ->
        try {
            r.setDataSource(f.absolutePath)
            r.embeddedPicture != null
        } catch (e: Exception) {
            false
        } finally {
            r.release()
        }
    }

    /**
     * A copy of the download ready for the library, the phone's own left as it is: tagged, with its
     * cover, and an .m4a when it was lossless or Opus (the library keeps neither). Null when that
     * can't be done.
     */
    private suspend fun prepare(ctx: Context, song: Song, local: String, title: String, main: String, release: LibraryFiling.Release): File? {
        val dir = File(ctx.cacheDir, "to-library").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val uri = Uri.parse(local)
        val ext = WebDavUploads.extensionFor(ctx, song.copy(localUri = local, localPath = uri.path?.takeIf { uri.scheme == "file" }))
        var f = File(dir, "song.$ext")
        val input = if (uri.scheme == "file") File(uri.path!!).inputStream() else ctx.contentResolver.openInputStream(uri) ?: return null
        input.use { i -> f.outputStream().use { i.copyTo(it) } }
        val format = formatOf(f) ?: return null
        val lossless = format in LOSSLESS || ext in setOf("flac", "wav", "aiff", "aif", "alac")
        if (lossless || format in OPUS) {
            val made = File(dir, "made.m4a")
            val length = lengthOf(f)
            val ok = Transcoder.toAac320(f, made, if (lossless) 320_000 else 256_000)
            f.delete()
            if (!ok || length <= 0 || kotlin.math.abs(lengthOf(made) - length) > 2_000) { made.delete(); return null }
            f = made
        }
        // Downloads made before tags were kept in one place: the cover was in the one the library doesn't read.
        if (f.extension == "m4a") {
            val bytes = f.readBytes()
            Mp4Tagger.together(bytes).let { if (it !== bytes) f.writeBytes(it) }
        }
        val cover = if (hasPicture(f)) null else listOfNotNull(Downloads.savedArtwork(song.videoId), song.thumbnailUrl)
            .firstNotNullOfOrNull { CoverWriter.fetch(it.replace(Regex("=w\\d+-h\\d+.*$"), "=w1200-h1200")) }
        TagWriter.intoLocalFile(
            f,
            TagWriter.Change(
                text = CoverTags.Text(
                    title = title, artist = DownloadLayout.display(song.artist), album = DownloadLayout.display(release.title),
                    albumArtist = DownloadLayout.display(main), year = release.year?.toString(),
                    track = (DownloadLayout.lookUpTrackNumber(song) ?: 1.takeIf { release.single })?.toString(),
                ),
                cover = cover,
            ),
        )
        if (!hasPicture(f)) TrackLog.w(TAG, "starred to pCloud: '${song.title}' has no cover")
        return f.takeIf { it.length() > 0 }
    }
}
