package com.music.bitchord.download

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.music.bitchord.data.DebugLog as Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.DownloadQuality
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.AudioCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.OutputStream
import java.io.File
import java.util.Locale

/** Where a track is between "not on this device" and "on it". */
sealed interface DownloadState {

    /** Accepted, waiting for the one in front of it. */
    data object Queued : DownloadState

    /** [fraction] is 0f until the length is known, which is the first thing asked for. */
    data class Running(val fraction: Float) : DownloadState

    data class Failed(val reason: String) : DownloadState
}

/**
 * The download queue, and the record of what came out of it.
 *
 * Split deliberately into two pieces of state that look similar and behave
 * nothing alike:
 *
 *  - [active] is what is happening now — queued, running, just failed. It lives
 *    in memory, is driven by [DownloadService], and is empty on a cold start
 *    because a download interrupted by the process dying did not happen.
 *  - [saved] is what exists on disk, keyed by videoId and remembered across
 *    launches. It is the only way the app can answer "do I already have this?"
 *    without a media-store query per row, and the only way it knows *which*
 *    file a track corresponds to when asked to delete it.
 *
 * [saved] is a claim about a folder this app does not own. The user is expected
 * to manage Downloads with a file manager, so an entry here can outlive the
 * file it names — which is why every read of it goes through [savedUri], and
 * why that verifies before it answers.
 */
object Downloads {

    private const val TAG = "BitChord"
    private const val KEY_SAVED_METADATA = "downloaded_tracks_metadata"
    private const val KEY_SAVED_COLLECTIONS = "downloaded_collections"

    /** BitChord Audio: the list of downloads as a file, for its copy on the sync server ([writeCopy]). */
    const val COPY = "downloads_list.json"

    /** BitChord Audio: that copy, come back from the server to a phone that had none ([takeCame]). */
    const val CAME = "downloads_list_came.json"

    private lateinit var prefs: SharedPreferences
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), String.serializer())
    private val metadataSerializer = MapSerializer(String.serializer(), SavedSongMetadata.serializer())
    private val collectionSerializer = MapSerializer(String.serializer(), SavedCollection.serializer())

    private val _active = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val active: StateFlow<Map<String, DownloadState>> = _active.asStateFlow()

    /**
     * Ids asked for as part of a release's own download tap, by the browseId
     * that was tapped.
     *
     * [active] is one flat map for the whole app — a track queued from one
     * release is still the same row if it happens to sit in another release
     * too, and correctly so. But that means a release page can't tell "one of
     * my tracks is queued" apart from "one of my tracks is queued *because I
     * was asked for*" just by scanning [active] for its own ids: two releases
     * that happen to share a track would both read as downloading the moment
     * either one is. This is what lets a release's header ask the narrower
     * question instead — never pruned explicitly, since a stale id here is
     * harmless once it drops out of [active].
     */
    private val _requested = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val requested: StateFlow<Map<String, Set<String>>> = _requested.asStateFlow()

    /** Record that [videoIds] were asked for as [browseId]'s own release. */
    fun markRequested(browseId: String, videoIds: Collection<String>) {
        if (videoIds.isEmpty()) return
        _requested.update { it + (browseId to (it[browseId].orEmpty() + videoIds)) }
    }

    private val _saved = MutableStateFlow<Map<String, String>>(emptyMap())

    /** videoId to the uri of the file saved for it. */
    val saved: StateFlow<Map<String, String>> = _saved.asStateFlow()

    private val _savedMetadata = MutableStateFlow<Map<String, SavedSongMetadata>>(emptyMap())

    private val _collections = MutableStateFlow<Map<String, SavedCollection>>(emptyMap())

    /**
     * The releases that were downloaded *as* releases, by the id they were asked
     * for under.
     *
     * Read by the Downloads page so a batch download reads back as the thing
     * that was tapped. Exposed rather than kept private because the page is a
     * snapshot and has to be retaken when this changes — see
     * [collectionsAmong], which is what turns it into something drawable.
     */
    val collections: StateFlow<Map<String, SavedCollection>> = _collections.asStateFlow()

    /** Waiting, in the order asked for. Guarded by [lock]. */
    private val pending = LinkedHashMap<String, Song>()

    private val lock = Any()

    /**
     * The tracks taken off the queue and not yet finished, to the job fetching
     * each — null in the gap between a worker claiming a track and its job
     * existing.
     *
     * A map rather than the single slot this used to be, because several
     * downloads run at once now. That plurality is the only reason it is here:
     * [cancel] has to find *this* track's job among several, and a worker
     * claiming the next track must not be able to step on another worker's.
     * Guarded by [lock].
     */
    private val running = LinkedHashMap<String, Job?>()

    /**
     * fork: the claims in [running] that belong to a [downloadNow] batch (a playlist check's own
     * job), not to [DownloadService]. The service going away says nothing about those. Guarded by [lock].
     */
    private val batchClaims = HashSet<String>()

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = context.getSharedPreferences("bitchord_settings", Context.MODE_PRIVATE)
        _saved.value = runCatching {
            json.decodeFromString(serializer, prefs.getString(KEY_SAVED, null) ?: "{}")
        }.getOrDefault(emptyMap())
        _savedMetadata.value = runCatching {
            json.decodeFromString(metadataSerializer, prefs.getString(KEY_SAVED_METADATA, null) ?: "{}")
        }.getOrDefault(emptyMap())
        _collections.value = runCatching {
            json.decodeFromString(collectionSerializer, prefs.getString(KEY_SAVED_COLLECTIONS, null) ?: "{}")
        }.getOrDefault(emptyMap())
        // BitChord Audio: better copies for what's downloaded, on Wi-Fi.
        DownloadUpgrader.start(context)
        // BitChord Audio: Artist/Album folders and tidy names, existing downloads too.
        DownloadLayout.init(context)
        DownloadSkips.init(context)
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO + com.music.bitchord.data.JobCost("Downloads")).launch {
            takeCame(context.applicationContext)
            // BitChord Audio: downloads whose file was deleted outside the app (a file manager, the
            // whole Music/BitChord folder) are forgotten at once, so they can be downloaded again.
            runCatching { getDownloadedSongs(context.applicationContext) }
            runCatching { DownloadLayout.reorganise(context.applicationContext) }
            // BitChord Audio: which downloads on the phone are FLAC (kept as they were when
            // made from a FLAC file of the library), listed in the log once a run.
            runCatching { logFlacDownloads() }
            runCatching { DownloadUpgrader.replaceFlacs(context.applicationContext) }
            runCatching { publishHidden(context.applicationContext) }
            // BitChord Audio: Music/BitChord follows Biblioteca — each time the song links are
            // read anew, downloads of the library's songs go where the library has them now.
            com.music.bitchord.data.library.LibraryLinks.version.collect { v ->
                if (v > 0) {
                    runCatching { nameAsFiles() }
                    com.music.bitchord.data.NightShift.work("downloads' folders", quiet = true) {
                        runCatching { DownloadLayout.followLibrary(context.applicationContext) }
                            .onFailure { Log.w(TAG, "download mirror failed: ${it.message}") }
                    }
                }
            }
        }
    }

    // ---- Asking -------------------------------------------------------------

    /**
     * Queue [song], and make sure something is draining the queue.
     *
     * A track already saved, queued or running is left alone rather than
     * doubled — the menu row shows which of those it is, but a second tap
     * before the sheet updates should still be a no-op.
     *
     * The Wi-Fi-only check is here rather than only at the tap because this is
     * the one door into the queue, and a setting that can be bypassed by a
     * caller that forgot about it is not a setting. Callers that can say
     * something better than a failed row — a single toast for a whole album, say
     * — check [AppSettings.downloadsAllowedNow] themselves first; this is what
     * catches the rest.
     *
     * @param from what release this track was asked for as part of, when it was
     *   one of many. Carried no further than [DownloadSession], which is the
     *   only thing that has to say *why* forty tracks are in the queue.
     */
    fun enqueue(context: Context, song: Song, from: String? = null) {
        val id = song.videoId
        // A copy straight out of the song cache spends no data, so the Wi-Fi
        // rule has nothing to say about it.
        if (!AppSettings.downloadsAllowedNow && !servableFromCache(id)) {
            // Distinct from the duplicate-tap no-op below: nothing is in flight
            // here to leave alone, and a refusal nobody is told about reads as a
            // dead button. A download already queued or running started on a
            // connection that allowed it and is none of this check's business.
            val inFlight = _active.value[id]
            if (inFlight !is DownloadState.Queued && inFlight !is DownloadState.Running) {
                DownloadSession.queued(song, from)
                fail(id, WIFI_ONLY_REFUSAL)
            }
            return
        }
        synchronized(lock) {
            if (id in pending || id in running) return
            pending[id] = song
            // fork: published under the lock [cancel] takes (Desktop Revived 8bb8152d): after it, a
            // cancel in between found no row and this "Queued" then stayed with nothing to run it.
            _active.update { it + (id to DownloadState.Queued) }
        }
        DownloadSession.queued(song, from)

        val app = context.applicationContext
        runCatching {
            ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
        }.onFailure {
            // Refused only when the app has no window and no exemption, which
            // means the queue has nothing to drain it and would sit there
            // looking accepted forever.
            // fork: refused (no window, or the day's data-sync time used up): the app drains it itself.
            Log.w(TAG, "could not start the download service: ${it.message}")
            drainInApp(app)
        }
    }

    /**
     * Tracks asked for from the Cached songs folder, which are saved from the
     * cache's own complete copy when it holds one — see [AudioCache.completeCopyOf].
     *
     * Kept apart from every other download on purpose. Anywhere else the
     * listener is asking for the Download quality setting, which can be a
     * lossless file a source holds; from the folder they are asking for the
     * song they already have, and taking that copy is instant and works
     * offline. Any download still falls back to the cache when the network
     * route fails — see [prepare].
     */
    private val fromCache = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** How long a download waits for the names of a channel's upload ([com.music.bitchord.data.cleanup.UploadNames]). */
    private const val NAMES_WAIT_MS = 45_000L

    /** Marks [videoIds] as wanted from the song cache; see [fromCache]. Call before [enqueue]. */
    fun preferCachedCopy(videoIds: Collection<String>) {
        fromCache += videoIds
    }

    /**
     * Whether [videoId] was asked for from the cache and the cache can serve
     * it whole — a download that needs no network at all. Reads the cache's
     * index and the first bytes of one file.
     */
    fun servableFromCache(videoId: String): Boolean =
        videoId in fromCache && AudioCache.completeCopyOf(videoId)?.let(::cachedRoute) != null

    /**
     * Drop [videoId] from the queue, or stop it if it is one of the ones
     * running.
     *
     * Dropping it from [running] is what makes this safe in the gap between a
     * track being dequeued and its job existing: a cancel landing in that
     * window finds no job to stop, but [onRunning] then finds the id it was
     * told to run is no longer wanted, and stops it on arrival.
     */
    fun cancel(videoId: String) {
        val job = synchronized(lock) {
            pending.remove(videoId)
            clear(videoId) // fork: under the lock, as enqueue publishes its row: after it, a tap again in between lost its Queued row
            if (videoId !in running) return@synchronized null
            running.remove(videoId)
        }
        job?.cancel()
        // A download the user called off is not something they need reminding to
        // check on, so it leaves the manager rather than sitting in it as a
        // permanent "cancelled" row.
        DownloadSession.forget(videoId)
    }

    /**
     * Fetch [songs] here and now, for a caller with no window to start
     * [DownloadService] from: Android refuses a background job that, so
     * [PlaylistSync] does the work inside the job itself instead.
     *
     * Claims the tracks in [running] rather than queueing them in [pending], so
     * the service can't pick up a track only to have it die with this job. They
     * still show in the manager, and [cancel] still stops them.
     *
     * Holds its caller until every track has settled, and cancelling the caller
     * abandons what is unfinished without trace.
     *
     * @return the ids nobody needs to come back to: saved, called off by the
     *   listener, or already in flight from a tap. A track that failed, or was
     *   never reached, is not among them.
     */
    internal suspend fun downloadNow(context: Context, songs: List<Song>, from: String?): Set<String> {
        val handled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val claimed = synchronized(lock) {
            songs.filter { song ->
                val id = song.videoId
                if (id in pending || id in running) {
                    handled += id
                    false
                } else {
                    running[id] = null
                    batchClaims += id // fork
                    true
                }
            }
        }
        claimed.forEach { song ->
            _active.update { it + (song.videoId to DownloadState.Queued) }
            DownloadSession.queued(song, from)
        }
        val slots = Semaphore(BATCH_WORKERS)
        try {
            coroutineScope {
                claimed.forEach { song ->
                    launch {
                        slots.withPermit {
                            val id = song.videoId
                            if (synchronized(lock) { id !in running }) {
                                handled += id
                                return@withPermit
                            }
                            if (!AppSettings.downloadsAllowedNow) return@withPermit
                            val job = launch { run(context, song) }
                            onRunning(id, job)
                            job.join()
                            val calledOff = synchronized(lock) { id !in running }
                            if (calledOff || id in _saved.value) handled += id
                        }
                    }
                }
            }
        } finally {
            claimed.forEach { song ->
                val id = song.videoId
                synchronized(lock) { batchClaims -= id } // fork
                onIdle(id)
                // A failure stays up to be read; a track this batch never got
                // to the end of has nothing to report.
                val state = _active.value[id]
                if (state is DownloadState.Queued || state is DownloadState.Running) {
                    clear(id)
                    DownloadSession.forget(id)
                }
            }
        }
        return handled
    }

    // ---- The record ---------------------------------------------------------

    /**
     * The file saved for [videoId], or null — pruning the record if the file
     * has been deleted from under it.
     *
     * Touches the filesystem, so call it off the main thread.
     */
    suspend fun savedUri(context: Context, videoId: String): Uri? = withContext(Dispatchers.IO) {
        val recorded = _saved.value[videoId] ?: return@withContext null
        val uri = recorded.toUri()
        if (DownloadStore.exists(context, uri)) return@withContext uri
        Log.d(TAG, "$videoId was downloaded but the file is gone; forgetting it")
        forgetGone(recorded)
        null
    }

    /**
     * True when [uriString] names a `file://` path that is not there.
     *
     * Deliberately answers only for `file://`, and deliberately cheaply: this is
     * called from [Song.toMediaItem], which runs on the main thread once per
     * item for a whole queue. A `stat` is a few microseconds and safe at that
     * rate; the `openFileDescriptor` a `content://` uri would need is a binder
     * round trip, and three hundred of those while building a queue is a frame
     * budget gone. Stale `content://` records are left to
     * [PlaybackService.recoverFrom], which catches every scheme at the moment a
     * read actually fails and costs nothing until then.
     *
     * False for anything unparseable, which keeps "I could not tell" out of the
     * "the file is missing" answer — the caller drops a uri on a true here.
     */
    fun isMissingLocalFile(uriString: String): Boolean {
        if (!uriString.startsWith("file://")) return false
        val path = runCatching { uriString.toUri().path }.getOrNull() ?: return false
        return !File(path).exists()
    }

    /**
     * As [savedUri], but synchronous and without a [Context] parameter — for
     * [Song.toMediaItem], which builds a [MediaItem] on whatever thread that
     * happens to run on and has neither a suspend context nor a [Context] in
     * hand to reach [DownloadStore.exists] with.
     *
     * Without this, a record surviving the file it names — deleted by a file
     * manager, or a folder wiped out from under the app — sent the player a
     * `file://` uri to a path that is simply not there. Nothing downstream
     * checks that either: [AudioCache.playbackFactory] hands `file://` and
     * `content://` uris straight to [androidx.media3.datasource.FileDataSource],
     * which fails with `ERROR_CODE_IO_FILE_NOT_FOUND` — retried a handful of
     * times and then given up on, so the track just refuses to play, with
     * nothing to say why.
     *
     * Prunes the record on the way past, the same as [savedUri]: a claim that
     * has just been shown to be false is not worth keeping to be shown false
     * again on the next play.
     */
    /**
     * BitChord Audio: the downloaded copy of the song [videoId] is, under any of its ids —
     * the liked YouTube track, your pCloud file matched to it, a local like's link, the
     * Saavn stand-in. A song you downloaded plays from the phone, whatever id is queued.
     * Cheap: only lookups already in memory, so it may run on the main thread.
     */
    fun localCopyOf(videoId: String): String? {
        verifiedSavedUri(videoId)?.let { return it }
        val saved = _saved.value
        return copiesOf(videoId, saved).firstOrNull()?.let(::verifiedSavedUri)
    }

    /** The downloads among [saved], under other ids, that play for the song [videoId] is. */
    private fun copiesOf(videoId: String, saved: Map<String, String>): List<String> {
        if (saved.isEmpty()) return emptyList()
        val ids = LinkedHashSet<String>()
        runCatching { ids += com.music.bitchord.data.LocalLikes.sameAs(videoId) }
        // BitChord Audio: every id song-links.json gives the recording (another YouTube release
        // of it, your file): its download is this song's too — not fetched a second time.
        runCatching { ids += com.music.bitchord.data.library.LibraryLinks.membersOf(videoId) }
        runCatching { com.music.bitchord.data.sources.SourceMap.entry(videoId)?.file?.let { ids += it } }
        runCatching { ids += com.music.bitchord.data.sources.SourceMap.idsForFile(videoId) }
        ids.remove(videoId)
        ids.removeAll { com.music.bitchord.data.sources.NotSame.blocked(videoId, it) }
        // BitChord Audio: another id's download is this song's only when it lasts as long as the
        // song (±[LENGTH_SLACK_S]) — a link made by the title alone joined 'ココロオドル' by M.Y.O
        // (3:50, downloaded under its YouTube id) to nobodyknows+'s original in Biblioteca (4:12),
        // and the phone played the one for the other. Unknown lengths change nothing.
        val expected = expectedSeconds(videoId)
        return ids.filter { it in saved && sameLength(videoId, it, expected) }
    }

    /** BitChord Audio: how long the song [videoId] is, from the song links (Biblioteca's file) or Liked Music. */
    private fun expectedSeconds(videoId: String): Int? =
        runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(videoId)?.seconds }.getOrNull()
            ?.takeIf { it > 0 }?.let { kotlin.math.round(it).toInt() }
            ?: runCatching { com.music.bitchord.data.LikedMusicCache.songOf(videoId)?.durationText }.getOrNull()?.let(::secondsOf)

    private val otherLength = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun sameLength(videoId: String, other: String, expected: Int?): Boolean {
        if (com.music.bitchord.data.sources.HeardLinks.isSameRecording(videoId, other)) return true
        if (expected == null) return true
        val own = _savedMetadata.value[other]?.durationText?.let(::secondsOf) ?: return true
        if (kotlin.math.abs(own - expected) <= LENGTH_SLACK_S) return true
        if (otherLength.add("$videoId/$other")) {
            Log.d(TAG, "$videoId: the download of $other ('${_savedMetadata.value[other]?.title}', ${own}s) is not this song (${expected}s); not played for it")
        }
        return false
    }

    /**
     * BitChord Audio: the download to play for [videoId] — [localCopyOf] — checked by length
     * when the song's is known ([seconds]): a download more than a few seconds off is another
     * version (a live take, the video's cut), so online the song itself streams instead;
     * offline the download still plays rather than nothing. Within that, a download of the
     * song always wins over any copy from the network or the server (Diver, downloaded,
     * played from JioSaavn's extended album because a fingerprint check said "another
     * recording" of what was the same 3-minute song).
     */
    fun playableCopyOf(videoId: String, seconds: Int? = null): String? {
        // BitChord Audio: a row marked as downloaded plays that download, found by its name too.
        val direct = localCopyOf(videoId)
        val foundId = if (direct == null) DownloadedCopies.foundFor(videoId) else null
        val uri = direct ?: foundId?.let(::localCopyOf) ?: return null
        // BitChord Audio: a copy of a file that was replaced in pCloud (a preview, by the whole song).
        if (com.music.bitchord.data.webdav.ChangedFiles.outdated(videoId) && AppSettings.meteredConnection.value != null) return null
        if (seconds == null || seconds <= 0) return uri
        val own = _savedMetadata.value.values.firstOrNull { it.uri == uri }?.durationText?.let(::secondsOf) ?: return uri
        val online = AppSettings.meteredConnection.value != null
        if (!online || kotlin.math.abs(own - seconds) <= LENGTH_SLACK_S) return uri
        val ownerId = _savedMetadata.value.entries.firstOrNull { it.value.uri == uri }?.key ?: foundId
        return if (ownerId != null && com.music.bitchord.data.sources.HeardLinks.isSameRecording(videoId, ownerId)) uri else null
    }

    private const val LENGTH_SLACK_S = 4

    private fun secondsOf(text: String): Int? =
        text.split(':').mapNotNull { it.trim().toIntOrNull() }.takeIf { it.isNotEmpty() }
            ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    fun verifiedSavedUri(videoId: String): String? {
        val recorded = _saved.value[videoId] ?: return null
        if (!isMissingLocalFile(recorded)) return recorded
        Log.d(TAG, "$videoId was downloaded but the file is gone; forgetting it")
        forgetGone(recorded)
        return null
    }

    /** Delete the file saved for [videoId] and forget it. */
    suspend fun delete(context: Context, videoId: String): Boolean =
        deleteAll(context, listOf(videoId)).isNotEmpty()

    /**
     * BitChord Audio: [videoIds] off the phone, and the ids whose file went. The list of downloads
     * (2 MB) is written once for every [DELETE_BATCH] of them: written for each one, taking 332
     * songs off kept two cores busy for minutes.
     */
    suspend fun deleteAll(context: Context, videoIds: Collection<String>): Set<String> = withContext(Dispatchers.IO) {
        val gone = HashSet<String>()
        for (batch in videoIds.distinct().chunked(DELETE_BATCH)) {
            val here = batch.filter { it in _saved.value }
            for (id in here) {
                val uri = _saved.value[id]?.toUri() ?: continue
                if (DownloadStore.delete(context, uri)) gone += id
            }
            if (here.isNotEmpty()) forget(here)
            // BitChord Audio: a download deleted is never replaced by a file taken back by its name:
            // '風 - Kaze', deleted for its wrong sound, took back another copy of that sound 7 s later.
            noAdopting(here)
        }
        gone
    }

    private const val DELETE_BATCH = 50

    private fun forget(videoId: String) = forget(listOf(videoId))

    private fun forget(videoIds: List<String>) {
        // BitChord Audio: every download that goes is logged with what let it go (sprinter's,
        // downloaded on 16 Dec, was gone by the 21st without a trace).
        val by = caller()
        for (id in videoIds) if (id in _saved.value) {
            val title = _savedMetadata.value[id]?.title ?: "?"
            Log.d(TAG, "download forgotten: $id '$title' — by $by")
        }
        val ids = videoIds.toSet()
        record(saved = { it - ids }, meta = { it - ids })
    }

    /**
     * BitChord Audio: the ids whose download is still [uri] — a file just found missing —
     * forgotten, in one step with the check: a download that was moved has its new place
     * recorded before its old file is deleted, so it no longer matches and stays.
     */
    private fun forgetGone(uri: String) {
        var ids: Set<String> = emptySet()
        var titles: Map<String, String> = emptyMap()
        record(
            saved = { m -> m.filterValues { it != uri }.also { kept -> ids = m.keys - kept.keys } },
            meta = { m ->
                m.filterValues { it.uri != uri }.also { kept ->
                    titles = (m - kept.keys).mapValues { it.value.title }
                }
            },
        )
        (ids + titles.keys).forEach { id ->
            Log.d(TAG, "download forgotten (its file is gone): $id '${titles[id] ?: "?"}' — by ${caller()}")
        }
    }

    /** BitChord Audio: the first two places outside this file that led here. */
    private fun caller(): String = Throwable().stackTrace.asSequence()
        .filter { !it.className.startsWith("com.music.bitchord.download.Downloads") && it.className.startsWith("com.music.bitchord") }
        .take(2)
        .joinToString(" < ") { "${it.className.substringAfterLast('.').substringBefore('$')}.${it.methodName}:${it.lineNumber}" }
        .ifEmpty { "Downloads" }

    private val KBPS_BADGE = Regex("""(\d{2,4})\s*kbps""", RegexOption.IGNORE_CASE)

    private fun plainName(s: String): String = s.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun seconds(text: String?): Int? {
        val parts = text?.trim()?.split(':')?.map { it.toIntOrNull() ?: return null } ?: return null
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    /**
     * BitChord Audio: a download of [song] under another id — the same title and artist, and
     * a length within 3 s. When YouTube gives a liked song a new id (a release published
     * again), the download already on the phone is that song's: not fetched a second time.
     * @return the id the copy was saved under, or null.
     */
    fun copyOfSameSong(song: Song): String? {
        val title = plainName(song.title)
        if (title.length < 2) return null
        val length = seconds(song.durationText) ?: return null
        val artist = plainName(song.artist.substringBefore(',').substringBefore('&').substringBefore(" feat"))
        return _savedMetadata.value.values.firstOrNull { m ->
            if (m.videoId == song.videoId || plainName(m.title) != title) return@firstOrNull false
            val other = plainName(m.artist)
            val sameArtist = artist.isEmpty() || other.isEmpty() || other.contains(artist) || artist.contains(other)
            sameArtist && seconds(m.durationText)?.let { kotlin.math.abs(it - length) <= 3 } == true &&
                !com.music.bitchord.data.sources.NotSame.blocked(song.videoId, m.videoId)
        }?.videoId
    }

    /**
     * Drop the record for [videoId] because a read of the file it names has
     * just failed.
     *
     * The public counterpart to [forget], for [PlaybackService.recoverFrom] —
     * the one caller that does not need to check anything first, because the
     * player has already done better than a check: it opened the file and got
     * `ENOENT`. That covers the `content://` records [isMissingLocalFile]
     * deliberately declines to answer for, which is the whole reason this is
     * reachable from outside.
     *
     * Named for what it asserts rather than what it does, so a caller that has
     * *not* established the file is missing has no business calling it.
     */
    fun forgetMissing(videoId: String) {
        if (videoId !in _saved.value) return
        Log.d(TAG, "$videoId could not be opened; forgetting the download")
        forget(videoId)
    }

    // ---- Releases -----------------------------------------------------------

    /**
     * Remember that [songs] were asked for as one release rather than one at a
     * time.
     *
     * The reason this exists at all: a batch download used to be indistinguishable
     * from forty separate ones the moment it finished. What reached the Downloads
     * page was forty rows, and the only thing that could group them back up was
     * whatever album tag each row happened to carry — which an album page's rows
     * don't carry at all (the release is billed once, in the header) and a
     * playlist's rows *never* can, because a playlist is not an album and its
     * tracks are off forty different ones. So the thing the user tapped was the
     * one thing not written down anywhere.
     *
     * Recorded at the tap rather than on completion, and keyed by the id that
     * was tapped, so re-downloading the same release updates one entry instead
     * of accumulating near-duplicates. The order is the running order the page
     * had, which is what makes the entry read back as the release rather than as
     * a bag of tracks.
     *
     * Nothing here asserts the files exist. That is deliberate and matches
     * [saved]: this is a record of what was *asked* for, and which of those
     * tracks is actually on disk is answered where it is read — see
     * [collectionsAmong].
     */
    fun rememberCollection(target: DownloadTarget, songs: List<Song>) {
        if (songs.isEmpty()) return
        val ids = songs.map { it.videoId }.distinct()
        recordCollections { current ->
            val existing = current[target.id]
            val record = SavedCollection(
                id = target.id,
                title = target.title,
                subtitle = target.subtitle,
                // Once the remote cover has been cached, do not replace it with
                // the YouTube URL when the same collection is downloaded again.
                thumbnailUrl = existing?.thumbnailUrl?.takeIf(::isLocalArtwork)
                    ?: target.thumbnailUrl
                    ?: existing?.thumbnailUrl,
                playlist = target.playlist,
                // A release fetched in pages can be downloaded twice from two
                // different depths of the same page, so the two asks are merged
                // rather than the second replacing the first — but the new order
                // leads, since it is the one just seen on screen.
                videoIds = (ids + (existing?.videoIds ?: emptyList())).distinct(),
            )
            current + (target.id to record)
        }
    }

    /** Replace a collection's remote artwork URL with its durable local copy. */
    fun rememberCollectionArtwork(id: String, thumbnailUrl: String) {
        recordCollections { current ->
            val existing = current[id] ?: return@recordCollections current
            if (existing.thumbnailUrl == thumbnailUrl) current
            else current + (id to existing.copy(thumbnailUrl = thumbnailUrl))
        }
    }

    private fun isLocalArtwork(url: String): Boolean =
        url.startsWith("file:") || url.startsWith("content:")

    /** BitChord Audio: the song [videoId] was downloaded as, or null when nothing is on record. */
    fun recordedSong(videoId: String): Song? = _savedMetadata.value[videoId]?.let {
        Song(videoId = videoId, title = it.title, artist = it.artist, thumbnailUrl = it.thumbnailUrl, durationText = it.durationText, albumName = it.albumName)
    }

    /** Drop a release from the record without touching the files under it. */
    fun forgetCollection(id: String) {
        if (id !in _collections.value) return
        recordCollections { it - id }
    }

    /** BitChord Audio: drop [videoIds] from collection [id] without touching any other collection. */
    fun removeFromCollection(id: String, videoIds: Collection<String>) {
        if (videoIds.isEmpty()) return
        val drop = videoIds.toHashSet()
        recordCollections { current ->
            val existing = current[id] ?: return@recordCollections current
            val kept = existing.videoIds.filterNot { it in drop }
            if (kept.size == existing.videoIds.size) current
            else current + (id to existing.copy(videoIds = kept))
        }
    }

    /**
     * Delete every file downloaded for release [id] and drop the record of it.
     *
     * The counterpart to [forgetCollection]: that one is for a record whose
     * files are already gone, this one is what actually takes them off the
     * device — the "delete download" a whole album or playlist card offers,
     * where a single track only ever offers [delete].
     *
     * A file another downloaded release also lists stays, since deleting it
     * would take it out of that release as well.
     */
    suspend fun deleteCollection(context: Context, id: String): Boolean {
        // fork: what is still queued or running for it goes first: left alone, a "Download" half-way
        // through kept going after the delete and its tracks came back with nothing listing them.
        inFlightOnlyIn(id, _collections.value, _requested.value[id].orEmpty(), _active.value).forEach(::cancel)
        // Deleting the liked songs while they are kept downloaded would have
        // the next check fetch every one of them again. Taking them off the
        // device says the listener no longer wants that, so it ends here.
        if (id == com.music.bitchord.data.YtMusicRepository.LIKED_MUSIC) AppSettings.setDownloadLikedSongs(false)
        val any = deleteAll(context, tracksOnlyIn(id, _collections.value, _saved.value)).isNotEmpty()
        forgetCollection(id)
        return any
    }

    /**
     * The tracks of release [id] whose file no other release lists.
     *
     * Compared by file as well as by id, because one file answers to two ids
     * when a music video was swapped for its catalogue track — see [remember].
     */
    internal fun tracksOnlyIn(
        id: String,
        collections: Map<String, SavedCollection>,
        saved: Map<String, String>,
    ): List<String> {
        val record = collections[id] ?: return emptyList()
        return unsharedDownloads(record.videoIds, id, collections, saved).toList()
    }

    /**
     * BitChord Audio: the subset of [candidates] currently downloaded in [saved] whose id and file
     * URI are not listed by any collection other than [ignoredCollectionId].
     */
    internal fun unsharedDownloads(
        candidates: Collection<String>,
        ignoredCollectionId: String,
        collections: Map<String, SavedCollection>,
        saved: Map<String, String>,
    ): Set<String> {
        if (candidates.isEmpty() || saved.isEmpty()) return emptySet()
        val keptIds = collections.values.filter { it.id != ignoredCollectionId }.flatMapTo(HashSet()) { it.videoIds }
        val keptFiles = keptIds.mapNotNullTo(HashSet()) { saved[it] }
        return candidates.filterTo(LinkedHashSet()) { id ->
            val file = saved[id] ?: return@filterTo false
            id !in keptIds && file !in keptFiles
        }
    }

    /**
     * How one downloaded playlist is addressed as a page of its own.
     *
     * Under `local:` deliberately: that prefix is how the rest of the app asks
     * "is this already on the device?", and it is what keeps the download button
     * off such a page's header and out of its menu. What it must not be taken
     * for is one of the two device *folders* — `local:downloads` and `local:all`
     * open the tabbed Songs / Artists / Albums view, and this opens a plain
     * track listing — so it gets a segment of its own rather than an id in the
     * same namespace.
     *
     * Built for playlists, which is why the word is in the prefix: a playlist's
     * tracks are off forty different releases and no tag on any of them names
     * it, so it is the one that needs a page. A downloaded album opens through
     * it as well, from its card on the Library's On Device shelf — the record
     * is the same either way — though the Albums tab still groups one up on
     * its own.
     */
    const val PLAYLIST_PREFIX = "local:playlist:"

    /** The page id for the release recorded under [id]. */
    fun pageIdFor(id: String): String = PLAYLIST_PREFIX + id

    /** The release [pageIdFor] built [browseId] from, or null if it didn't. */
    fun recordIdOf(browseId: String): String? =
        browseId.removePrefix(PLAYLIST_PREFIX).takeIf { it != browseId && it.isNotEmpty() && !it.startsWith("sp_local_") }

    /**
     * The playlists and albums downloaded whole, in name order, without their
     * tracks.
     *
     * What the Library page's On Device shelf draws a card from. Unlike
     * [collectionsAmong] there is no track list here to prune against — that
     * page never reads the folder — so this prunes against [onDisk] instead,
     * which drops a playlist once the last file recorded for it has been deleted
     * *through this app* and keeps the rest. That is the same claim [saved] makes
     * everywhere else, and opening the card is what settles it either way.
     *
     * It is also what keeps a playlist off the shelf between the tap that queues
     * it and the first track landing: [rememberCollection] writes the record at
     * the tap, and a playlist with nothing downloaded yet is not on the device.
     *
     * [onDisk] is a parameter for the same reason [collectionsAmong] takes its
     * songs: the rule is worth stating on a known folder rather than only on
     * whatever this process happens to have recorded.
     */
    fun savedReleases(onDisk: Map<String, String> = _saved.value): List<SavedCollection> {
        if (_collections.value.isEmpty()) return emptyList()
        return _collections.value.values
            .filter { record -> record.videoIds.any { it in onDisk } }
            .sortedBy { it.title.lowercase(Locale.ROOT) }
    }

    /**
     * The releases at least one of [songs] belongs to, each with its own tracks
     * picked out of that list.
     *
     * Given the page's own songs rather than reading the disk itself, because
     * the page has already done that work — every row in it is a file that was
     * there when it was taken — and a release is only worth drawing for the
     * tracks that survived. A release whose files have all been deleted from a
     * file manager therefore disappears from the page without anything having to
     * notice it went.
     *
     * The lookup goes through [saved] as well as by id because one file answers
     * to two of them: a music video is swapped for its catalogue track on the
     * way down (see [remember]) and the page keeps whichever of the pair it
     * listed first, which is not necessarily the id the release named.
     */
    fun collectionsAmong(songs: List<Song>): List<DownloadedCollection> {
        if (songs.isEmpty() || _collections.value.isEmpty()) return emptyList()
        val byId = songs.associateBy { it.videoId }
        val byUri = songs.mapNotNull { song -> song.localUri?.let { it to song } }.toMap()
        val uris = _saved.value
        return _collections.value.values
            .mapNotNull { record ->
                val tracks = record.videoIds
                    .mapNotNull { id -> byId[id] ?: uris[id]?.let(byUri::get) }
                    .distinctBy { it.localUri ?: it.videoId }
                if (tracks.isEmpty()) {
                    null
                } else {
                    DownloadedCollection(
                        id = record.id,
                        title = record.title,
                        subtitle = record.subtitle,
                        thumbnailUrl = record.thumbnailUrl ?: tracks.firstNotNullOfOrNull { it.thumbnailUrl },
                        playlist = record.playlist,
                        songs = tracks,
                    )
                }
            }
            .sortedBy { it.title.lowercase(Locale.ROOT) }
    }

    private fun recordCollections(update: (Map<String, SavedCollection>) -> Map<String, SavedCollection>) {
        synchronized(collectionLock) {
            val map = update(_collections.value)
            _collections.value = map
            if (::prefs.isInitialized) {
                prefs.edit()
                    .putString(KEY_SAVED_COLLECTIONS, json.encodeToString(collectionSerializer, map))
                    .apply()
            }
        }
    }

    private val collectionLock = Any()

    /**
     * Record one file under every id it could be asked about.
     *
     * [asked] is the row the user tapped and [fetched] is what was actually
     * downloaded, and for a music video those are two different tracks. Filing
     * it under both is what lets the same song, found later through search,
     * still know it is already on the device. A stale id costs nothing: the
     * verification in [savedUri] prunes whichever one stops resolving.
     */
    private fun remember(
        asked: Song,
        fetched: Song,
        uri: Uri,
        downloadFormat: String? = null,
        artworkUri: String? = null,
    ) {
        val ids = setOf(asked.videoId, fetched.videoId)
        // MediaStore supplies this for exported downloads, but app-private and
        // legacy file:// downloads never pass through that index. Keep the
        // creation time in our own record so "Date added" remains stable if a
        // file is subsequently retagged or otherwise modified. An adopted file
        // predating this field falls back to its last-modified time.
        val fileModifiedMillis = uri.takeIf { it.scheme == "file" }
            ?.path
            ?.let(::File)
            ?.lastModified()
            ?.takeIf { it > 0 }
        val existingAdded = ids.firstNotNullOfOrNull { _savedMetadata.value[it]?.dateAddedSeconds }
        val dateAddedSeconds = resolvedDownloadDates(existingAdded, fileModifiedMillis).first
            ?: System.currentTimeMillis() / 1_000
        // HLS packages cannot carry MP4 tags. Point the app's own metadata at
        // the cover saved beside their playlist so Downloads remains fully
        // offline even though another player cannot open that package.
        val savedArtwork = uri.takeIf { it.scheme == "file" && it.lastPathSegment == "playlist.m3u8" }
            ?.path?.let(::File)?.parentFile
            ?.listFiles()?.firstOrNull { it.nameWithoutExtension == "cover" }
            ?.let(Uri::fromFile)?.toString()
        // Either row may be the one that knew the release: a music video is
        // swapped for the catalogue track before this, and it is the catalogue
        // row that usually carries the album — but a search hit tapped directly
        // is both, and an album page's rows are neither.
        val album = fetched.albumName?.takeIf { it.isNotBlank() }
            ?: asked.albumName?.takeIf { it.isNotBlank() }
        val metaAsked = SavedSongMetadata(
            videoId = asked.videoId,
            title = asked.title,
            artist = asked.artist,
            thumbnailUrl = savedArtwork ?: artworkUri ?: asked.thumbnailUrl,
            durationText = asked.durationText,
            albumName = album,
            uri = uri.toString(),
            downloadFormat = downloadFormat,
            dateAddedSeconds = dateAddedSeconds,
        )
        val metaFetched = SavedSongMetadata(
            videoId = fetched.videoId,
            title = fetched.title,
            artist = fetched.artist,
            thumbnailUrl = savedArtwork ?: artworkUri ?: fetched.thumbnailUrl,
            durationText = fetched.durationText,
            albumName = album,
            uri = uri.toString(),
            downloadFormat = downloadFormat,
            dateAddedSeconds = dateAddedSeconds,
        )
        record(
            saved = { it + ids.associateWith { id -> uri.toString() } },
            meta = {
                it + mapOf(asked.videoId to metaAsked, fetched.videoId to metaFetched)
            },
        )
    }

    /**
     * Apply [saved] and [meta] to the two records and write the result down.
     *
     * Takes transforms rather than finished maps because several downloads
     * finish at once now, and "read the map, add my track, store it back" run
     * from two threads loses one of the two tracks — silently, and permanently,
     * since this is the only record that a file was written. Both flows are
     * updated compare-and-set, and the persist is serialised so the copy that
     * reaches disk is never older than one already written.
     */
    private fun record(
        saved: (Map<String, String>) -> Map<String, String>,
        meta: (Map<String, SavedSongMetadata>) -> Map<String, SavedSongMetadata>,
    ) {
        val savedMap = _saved.updateAndGet(saved)
        val metaMap = _savedMetadata.updateAndGet(meta)
        if (!::prefs.isInitialized) return
        synchronized(recordLock) {
            prefs.edit()
                .putString(KEY_SAVED, json.encodeToString(serializer, savedMap))
                .putString(KEY_SAVED_METADATA, json.encodeToString(metadataSerializer, metaMap))
                .apply()
        }
    }

    private val recordLock = Any()

    @Volatile private var copied: List<Any>? = null

    /** BitChord Audio: [COPY] written again if the list changed since the last time. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    internal fun writeCopy(context: Context) {
        // One from the server is still to be joined; and an empty list never replaces a copy.
        if (File(context.filesDir, CAME).isFile) return
        val list = SavedList(_saved.value, _savedMetadata.value, _collections.value)
        if (list.tracks.isEmpty()) return
        val now = listOf(list.tracks, list.metadata, list.collections)
        if (copied?.let { c -> c.indices.all { c[it] === now[it] } } == true) return
        val tmp = File(context.filesDir, "$COPY.tmp")
        tmp.outputStream().buffered().use { json.encodeToStream(SavedList.serializer(), list, it) }
        if (!tmp.renameTo(File(context.filesDir, COPY))) error("couldn't keep $COPY")
        copied = now
    }

    /** BitChord Audio: the list the server had, joined to this phone's: only files that are here. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun takeCame(context: Context) {
        val file = File(context.filesDir, CAME)
        if (!file.isFile) return
        runCatching {
            val came = file.inputStream().buffered().use { json.decodeFromStream(SavedList.serializer(), it) }
            val here = came.present { DownloadStore.exists(context, it.toUri()) }
            record(saved = { here.tracks + it }, meta = { here.metadata + it })
            recordCollections { here.collections + it }
            Log.d(TAG, "downloads: ${here.tracks.size} of the ${came.tracks.size} in the server's list are on this phone")
        }.onFailure { Log.w(TAG, "downloads: the server's list wasn't joined: ${it.message}") }
        file.delete()
    }

    /** BitChord Audio: downloads of the library's files saved with a folder as the artist ("Anime") get the file's own. */
    private fun nameAsFiles() {
        val named = _savedMetadata.value.mapNotNull { (id, m) ->
            val song = Song(videoId = m.videoId, title = m.title, artist = m.artist, thumbnailUrl = null)
            com.music.bitchord.data.library.LibraryNames.named(song).artist.takeIf { it != m.artist }?.let { id to it }
        }.toMap()
        if (named.isEmpty()) return
        record(saved = { it }, meta = { all -> all.mapValues { (id, m) -> named[id]?.let { m.copy(artist = it) } ?: m } })
        com.music.bitchord.data.TrackLog.d("BitChord", "downloads: ${named.size} named by their file's artist, not a folder's")
    }

    /** BitChord Audio: the saved downloads' details, for [DownloadLayout]. */
    internal fun savedMetadataSnapshot(): Map<String, SavedSongMetadata> = _savedMetadata.value

    /** BitChord Audio: the library file to download a song from when the song links don't know it (found by the matcher). */
    internal val libraryFileOverride = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** BitChord Audio: the FLAC downloads on the phone, for the log (no file is touched). */
    private fun logFlacDownloads() {
        val metas = _savedMetadata.value.values.distinctBy { it.uri }
        fun isFlac(m: SavedSongMetadata): Boolean =
            android.net.Uri.decode(m.uri).endsWith(".flac", ignoreCase = true) ||
                savedEntry(m.videoId)?.second?.contains("FLAC", ignoreCase = true) == true
        val flac = metas.filter(::isFlac).sortedWith(compareBy({ it.artist.lowercase() }, { it.title.lowercase() }))
        Log.d(TAG, "downloads on the phone: ${metas.size} files, ${flac.size} of them FLAC")
        flac.forEach { m -> Log.d(TAG, "FLAC download: ${m.title} — ${m.artist}${m.albumName?.let { " ($it)" }.orEmpty()} · ${android.net.Uri.decode(m.uri).substringAfterLast('/')}") }
    }

    @Volatile private var exporting: Job? = null

    /**
     * BitChord Audio: with "Export compatible downloads" on, the downloads kept
     * inside the app move out to Music/BitChord. Turning the setting on used to
     * apply to new downloads only, so everything already downloaded stayed
     * where no file manager can see it. Run when the setting is turned on, and
     * at start while it is on (picks up where a closed app left off).
     */
    fun exportExisting(context: Context) {
        if (!AppSettings.exportDownloads.value) return
        val app = context.applicationContext
        synchronized(recordLock) {
            if (exporting?.isActive == true) return
            exporting = ownScope.launch(Dispatchers.IO) {
                // BitChord Audio: .webm can't go to Music (Android has no such audio type there):
                // left inside the app instead of failing again at every start.
                val uris = _saved.value.values.filter {
                    it.startsWith("file:") && "/files/downloads/" in it && !it.endsWith(".webm", ignoreCase = true)
                }.distinct()
                if (uris.isEmpty()) return@launch
                var moved = 0
                for (from in uris) {
                    if (!AppSettings.exportDownloads.value) break
                    val to = DownloadStore.export(app, from.toUri()) ?: continue
                    relocate(from, to.toString())
                    moved++
                }
                Log.i(TAG, "downloads: moved $moved of ${uris.size} to Music/${DownloadStore.FOLDER}")
            }
        }
    }

    /** BitChord Audio: what was saved for [videoId] — its file, and the quality it was saved at. */
    internal fun savedEntry(videoId: String): Pair<String, String?>? =
        _savedMetadata.value[videoId]?.let { it.uri to it.downloadFormat }

    private val formatTried = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * BitChord Audio: a download saved without its quality (shown as «?»: a copy of a library
     * file, an old download) gets it now, read from the file itself — when it plays, once per
     * run. Without it, the upgrade took every such download for 0 kbps and "improved" it into
     * the very same file.
     */
    fun fillFormat(context: Context, videoId: String) {
        val meta = _savedMetadata.value[videoId] ?: return
        if (!meta.downloadFormat.isNullOrBlank() || !formatTried.add(videoId)) return
        val app = context.applicationContext
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO + com.music.bitchord.data.JobCost("Downloads")).launch {
            val badge = runCatching { badgeOf(app, meta.uri.toUri()) }.getOrNull() ?: return@launch
            record(
                saved = { it },
                meta = { m -> m.mapValues { (k, v) -> if (k == videoId && v.downloadFormat.isNullOrBlank()) v.copy(downloadFormat = badge) else v } },
            )
            Log.d(TAG, "$videoId: quality of the download read from its file: $badge")
        }
    }

    /**
     * BitChord Audio: the file at [uri] lasts as long as the song ([durationText], ±[LENGTH_SLACK_S]),
     * or one of the two lengths isn't known. A file taken back by its name is checked so: the
     * name alone doesn't tell a live take or another cut from the song.
     */
    private fun lastsAsLong(context: Context, uri: Uri, durationText: String?): Boolean {
        val song = durationText?.let(::secondsOf) ?: return true
        val retriever = MediaMetadataRetriever()
        val file = try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { ((it + 500) / 1000).toInt() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        } ?: return true
        if (kotlin.math.abs(file - song) <= LENGTH_SLACK_S) return true
        Log.d(TAG, "$uri is named as the song but lasts ${file}s, not ${song}s; not taken for it")
        return false
    }

    /** BitChord Audio: «AAC · 322 kbps», «MP3 · 320 kbps», «FLAC»… as the file says. */
    private fun badgeOf(context: Context, uri: Uri): String? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty().lowercase(Locale.ROOT)
            val kbps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
                ?.let { ((it + 500L) / 1_000L).toInt() }?.takeIf { it > 0 }
            val name = uri.lastPathSegment.orEmpty().substringBefore('?').lowercase(Locale.ROOT)
            val codec = when {
                "flac" in mime || name.endsWith(".flac") -> return "FLAC"
                "mpeg" in mime || name.endsWith(".mp3") -> "MP3"
                "webm" in mime || "ogg" in mime || "opus" in mime || name.endsWith(".webm") || name.endsWith(".opus") -> "OPUS"
                "mp4" in mime || "m4a" in mime || "aac" in mime || name.endsWith(".m4a") || name.endsWith(".mp4") ->
                    if ((kbps ?: 0) >= 600) return "ALAC" else "AAC"
                else -> return null
            }
            return kbps?.let { "$codec · $it kbps" } ?: codec
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** BitChord Audio: what is downloaded, as songs (from the records alone — no disk reads). */
    /** BitChord Audio: how many [savedMetadataSongs] there are. */
    fun savedCount(): Int = _savedMetadata.value.size

    /** BitChord Audio: when the download of [videoId] was made (ms), when it is known. */
    fun savedAt(videoId: String): Long? = _savedMetadata.value[videoId]?.dateAddedSeconds?.let { it * 1000 }

    fun savedMetadataSongs(): List<Song> = _savedMetadata.value.values.map { m ->
        Song(
            videoId = m.videoId,
            title = m.title,
            artist = m.artist,
            thumbnailUrl = m.thumbnailUrl,
            durationText = m.durationText,
            albumName = m.albumName,
            localUri = m.uri,
        )
    }

    /** BitChord Audio: the cover saved beside the download of [videoId], when there is one. */
    fun savedArtwork(videoId: String): String? =
        _savedMetadata.value[videoId]?.thumbnailUrl?.takeIf { it.startsWith("file:") }

    @Volatile private var backfilling: Job? = null

    /**
     * BitChord Audio: covers for downloads saved without one (copies of your own
     * files, adopted files, older versions), fetched once while online so they
     * show with the phone offline too.
     */
    fun backfillArtwork(context: Context) {
        val app = context.applicationContext
        synchronized(recordLock) {
            if (backfilling?.isActive == true) return
            backfilling = ownScope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(20_000)
                com.music.bitchord.data.NightShift.work("missing covers", quiet = true) {
                val missing = _savedMetadata.value.values
                    .filter { it.thumbnailUrl?.startsWith("http") == true }
                    .groupBy { it.thumbnailUrl!! }
                var done = 0
                val found = HashMap<String, String>()
                fun flush() {
                    if (found.isEmpty()) return
                    val batch = HashMap(found)
                    found.clear()
                    record(
                        saved = { it },
                        meta = { m -> m.mapValues { (_, v) -> batch[v.thumbnailUrl]?.let { v.copy(thumbnailUrl = it) } ?: v } },
                    )
                }
                for (url in missing.keys) {
                    if (!com.music.bitchord.data.NightShift.breathe()) break
                    val local = runCatching { MediaTagger.cacheArtwork(app, url) }.getOrNull() ?: continue
                    found[url] = local
                    done++
                    if (found.size >= 25) flush()
                }
                flush()
                if (missing.isNotEmpty()) Log.i(TAG, "downloads: saved $done of ${missing.size} missing covers")
                }
            }
        }
    }

    /**
     * BitChord Audio: the download of [videoId] replaced by [file] (already checked to be
     * the same recording, and better). The new file is put in place and recorded first;
     * the old one is deleted only after that, so the song is never left without a copy.
     */
    internal suspend fun replaceWith(context: Context, videoId: String, file: File, format: String, keepOld: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val old = _saved.value[videoId] ?: return@withContext false
        noteOrigin(videoId, null) // It says so itself: "(your library)".
        // BitChord Audio: saved where every download goes — Music/BitChord/<Artist>/<Album>/,
        // named as Biblioteca names it — checked before the old file goes. Only when that can't
        // be done does it stay inside the app, as before.
        _savedMetadata.value[videoId]?.let { m ->
            val song = Song(videoId = videoId, title = m.title, artist = m.artist, thumbnailUrl = m.thumbnailUrl, durationText = m.durationText, albumName = m.albumName)
            val place = DownloadLayout.place(song, file.extension.lowercase().ifBlank { "m4a" })
            DownloadStore.publish(context, file, place.folder, place.name)
        }?.let { published ->
            file.delete()
            record(
                saved = { m -> m.mapValues { (_, v) -> if (v == old) published.toString() else v } },
                meta = { m -> m.mapValues { (_, v) -> if (v.uri == old) v.copy(uri = published.toString(), downloadFormat = format) else v } },
            )
            if (!keepOld) runCatching { DownloadStore.delete(context, old.toUri()) }
            return@withContext true
        }
        val dir = File(context.filesDir, "downloads-library").apply { mkdirs() }
        val target = File(dir, file.name).let { t ->
            if (!t.exists()) t else File(dir, t.nameWithoutExtension + " (" + System.currentTimeMillis() + ")." + t.extension)
        }
        if (!file.renameTo(target)) {
            runCatching { file.copyTo(target, overwrite = false) }.onFailure { return@withContext false }
            file.delete()
        }
        if (target.length() <= 0) { target.delete(); return@withContext false }
        val newUri = Uri.fromFile(target).toString()
        record(
            saved = { m -> m.mapValues { (_, v) -> if (v == old) newUri else v } },
            meta = { m -> m.mapValues { (_, v) -> if (v.uri == old) v.copy(uri = newUri, downloadFormat = format) else v } },
        )
        // Recorded: the old file can go now.
        if (!keepOld) runCatching { DownloadStore.delete(context, old.toUri()) }
        true
    }

    /**
     * BitChord Audio: downloads the night's "better copy" kept inside the app
     * (`downloads-library`, which no file explorer can open) saved into Music/BitChord like
     * every other download. Each private file is deleted only once its copy is saved, checked
     * (same length) and recorded; one that can't be stays where it is. FLAC files are left to
     * [DownloadUpgrader.replaceFlacs], which makes them again from Biblioteca. Once a run.
     */
    private fun publishHidden(context: Context) {
        val root = File(context.filesDir, "downloads-library").absolutePath
        val hidden = _savedMetadata.value.values.filter { m ->
            val u = m.uri.toUri()
            u.scheme == "file" && u.path?.startsWith(root) == true && !m.uri.endsWith(".flac", ignoreCase = true)
        }.distinctBy { it.uri }
        if (hidden.isEmpty()) return
        var moved = 0
        var kept = 0
        for (m in hidden) {
            val from = File(m.uri.toUri().path ?: continue)
            if (!from.isFile) { kept++; continue }
            val song = Song(videoId = m.videoId, title = m.title, artist = m.artist, thumbnailUrl = m.thumbnailUrl, durationText = m.durationText, albumName = m.albumName)
            val place = DownloadLayout.place(song, from.extension.lowercase().ifBlank { "m4a" })
            val to = DownloadStore.publish(context, from, place.folder, place.name)
            if (to == null) { kept++; continue }
            relocate(m.uri, to.toString())
            from.delete()
            moved++
        }
        Log.d(TAG, "downloads inside the app: $moved saved into Music/BitChord, $kept left where they were (of ${hidden.size})")
    }

    /** BitChord Audio: the download saved as [old] is now [song]'s, with its name and length. */
    internal fun became(old: String, song: Song) {
        record(
            saved = { m -> m[old]?.let { (m - old) + (song.videoId to it) } ?: m },
            meta = { m ->
                val was = m[old] ?: return@record m
                (m - old) + (song.videoId to was.copy(
                    videoId = song.videoId, title = song.title, artist = song.artist,
                    durationText = song.durationText ?: was.durationText, thumbnailUrl = song.thumbnailUrl ?: was.thumbnailUrl,
                ))
            },
        )
    }

    /** BitChord Audio: a saved file moved to [to] (see [DownloadLayout.reorganise]). */
    fun relocate(from: String, to: String) {
        record(
            saved = { m -> m.mapValues { (_, v) -> if (v == from) to else v } },
            meta = { m -> m.mapValues { (_, v) -> if (v.uri == from) v.copy(uri = to) else v } },
        )
    }

    /** Returns all downloaded songs whose files still exist on disk. */
    suspend fun getDownloadedSongs(context: Context): List<Song> = withContext(Dispatchers.IO) {
        val metaMap = _savedMetadata.value
        val result = mutableListOf<Song>()
        val seenUris = mutableSetOf<String>()
        val migratedAddedByUri = mutableMapOf<String, Long>()
        val migratedFormatByUri = mutableMapOf<String, String>()

        for ((_, meta) in metaMap) {
            // A downloaded music video and the catalogue track it resolved to
            // are deliberately recorded as two ids for one file. Verify and
            // materialise that file once, not once per alias.
            if (!seenUris.add(meta.uri)) continue
            val uri = meta.uri.toUri()
            if (DownloadStore.exists(context, uri)) {
                val fileModifiedMillis = uri.takeIf { it.scheme == "file" }
                    ?.path
                    ?.let(::File)
                    ?.lastModified()
                    ?.takeIf { it > 0 }
                val (dateAddedSeconds, dateModifiedSeconds) = resolvedDownloadDates(
                    persistedAddedSeconds = meta.dateAddedSeconds,
                    fileModifiedMillis = fileModifiedMillis,
                )
                if (meta.dateAddedSeconds == null && dateAddedSeconds != null) {
                    migratedAddedByUri[meta.uri] = dateAddedSeconds
                }
                val downloadFormat = meta.downloadFormat
                    ?: legacyYoutubeDownloadBadge(context, uri)?.also {
                        migratedFormatByUri[meta.uri] = it
                    }
                result.add(
                    Song(
                        videoId = meta.videoId,
                        title = meta.title,
                        artist = meta.artist,
                        thumbnailUrl = meta.thumbnailUrl,
                        durationText = meta.durationText,
                        albumName = meta.albumName,
                        localUri = meta.uri,
                        downloadFormat = downloadFormat,
                        localDateAddedSeconds = dateAddedSeconds,
                        localDateModifiedSeconds = dateModifiedSeconds,
                    )
                )
            } else {
                // Clear every id for the shared file. Leaving its second alias
                // behind would make a later menu claim the missing download
                // still exists.
                // BitChord Audio: only while the record still names that file — [metaMap] is the
                // list as it was when this pass began, and a download moved meanwhile (into
                // Music/BitChord, by a better copy, after Biblioteca) has its old file gone by
                // design: 332 downloads were forgotten so on 23 Dec while their files were safe.
                forgetGone(meta.uri)
            }
        }
        if (migratedAddedByUri.isNotEmpty() || migratedFormatByUri.isNotEmpty()) {
            record(
                saved = { it },
                meta = { current ->
                    current.mapValues { (_, saved) ->
                        saved.copy(
                            dateAddedSeconds = saved.dateAddedSeconds
                                ?: migratedAddedByUri[saved.uri],
                            downloadFormat = saved.downloadFormat
                                ?: migratedFormatByUri[saved.uri],
                        )
                    }
                },
            )
        }
        result
    }

    /**
     * Returns the available files for one downloaded collection, in its saved
     * running order.
     *
     * Opening one downloaded playlist used to call [getDownloadedSongs] and
     * then build every saved collection merely to discard all but this one.
     * That makes the cost of opening a ten-track playlist proportional to the
     * listener's entire Downloads folder, including a ContentResolver open for
     * every recorded id.  The collection record already says exactly which
     * files can belong here, so only those files need to be verified.
     */
    suspend fun getCollectionSongs(context: Context, collectionId: String): List<Song> =
        withContext(Dispatchers.IO) {
            val record = _collections.value[collectionId] ?: return@withContext emptyList()
            val metadata = _savedMetadata.value
            val saved = _saved.value
            val metadataByUri = metadata.values.associateBy { it.uri }
            val seenUris = HashSet<String>()

            record.videoIds.mapNotNull { videoId ->
                val uriString = saved[videoId] ?: metadata[videoId]?.uri ?: return@mapNotNull null
                if (!seenUris.add(uriString)) return@mapNotNull null
                val uri = uriString.toUri()
                if (!DownloadStore.exists(context, uri)) {
                    // Both a video id and its catalogue replacement can name
                    // this file. Prune every alias now that the one disk check
                    // has established that the shared file is gone.
                    saved.filterValues { it == uriString }.keys.forEach(::forget)
                    return@mapNotNull null
                }

                val meta = metadata[videoId] ?: metadataByUri[uriString] ?: return@mapNotNull null
                val fileModifiedMillis = uri.takeIf { it.scheme == "file" }
                    ?.path
                    ?.let(::File)
                    ?.lastModified()
                    ?.takeIf { it > 0 }
                val (dateAddedSeconds, dateModifiedSeconds) = resolvedDownloadDates(
                    persistedAddedSeconds = meta.dateAddedSeconds,
                    fileModifiedMillis = fileModifiedMillis,
                )
                Song(
                    videoId = videoId,
                    title = meta.title,
                    artist = meta.artist,
                    thumbnailUrl = meta.thumbnailUrl,
                    durationText = meta.durationText,
                    albumName = meta.albumName,
                    localUri = uriString,
                    downloadFormat = meta.downloadFormat ?: legacyYoutubeDownloadBadge(context, uri),
                    localDateAddedSeconds = dateAddedSeconds,
                    localDateModifiedSeconds = dateModifiedSeconds,
                )
            }
        }

    private fun String.toUri(): Uri = Uri.parse(this)

    // ---- Driven by DownloadService -----------------------------------------

    /**
     * The next track to fetch, or null when the queue is empty.
     *
     * Claims it as running under the same lock that removed it, so there is no
     * instant where a track is in neither the queue nor the running slot and a
     * [cancel] for it would quietly do nothing.
     */
    internal fun takeNext(): Song? = synchronized(lock) {
        val entry = pending.entries.firstOrNull() ?: return null
        pending.remove(entry.key)
        running[entry.key] = null
        entry.value
    }

    /** Attach the job fetching [videoId], unless it has been cancelled meanwhile. */
    internal fun onRunning(videoId: String, job: Job) {
        val cancelled = synchronized(lock) {
            if (videoId !in running) return@synchronized true
            running[videoId] = job
            false
        }
        if (cancelled) job.cancel()
    }

    /** [videoId] is finished, one way or another, and no longer holds a worker. */
    internal fun onIdle(videoId: String, job: Job? = null) { // fork: + job
        // fork: given [job], only that job's own claim (Desktop Revived 8bb8152d's onIdle, the PC's
        // own fix). A track cancelled and tapped again at once is claimed anew by another worker
        // while the old job is still unwinding; that job's onIdle then took the new claim away,
        // so the new download could no longer be cancelled and a third tap started a second copy.
        synchronized(lock) { if (job == null || running[videoId] === job) running.remove(videoId) }
    }

    /** Whether anything is still queued or in flight — see [DownloadService]'s workers. */
    internal fun busy(): Boolean = synchronized(lock) { pending.isNotEmpty() || running.isNotEmpty() }

    /**
     * The service is gone, so nothing is running any more.
     *
     * Distinct from [onIdle], which is one worker reporting one finished track.
     * This is the whole drain going away at once — every claim in [running] is
     * void, and leaving one behind would have [enqueue] refuse that track
     * forever as already in flight.
     */
    internal fun onStopped(reason: String = STOPPED_BY_ANDROID) { // fork: + reason
        // fork: what was still queued or running fails with a reason, rather than staying "Queued" in
        // [pending] for good (Android 15+ ends the service when the day's data-sync time is used up),
        // where [enqueue] refused it as already in flight and a re-tap did nothing.
        val left = synchronized(lock) {
            val services = running.keys.filter { it !in batchClaims }
            val all = pending.keys.toList() + services
            pending.clear()
            services.forEach(running::remove)
            all
        }
        left.forEach { fail(it, reason) }
    }

    // ---- fork: draining without the service ----------------------------------------

    private val ownScope by lazy { kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate + com.music.bitchord.data.JobCost("Downloads")) }

    @Volatile private var inApp: Job? = null

    /**
     * fork: the queue drained by the app itself, for when [DownloadService] can't run.
     *
     * Android 15+ gives data-sync services six hours a day. A day of keeping
     * albums and playlists uses that up, and then every download was refused
     * with "Stopped by Android": tapping again started the service, Android
     * refused it again, and nothing ever downloaded. The work itself needs no
     * service — it runs in this process like any other request — the service
     * only kept the process alive with the screen off. So when it can't, the
     * same four workers run here: downloads go on while the app is open or
     * music is playing, which keeps the process up regardless.
     */
    internal fun drainInApp(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (inApp?.isActive == true) return
            inApp = ownScope.launch {
                Log.i(TAG, "downloads: the download service can't run; draining the queue in the app")
                coroutineScope {
                    repeat(DownloadService.WORKERS) {
                        launch {
                            var idleFor = 0L
                            while (true) {
                                val song = takeNext()
                                if (song == null) {
                                    if (idleFor >= DownloadService.IDLE_GRACE_MS && !busy()) return@launch
                                    kotlinx.coroutines.delay(DownloadService.IDLE_POLL_MS)
                                    idleFor += DownloadService.IDLE_POLL_MS
                                    continue
                                }
                                idleFor = 0L
                                val job = ownScope.launch { run(app, song) }
                                onRunning(song.videoId, job)
                                job.join()
                                onIdle(song.videoId, job)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * fork: the service is being ended mid-queue (its time ran out): what it was
     * fetching goes back to the front of the queue, still Queued, and the app
     * carries on with it — see [drainInApp].
     */
    internal fun handOver(context: Context, inFlight: List<Song>) {
        val jobs = synchronized(lock) {
            val again = LinkedHashMap<String, Song>()
            val jobs = inFlight.mapNotNull { song ->
                val id = song.videoId
                if (id !in running || id in batchClaims) return@mapNotNull null
                again[id] = song
                running.remove(id)
            }
            again.putAll(pending)
            pending.clear()
            pending.putAll(again)
            again.keys.forEach { id -> _active.update { it + (id to DownloadState.Queued) } }
            jobs
        }
        // Queued is set first, so the cancelled jobs leave the rows as they are.
        jobs.forEach { it.cancel() }
        drainInApp(context)
    }

    /** fork: songs asked for together, queued off the main thread (4,000 likes at once was an ANR). */
    fun enqueueAll(context: Context, songs: List<Song>, from: String?, then: () -> Unit = {}) {
        val app = context.applicationContext
        ownScope.launch(Dispatchers.Default) {
            songs.forEach { enqueue(app, it, from) }
            withContext(Dispatchers.Main) { then() }
        }
    }

    /** BitChord Audio: tries of one download through network failures, and the wait for a connection. */
    private const val NETWORK_TRIES = 4
    private const val NETWORK_WAIT_MS = 15L * 60 * 1000

    /** fork: [onStopped]'s reason when no context is at hand to read the translated one. */
    internal const val STOPPED_BY_ANDROID = "Stopped by Android; tap to retry"

    /**
     * Fetch one track, start to finish.
     *
     * Two halves, and the split is what lets a queue go at any speed: [prepare]
     * decides where the bytes come from and [transfer] moves them. Everything
     * that can go wrong past the point of reserving a destination has to
     * unreserve it — a cancelled or failed download must not leave a partial
     * file behind pretending to be a whole one, which is what
     * [DownloadStore.Pending] exists to make hard to get wrong.
     *
     * Pinned to [Dispatchers.IO] here rather than trusted to arrive on it.
     * Resolving a stream blocks on HTTP and runs YouTube's player JavaScript
     * through Rhino, and [DownloadService] drives this from a main-thread scope
     * so its notification work stays where it belongs — inheriting that would
     * put every network call in the resolve on the main thread, where they
     * don't fail loudly so much as fail *uniformly*: `NetworkOnMainThreadException`
     * is caught by the same per-client `runCatching` that exists to tolerate a
     * client being turned away, so every client appears to be refused and the
     * whole thing reads as a network outage.
     *
     * Several of these run at once — see [DownloadService]. Nothing in here is
     * shared between them but the two state flows, and both are written through
     * atomic updates for exactly that reason.
     */
    internal suspend fun run(context: Context, asked: Song) = withContext(Dispatchers.IO) {
        val id = asked.videoId
        // Set before the lookup, not after it. Resolving where a lossless track
        // comes from is the long part of a download, and leaving the row on
        // "Queued" for all of it reads as a queue that has stopped rather than
        // one that is working.
        _active.update { it + (id to DownloadState.Running(0f)) }
        DownloadSession.running(id, 0f)

        var song = asked
        try {
            // BitChord Audio: a channel's upload is saved under its song's names, when they are found in a moment.
            song = com.music.bitchord.data.cleanup.UploadNames.named(asked, NAMES_WAIT_MS)
            // BitChord Audio: a long queue (the whole library downloaded again) outlives a dropped
            // connection: a network failure waits for the network and tries again, up to
            // [NETWORK_TRIES] times, instead of leaving hundreds of failed rows.
            var attempt = 1
            while (true) {
                try {
                    val plan = prepare(context, song)
                    // The manager is showing the row that was tapped, which for a music
                    // video is the wrong title and the wrong cover for the file actually
                    // being written. Corrected here rather than left to disagree with
                    // the notification and with the Downloads page afterwards.
                    DownloadSession.retitle(id, plan.track)
                    transfer(context, song, plan)
                    break
                } catch (e: java.io.IOException) {
                    if (attempt >= NETWORK_TRIES) throw e
                    Log.d(TAG, "download of $id interrupted (${e.javaClass.simpleName}: ${e.message}); trying again when connected (${attempt + 1}/$NETWORK_TRIES)")
                    kotlinx.coroutines.withTimeoutOrNull(NETWORK_WAIT_MS) {
                        AppSettings.meteredConnection.first { it != null }
                    }
                    kotlinx.coroutines.delay(5_000L * attempt)
                    attempt++
                }
            }
        } catch (e: CancellationException) {
            _active.update { if (it[id] is DownloadState.Failed || it[id] is DownloadState.Queued) it else it - id } // fork: was clear(id); keeps [onStopped]'s "tap to retry", and the Queued row of the same song tapped again while this job unwinds
            throw e
        } catch (e: DownloadSkips.Skipped) {
            // BitChord Audio: none of the allowed sources has it — skipped, and in the report.
            Log.d(TAG, "download skipped for $id: ${e.message}")
            DownloadSkips.record(song, e.message.orEmpty())
            fail(id, e.message.orEmpty())
        } catch (e: Exception) {
            Log.w(TAG, "download failed for $id: ${e.message}", e)
            fail(id, e.friendly())
        }
    }

    /**
     * Everything that has to be known before a byte can be asked for, and
     * nothing that touches the destination.
     *
     * Split out of [run] so it *can* be done ahead of time. Nothing does yet —
     * [DownloadService] still calls it inline, and the overlap that used to be
     * the point of the split is bought by running four workers instead. Kept
     * apart anyway, because the split is what makes the expensive half
     * separately measurable and separately cancellable.
     *
     * On a lossless queue this is the expensive half by a wide margin: a module
     * search fans out across a whole index and then a stream endpoint is
     * opened, tens of seconds against the few the transfer itself takes on a
     * fast connection. Run between transfers, as it used to be, that time was
     * simply the connection standing idle once per track, which is what a long
     * queue spent most of its life doing.
     *
     * Nothing here writes to [_active] or to [DownloadSession]. It may be
     * running for a track that is still queued — or for one that gets cancelled
     * before its turn — and a preparation is not a download.
     */
    internal suspend fun prepare(context: Context, song: Song): Prepared = withContext(Dispatchers.IO) {
        // Downloads preserve the exact item the listener picked. Catalogue
        // matching is a manual playback action and must not silently change a
        // download or its filename.
        val track = song
        // Read once, here, for the whole of this track. Both routes below
        // and the re-resolve inside [Downloader.fetch] have to agree on
        // which rung they are fetching, and re-reading the setting per call
        // would let a change made mid-download splice two renditions into
        // one file.
        val quality = AppSettings.downloadQuality.value

        // Asked before the lookup rather than after it, unlike the check on the
        // route's own filename below. A file already sitting in Music under a
        // lossless extension is the answer to the whole question, and spending
        // a twenty-second module search to arrive at a name we could have
        // guessed is the difference between re-running a 300-track queue in
        // seconds and re-running it in hours. Only the extensions that can only
        // be lossless are worth guessing at: an `.m4a` may be this app's ALAC
        // or its AAC, and adopting the wrong one would quietly answer a request
        // for lossless with a transcode.
        //
        // Asked on every rung, not just Lossless: High keeps an addon's FLAC
        // when nothing lossy beats YouTube (see [SourceResolver.forDownload]),
        // and a FLAC already on disk is the song whatever the setting.
        LOSSLESS_EXTENSIONS.firstNotNullOfOrNull { extension ->
            DownloadStore.existing(context, DownloadStore.fileNameFor(track, extension))
        }?.let { uri ->
            return@withContext Prepared(song.videoId, track, route = null, alreadyAt = uri)
        }

        // BitChord Audio: a file already where this song's download goes in Music/BitChord (its
        // folder and name), under any extension a download is kept as, is the record's lost
        // copy — taken back instead of downloaded beside it as "… (1)". The 332 downloads
        // forgotten on 23 Dec while they were being moved are still there, under these names.
        // Never a FLAC: those are not kept on the phone.
        if (AppSettings.exportDownloads.value) {
            ADOPTABLE_EXTENSIONS.firstNotNullOfOrNull { extension ->
                val place = DownloadLayout.place(track, extension, albumFolder = true)
                DownloadStore.existing(context, place.name, place.folder)
                    ?.takeIf { notTheOld(song.videoId, it) && lastsAsLong(context, it, track.durationText) }
            }?.let { uri ->
                Log.d(TAG, "${song.videoId}: '${track.title}' is already in Music/BitChord; adopting it")
                return@withContext Prepared(song.videoId, track, route = null, alreadyAt = uri)
            }
        }

        // Asked for from the Cached songs folder: the copy already on disk is
        // the answer, if it is whole. See [fromCache].
        if (fromCache.remove(song.videoId) && !DownloadSkips.restricted) {
            AudioCache.completeCopyOf(song.videoId)?.let(::cachedRoute)?.let { route ->
                Log.d(TAG, "downloading ${song.videoId} from the song cache as .${route.extension}")
                return@withContext Prepared(song.videoId, track, route = route, alreadyAt = null)
            }
        }
        val route = try {
            routeFor(context, track, quality)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No connection, or nothing would resolve. A complete copy in the
            // song cache is still the song, and better saved than refused.
            if (e is DownloadSkips.Skipped) throw e
            AudioCache.completeCopyOf(song.videoId)?.let(::cachedRoute)
                ?.also { Log.w(TAG, "${song.videoId} could not be fetched (${e.message}); saving the cached copy") }
                ?: throw e
        }
        Log.d(TAG, "downloading ${song.videoId} as .${route.extension} (${route.describe}, ${quality.label})")
        Prepared(song.videoId, track, route = route, alreadyAt = null)
    }

    /**
     * What [prepare] worked out, ready for a transfer to be run against it.
     *
     * [videoId] rides along so a look-ahead can be checked against the track
     * actually taken off the queue: the two diverge whenever something is
     * cancelled while its route is being resolved, and a plan applied to the
     * wrong track would write one song's bytes under another's name.
     */
    internal class Prepared(
        val videoId: String,
        /** The catalogue track behind the row, which may not be the row. */
        val track: Song,
        /** Null when [alreadyAt] answered the question instead. */
        val route: Route?,
        /** A file already in Music that is this download, if there is one. */
        val alreadyAt: Uri?,
    )

    /**
     * Fetch the bytes [plan] points at and publish them.
     *
     * Owns the destination from end to end: every exit out of here either
     * commits or aborts, so a caller is free to call it a second time with a
     * freshly resolved plan without the first attempt leaving anything behind.
     */
    private suspend fun transfer(context: Context, song: Song, plan: Prepared) {
        val id = song.videoId
        val track = plan.track

        // Already there from a previous run the record lost track of — adopt it
        // rather than writing a second copy beside it.
        plan.alreadyAt?.let { uri ->
            remember(song, track, uri)
            markAdopted(song.videoId)
            DownloadSession.done(id)
            clear(id)
            return
        }
        val route = plan.route ?: error("Nothing to download")

        var pending: DownloadStore.Pending? = null
        var lyrics: Deferred<LyricsTag.Embeddable?>? = null
        var artwork: Deferred<MediaTagger.Artwork?>? = null
        try {
            coroutineScope {
                // Started before the transfer rather than after it, so four lyric
                // services are being raced while the bytes are already moving. Done
                // after the commit instead, every download would pay the slowest of
                // them in dead time — and it is a *suspending* wait, so it would sit
                // in the one stretch of this function that has no way back: past the
                // commit, [pending] is null and a cancellation there would abandon a
                // finished file that nothing has recorded yet. Awaited below while
                // there is still a pending destination to abort.
                //
                // [LyricsTag.forTrack] is contracted not to throw for anything but
                // cancellation, and that contract is load-bearing here: this is a
                // plain child of the scope, so a failure inside it would cancel the
                // download it was only meant to decorate.
                // HLS has no tag container, but its private offline package has
                // sidecars for exactly the same lyrics and full-resolution cover.
                val tagging = route.taggable && (route.offlineHls != null || MediaTagger.carriesTags(route.extension))
                if (tagging) {
                    lyrics = async { LyricsTag.forTrack(track) }
                }
                // BitChord Audio: the cover is kept beside every download, tagged or not (a copy
                // of your own pCloud file isn't retagged), so it shows with the phone offline.
                artwork = async { MediaTagger.artworkFor(context, track) }

                // BitChord Audio: Artist/Year - Album/NN - Title - Artist - Album - Year.ext (as Biblioteca)
                DownloadLayout.lookUpTrackNumber(track)
                val place = DownloadLayout.place(track, route.extension)
                val name = place.name
                val alreadyThere = (DownloadStore.existing(context, name, place.folder)
                    ?: DownloadStore.existing(context, DownloadStore.fileNameFor(track, route.extension)))
                    ?.takeIf { notTheOld(song.videoId, it) }
                if (alreadyThere != null) {
                    Log.d(TAG, "$name is already in Music; adopting it")
                    remember(song, track, alreadyThere, artworkUri = MediaTagger.persistArtwork(context, track.thumbnailUrl, artwork?.await()))
                    markAdopted(song.videoId)
                    DownloadSession.done(id)
                    clear(id)
                    return@coroutineScope
                }

                val manifest = route.offlineHls
                if (manifest != null) {
                    val onSegment: (Long, Long) -> Unit = { written, total ->
                        val fraction = written.toFloat() / total
                        _active.update { it + (id to DownloadState.Running(fraction)) }
                        DownloadSession.running(id, fraction)
                    }
                    val savedUri = if (manifest.dash) {
                        OfflineDash.save(
                            context = context,
                            id = id,
                            url = manifest.url,
                            headers = manifest.headers,
                            onProgress = onSegment,
                            lyrics = lyrics?.await(),
                            artwork = artwork?.await(),
                        )
                    } else {
                        OfflineHls.save(
                            context = context,
                            id = id,
                            url = manifest.url,
                            headers = manifest.headers,
                            onProgress = onSegment,
                            lyrics = lyrics?.await(),
                            artwork = artwork?.await(),
                        )
                    }
                    remember(song, track, savedUri, route.downloadFormat)
                    noteOrigin(id, route.origin)
                    DownloadSession.done(id)
                    clear(id)
                    Log.d(TAG, "saved offline ${if (manifest.dash) "DASH" else "HLS"} package for $name")
                    return@coroutineScope
                }

                val destination = DownloadStore.begin(context, name, route.mimeType, place.folder)
                pending = destination
                destination.openStream().use { sink ->
                    route.write(sink) { written, total ->
                        val fraction = written.toFloat() / total
                        _active.update { it + (id to DownloadState.Running(fraction)) }
                        DownloadSession.running(id, fraction)
                    }
                }
                val words = lyrics?.await()
                val cover = artwork?.await()
                // Publish only after metadata is part of the file. This keeps
                // concurrent album workers from exposing untagged tracks.
                if (tagging) MediaTagger.embed(context, destination.tagUri, track, route.extension, words, cover)
                val artworkUri = MediaTagger.persistArtwork(context, track.thumbnailUrl, cover)
                val savedUri = destination.commit()
                pending = null
                remember(song, track, savedUri, route.downloadFormat, artworkUri)
                noteOrigin(id, route.origin)
                DownloadUpgrader.markFromLibrary(id, route.fromLibrary)
                DownloadSession.done(id)
                clear(id)
                Log.d(TAG, "saved ${place.folder}/$name")
                // BitChord Audio: every album has its folder from the first song now; downloads
                // saved before stay where they are (nothing already on the phone is moved).
            }
        } catch (e: Throwable) {
            pending?.abort()
            throw e
        } finally {
            // Every exit needs this, not just the failing ones: the adopt-it
            // path above returns with the lookup still in flight, and
            // [coroutineScope] does not return while a child of it is running —
            // so an unwaited job would hold the whole queue up for the length of
            // a lyrics search per already-downloaded track.
            lyrics?.cancel()
            artwork?.cancel()
        }
    }

    /**
     * One resolved download: what to call the file, what to tell the store it
     * is, and how to fill it.
     *
     * Exists so [run] has one linear body rather than two nearly-identical
     * ones. Everything after the bytes are chosen — the duplicate check, the
     * pending row, the commit, the tagging, the abort on failure — is the same
     * work whichever server the audio came from, and the two routes differ only
     * in these four answers.
     */
    internal class Route(
        val extension: String,
        val mimeType: String,
        /** For the log line, so a download's provenance is on the record. */
        val describe: String,
        /** Short premium-rendition badge shown only in BitChord's Downloads list. */
        val downloadFormat: String? = null,
        val taggable: Boolean = true,
        val offlineHls: Manifest? = null,
        /** BitChord Audio: the library file's id when this is a copy of it. */
        val fromLibrary: String? = null,
        /** BitChord Audio: who gives the bytes, kept with the download ([originOf]). */
        val origin: String = DownloadOrigin.CACHE,
        val write: suspend (OutputStream, (written: Long, total: Long) -> Unit) -> Unit,
    )

    /** BitChord Audio: a copy of the library's own file — saved as it is, not retagged. */
    private fun Route.untouched(url: String? = null): Route = Route(
        fromLibrary = url?.let { com.music.bitchord.data.webdav.WebDavConfig.idFor(it) },
        origin = DownloadOrigin.LIBRARY,
        // The library file's own extension when it is the same kind of file (.opus for an Ogg).
        extension = url?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { (it == extension) || (it == "opus" && extension == "ogg") || (it == "m4b" && extension == "m4a") } ?: extension, mimeType = mimeType, describe = "$describe, from the library",
        downloadFormat = downloadFormat, taggable = false, offlineHls = offlineHls, write = write,
    )

    /**
     * A stream that arrived as an index rather than as audio, and which of the
     * two index formats it is. Both are saved into the same offline package —
     * see [OfflineDash] — so [dash] only decides who does the parsing.
     */
    internal class Manifest(
        val url: String,
        val headers: Map<String, String>,
        val dash: Boolean = false,
    )

    /**
     * Where this download's bytes are coming from.
     *
     * A row picked from a source — the Addons search, or anything queued from
     * one — is fetched from that source first, as the row it is. Everything
     * else, and a row whose source has nothing, is matched by title across the
     * configured sources, and YouTube is what happens when none of them can
     * serve it — see [SourceResolver.forDownload] for what "can" means, which
     * is narrower here than it is for playback.
     *
     * Never YouTube for a source row, though. Its id is not a video id, so the
     * resolve could only fail — and before this, that failure was what saved
     * the playback cache's copy in its place, whatever that happened to be.
     *
     * @param quality read once by the caller and passed down, so that a setting
     *   changed while this track is in the queue applies to the next one rather
     *   than to the middle of this one. [Downloader.fetch] resolves again after
     *   a mid-download refusal and has to ask for the same rung it started on.
     */
    private suspend fun routeFor(context: Context, track: Song, quality: DownloadQuality): Route {
        // BitChord Audio: your own file in pCloud is downloaded as it is — never looked for by its
        // title among the sources, which missed some (then tried YouTube with a pCloud address).
        if (com.music.bitchord.data.webdav.WebDavConfig.isWebDavId(track.videoId) && DownloadSkips.allowed(DownloadSkips.Choice.MY_LIBRARY)) {
            val url = com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(track.videoId)
            val kept = url?.let { keepable(SourceStream(url = it), null) }
            kept?.let { sourceRoute(context, track, it) }?.let { return it.untouched(url) }
            com.music.bitchord.data.TrackLog.w(TAG, "${track.videoId}: the pCloud file couldn't be read for a download (${if (url == null) "no address" else "not readable"})")
            // BitChord Audio: with no connection it's the network, not pCloud: [run] waits and tries again.
            if (AppSettings.meteredConnection.value == null) throw java.io.IOException("No connection")
            error("Couldn't read this song from your pCloud — check the connection in pCloud settings")
        }
        // BitChord Audio: a song that is in the Mac's library (song links) is downloaded from its
        // file in pCloud, as it is — the library's bytes, tags and cover, under the library's name
        // (see [DownloadLayout.place]) — before any other source is looked at. Only when pCloud
        // can't give it does the song go to the sources and YouTube as before.
        if (DownloadSkips.allowed(DownloadSkips.Choice.MY_LIBRARY)) {
            (com.music.bitchord.data.library.LibraryLinks.libraryFileFor(track.videoId) ?: libraryFileOverride[track.videoId])
                ?.takeIf { it != track.videoId }
                ?.let { com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(it) }
                ?.let { url ->
                    val kept = keepable(SourceStream(url = url), null)
                    kept?.let { sourceRoute(context, track, it) }?.let {
                        Log.d(TAG, "${track.videoId}: downloading the library's file ${android.net.Uri.decode(url.substringAfterLast('/'))}")
                        return it.untouched(url)
                    }
                    if (AppSettings.meteredConnection.value == null) throw java.io.IOException("No connection")
                    com.music.bitchord.data.TrackLog.w(TAG, "${track.videoId}: the library's file couldn't be read from pCloud; looking elsewhere")
                }
        }
        val row = SourceRegistry.parseTrackKey(track.videoId)
        // BitChord Audio: a row of a source not allowed for downloads is matched elsewhere.
        val rowAllowed = row?.let { DownloadSkips.allowed(DownloadSkips.choiceOf(SourceRegistry.config(it.first)?.kind)) } ?: false
        row?.takeIf { rowAllowed }?.let { (configId, trackId) ->
            fromRow(track, configId, trackId, quality)?.let { kept ->
                sourceRoute(context, track, kept)?.let { return it }
            }
        }
        // BitChord Audio: once a source gave another song's sound for this one, only YouTube's own is asked.
        if (!onlyYouTube(track.videoId)) fromSources(track, quality)?.let { kept ->
            sourceRoute(context, track, kept)?.let { return it }
        }
        if (!DownloadSkips.allowed(DownloadSkips.Choice.YOUTUBE)) {
            throw DownloadSkips.Skipped("Not on ${DownloadSkips.allowedLabels()}")
        }
        if (row != null && rowAllowed) {
            val name = SourceRegistry.config(row.first)?.displayName ?: "its source"
            error("Couldn't download this song from $name — check that it's still connected")
        }
        // MediaStore.Audio refuses audio/webm on affected Android versions.
        // Keep Opus for app-private downloads, but pin exported downloads to
        // AAC-in-MP4 for both the initial resolve and any mid-transfer retry.
        val requireM4a = AppSettings.exportDownloads.value
        val stream = StreamResolver.resolveForDownload(track.videoId, quality.maxKbps, requireM4a)
        return Route(
            extension = stream.downloadExtension,
            mimeType = stream.downloadMimeType,
            describe = "${stream.kbps}kbps ${stream.mimeType}",
            origin = DownloadOrigin.YOUTUBE,
            downloadFormat = youtubeDownloadBadge(stream.downloadExtension, stream.kbps),
            write = { sink, onProgress ->
                Downloader.fetch(track.videoId, stream, quality.maxKbps, requireM4a, sink, onProgress)
            },
        )
    }

    /**
     * A source's stream, with what [Downloader.probe] found at the end of it.
     *
     * The two travel together because the probe is what names the file. Read
     * off the source's own label instead, a manifest was written into
     * something called `.flac` — which is what a `.mpd` did until [OfflineDash]
     * existed, and what the reference addon's extensionless HLS still did.
     */
    private class Kept(val stream: SourceStream, val probe: Downloader.Probe)

    /** How to write [kept], or null when it can't be filed where downloads go. */
    private fun sourceRoute(context: Context, track: Song, kept: Kept): Route? {
        val stream = kept.stream
        return when (val probe = kept.probe) {
            is Downloader.Probe.File -> Route(
                extension = probe.container.extension,
                mimeType = probe.container.mimeType,
                describe = stream.format.summary,
                origin = originName(stream),
                downloadFormat = stream.format.downloadBadge(),
                write = { sink, onProgress ->
                    Downloader.fetchDirect(stream.url, stream.headers, sink, onProgress)
                },
            )
            is Downloader.Probe.Manifest -> {
                val dash = probe.dash
                val assembled = DownloadStore.storable(stream.format.codec)
                    ?.takeIf { it.extension in ManifestFile.EXTENSIONS }
                when {
                    // A manifest's segments are joined back into one ordinary
                    // file — see [ManifestFile] — exported or not, so a lossless
                    // download is a `.flac` wherever it lands. Exports used to
                    // decline manifests instead, which meant YouTube: Tidal
                    // serves every lossless tier as a manifest, so an exporting
                    // user heard FLAC and saved 131kbps AAC.
                    assembled != null -> Route(
                        extension = assembled.extension,
                        mimeType = assembled.mimeType,
                        describe = "${stream.format.summary} (assembled from ${if (dash) "DASH" else "HLS"})",
                        origin = originName(stream),
                        downloadFormat = stream.format.downloadBadge(),
                        write = { sink, onProgress ->
                            ManifestFile.write(
                                context.cacheDir, stream.url, stream.headers, dash,
                                assembled.extension, sink, onProgress,
                            )
                        },
                    )
                    // Only a codec the assembler can't file gets this far, and
                    // [keepable] has already kept it out of an export.
                    AppSettings.exportDownloads.value -> {
                        Log.d(TAG, "can't export a ${stream.format.summary} manifest for ${track.videoId}")
                        null
                    }
                    // DASH is saved *as* HLS — see [OfflineDash] for why — so
                    // both kinds land as the same package and are named for
                    // what was written rather than for what was fetched.
                    else -> Route(
                        extension = "m3u8",
                        mimeType = "application/vnd.apple.mpegurl",
                        describe = stream.format.summary,
                        origin = originName(stream),
                        downloadFormat = stream.format.downloadBadge(),
                        offlineHls = Manifest(stream.url, stream.headers, dash = dash),
                        write = { sink, onProgress ->
                            Downloader.fetchDirect(stream.url, stream.headers, sink, onProgress)
                        },
                    )
                }
            }
        }
    }

    /**
     * A route that copies [copy] out of the song cache instead of fetching
     * anything, or null when it cannot be filed where downloads go: exported
     * downloads are pinned away from WebM for the same MediaStore reason
     * [routeFor] gives.
     */
    private fun cachedRoute(copy: AudioCache.CompleteCopy): Route? {
        if (copy.extension == "webm" && AppSettings.exportDownloads.value) return null
        // BitChord Audio: a FLAC heard from the cache is not kept as the download (no FLAC on the phone).
        if (copy.extension == "flac" || copy.extension == "wav") return null
        return Route(
            extension = copy.extension,
            mimeType = copy.mimeType,
            describe = "song cache, ${copy.length} bytes",
            downloadFormat = if (copy.extension == "flac") "FLAC" else null,
            write = { sink, onProgress -> AudioCache.copyOut(copy, sink, onProgress) },
        )
    }

    /**
     * The stream to keep for [track] from a configured source, with how to file
     * it — or null, which is not a failure, just YouTube's turn.
     *
     * Usually a bit-exact one; not always. [SourceResolver.forDownload] falls
     * back to the best lossy copy any enabled source holds when nothing has the
     * recording losslessly, and only gives up on the sources entirely when what
     * they offer would not beat YouTube's own AAC. Which of those happened is
     * the resolver's business — from here it is a URL and a codec either way.
     *
     * Bounded, because a module search waits on every backend it has (see
     * `ModuleSource.SEARCH_PATIENT_MS`) and does that once per query the matcher
     * offers. The bound is handed *to* the resolver rather than wrapped round
     * it: wrapped, running out of time threw away every answer already in hand
     * along with the slow one, and a JioSaavn 320 found in the first second
     * went to YouTube's Opus because an addon was still thinking.
     *
     * Whether a candidate can become a file at all is [keepable]'s question,
     * and the resolver asks it of every candidate before one may win — see
     * [SourceResolver.forDownload]'s `keep`.
     *
     * @param quality pinned by [run] for the whole of this track. Passed on to
     *   the resolver rather than left to it, so that the twenty seconds this may
     *   spend searching cannot be a window in which the setting changes and the
     *   two halves of one decision disagree.
     */
    private suspend fun fromSources(track: Song, quality: DownloadQuality): Kept? {
        val target = TrackMatcher.targetOf(track)
        val probes = java.util.concurrent.ConcurrentHashMap<String, Downloader.Probe>()
        // The resolver keeps to [SOURCE_LOOKUP_MS] on its own. This outer bound
        // is only the backstop for a request that ignores cancellation, and
        // landing on it is worth a line in the log, because it means the
        // inner one didn't hold.
        var timedOut = true
        val stream = withTimeoutOrNull(SOURCE_LOOKUP_MS + LOOKUP_BACKSTOP_MS) {
            try {
                SourceResolver.forDownload(
                    target,
                    SourceResolver.requestForDownload(quality),
                    keep = { candidate ->
                        candidate.takeIf { DownloadSkips.allowed(DownloadSkips.choiceOf(it)) }
                            ?.let { keepable(it, target.durationSec) }
                            ?.also { probes[it.stream.url] = it.probe }
                            ?.stream
                    },
                    budgetMs = SOURCE_LOOKUP_MS,
                    videoId = track.videoId,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "source lookup failed for ${track.videoId}: ${e.message}")
                null
            }.also { timedOut = false }
        }
        if (timedOut) {
            Log.w(TAG, "source lookup for ${track.videoId} overran its own budget; downloading it from YouTube")
        }
        stream ?: return null
        return probes[stream.url]?.let { Kept(stream, it) }
    }

    /**
     * [track] from the source it is a row of, as itself — see
     * [SourceResolver.forDownloadOfRow] — or null to match it elsewhere.
     */
    private suspend fun fromRow(track: Song, configId: String, trackId: String, quality: DownloadQuality): Kept? {
        val stream = try {
            SourceResolver.forDownloadOfRow(
                configId,
                trackId,
                track.sourceQuality,
                SourceResolver.requestForDownload(quality),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "row lookup failed for ${track.videoId}: ${e.message}")
            null
        }
        if (stream == null) {
            Log.d(TAG, "${track.videoId}: its own source has nothing to download; matching it elsewhere")
            return null
        }
        return keepable(stream, TrackMatcher.targetOf(track).durationSec)
    }

    /**
     * [stream] as something a download can keep, described by its bytes — or
     * null when it can't be kept.
     *
     * Three things come out of the probe that the source's label couldn't be
     * trusted with:
     *
     *  - **The container.** An addon's `aac` or `mp3` used to have no file
     *    type to land in at all, so it went to YouTube — while JioSaavn, which
     *    always says `mp4`, never did. That asymmetry was the whole of "with an
     *    addon connected it still downloads JioSaavn or Opus".
     *  - **Whether it is a manifest.** Labels lie about this one in particular;
     *    see [Downloader.probe].
     *  - **A codec and bitrate where the source stated neither.** Playback
     *    accepts an undescribed stream and lets the decoder work it out. A
     *    download has to name the file and judge it against YouTube first, so
     *    the codec comes from the bytes and the bitrate from the file's length
     *    over the track's — marked inferred, as an addon's tier-derived 320 is.
     */
    private suspend fun keepable(stream: SourceStream, durationSec: Int?): Kept? {
        val probe = Downloader.probe(stream.url, stream.headers, stream.format.codec)
        if (probe == null) {
            Log.d(TAG, "${stream.format.summary}: not a file a download can keep; passing")
            return null
        }
        val export = AppSettings.exportDownloads.value
        return when (probe) {
            is Downloader.Probe.Manifest -> {
                val assembles = DownloadStore.storable(stream.format.codec)?.extension in ManifestFile.EXTENSIONS
                if (export && !assembles) {
                    Log.d(TAG, "${stream.format.summary}: a manifest an export can't file; passing")
                    return null
                }
                Kept(stream, probe)
            }
            is Downloader.Probe.File -> {
                val container = probe.container
                // MediaStore.Audio refuses audio/webm on affected Android
                // versions — the same reason YouTube's route pins exports to AAC.
                if (export && container == Downloader.Container.WEBM) {
                    Log.d(TAG, "${stream.format.summary}: WebM can't be exported; passing")
                    return null
                }
                val described = stream.format.copy(
                    codec = container.codec ?: stream.format.codec ?: container.extension,
                )
                val measured = estimatedKbps(probe.totalBytes, stream.durationSec ?: durationSec)
                    ?.takeIf { described.kbps == null && described.isLossless != true }
                val format = if (measured != null) {
                    described.copy(kbps = measured, kbpsInferred = true)
                } else {
                    described
                }
                Kept(stream.copy(format = format), probe)
            }
        }
    }

    /** A file's average bitrate from its size and running time, when both are known. */
    internal fun estimatedKbps(totalBytes: Long?, durationSec: Int?): Int? {
        if (totalBytes == null || durationSec == null || durationSec <= 0) return null
        return (totalBytes * 8 / 1000 / durationSec).toInt().takeIf { it > 0 }
    }

    /** Back to "not downloaded" — used for success, where [saved] takes over, and for cancellation. */
    private fun clear(videoId: String) {
        _active.update { it - videoId }
    }

    private fun fail(videoId: String, reason: String) {
        _active.update { it + (videoId to DownloadState.Failed(reason)) }
        DownloadSession.failed(videoId, reason)
    }

    /**
     * A failure a user can read. The message on an [error] raised in this
     * package is already written for them; anything else is a network fault
     * with a class name for a message.
     *
     * [IllegalArgumentException] is in here because of one that wasn't: the
     * media store throws it for a MIME type it won't accept, and for a while
     * every download on this device failed that way and reported itself as a
     * connection problem. The message it carries is not written for a user, but
     * `Unsupported MIME type audio/webm` at least sends someone looking in the
     * right direction.
     */
    private fun Exception.friendly(): String = when {
        (this is IllegalStateException || this is IllegalArgumentException) &&
            !message.isNullOrBlank() -> message!!
        else -> "Download failed — check your connection"
    }

    /**
     * How long the source lookup may hold a download up before it goes to
     * YouTube regardless.
     *
     * **This has to clear `ModuleSource.SEARCH_PATIENT_MS`, and for a long time
     * it didn't.** It was 20s against a patient window of 25s, which made the
     * arithmetic decide the outcome: [SourceResolver.forDownload] asks every
     * source with `waitForAll = true`, that flag buys each module the full 25s
     * patient window, and this timeout fired five seconds before the window it
     * was waiting on could even close. Every track whose modules were not
     * unusually quick came back null — not "no source has it", but "nobody was
     * asked for long enough" — and null here means YouTube. So a Lossless
     * setting reliably produced YouTube's AAC, and it looked like a bulk-only
     * fault because it *was* one: a single download runs with the engines to
     * itself and lands inside 20s, while four workers sharing three interpreter
     * engines per module (`QuickJsExecutor.ENGINES_PER_MODULE`) do not.
     *
     * Sized off what it actually bounds, therefore, rather than off the playback
     * timeout it used to be matched to. One patient search is 25s, the matcher
     * offers up to three queries (`TrackMatcher.queries` — the third only for a
     * kana title, in the other script), and [streamBest] may then open up to
     * `STREAM_ATTEMPTS` stream endpoints on the winner. Eighty-five seconds
     * covers a slow-but-working index; it is still finite, because the
     * alternative is the queue stalled per track on modules that simply do not
     * have the recording.
     *
     * The comparison with playback is no longer the right one and is worth
     * stating plainly: `PlaybackService.SUBSTITUTE_TIMEOUT_MS` is short because
     * a listener is staring at a paused player. Nothing is waiting here, the
     * answer becomes a permanent file, and re-fetching it later costs the whole
     * download again.
     *
     * It bounds the lossy half of that lookup too, which is why
     * [SourceResolver.forDownload] runs both halves at once rather than in
     * turn: a fast source queued behind a slow one would spend this budget
     * waiting for a module and never be asked.
     *
     * The resolver keeps to it itself (`budgetMs`), deciding on whatever has
     * answered when it runs out — see [fromSources] for why that matters.
     */
    private const val SOURCE_LOOKUP_MS = 85_000L

    /** How far past [SOURCE_LOOKUP_MS] the outer backstop in [fromSources] waits. */
    private const val LOOKUP_BACKSTOP_MS = 15_000L

    /**
     * The extensions a file in Music can carry that say, on their own, that a
     * lossless request has already been answered.
     *
     * `m4a` is deliberately absent even though an ALAC download is filed as
     * one: an `.m4a` in this folder is just as likely to be the AAC a
     * download at the High rung wrote, and there is nothing in the name to
     * separate them. Guessing wrong there would answer a request for lossless
     * with a transcode and never fetch the real thing.
     */
    // BitChord Audio: none — a FLAC or WAV already in Music is never taken as the download (no FLAC on the phone).
    private val LOSSLESS_EXTENSIONS = emptyList<String>()

    /**
     * BitChord Audio: [uri] is not the file already recorded for [videoId] — that one is being
     * made again (a changed file in Biblioteca, another version), and taking it back would
     * leave the old copy in place and report the new one as never saved.
     */
    private fun notTheOld(videoId: String, uri: Uri): Boolean =
        _saved.value[videoId] != uri.toString() && !refusedFor(videoId, uri.toString()) && !adoptingRefused(videoId)

    private const val KEY_NO_ADOPT = "no_adopt"

    private fun noAdopting(videoIds: Collection<String>) {
        if (videoIds.isEmpty()) return
        val p = adoptedPrefs() ?: return
        p.edit().putStringSet(KEY_NO_ADOPT, p.getStringSet(KEY_NO_ADOPT, emptySet()).orEmpty() + videoIds).apply()
    }

    private fun adoptingRefused(videoId: String): Boolean =
        adoptedPrefs()?.getStringSet(KEY_NO_ADOPT, emptySet())?.contains(videoId) == true

    // ---- Where each download came from -----------------------------------------------------------

    private const val ORIGIN = "from:"
    private const val KEY_ONLY_YOUTUBE = "only_youtube"

    private fun originName(stream: SourceStream): String =
        stream.sourceConfigId?.let { SourceRegistry.config(it)?.displayName } ?: DownloadSkips.choiceOf(stream).label

    private fun noteOrigin(videoId: String, origin: String?) {
        val p = adoptedPrefs() ?: return
        if (origin == null) p.edit().remove(ORIGIN + videoId).apply() else p.edit().putString(ORIGIN + videoId, origin).apply()
    }

    /** BitChord Audio: who gave the download of [videoId]; null when it wasn't noted (before 31 Dec 2026, or taken back by name). */
    fun originOf(videoId: String): String? = adoptedPrefs()?.getString(ORIGIN + videoId, null)

    /** BitChord Audio: a source gave another song for [videoId]: from now on it is downloaded from YouTube. */
    fun askOnlyYouTube(videoId: String) {
        val p = adoptedPrefs() ?: return
        p.edit().putStringSet(KEY_ONLY_YOUTUBE, p.getStringSet(KEY_ONLY_YOUTUBE, emptySet()).orEmpty() + videoId).apply()
    }

    private fun onlyYouTube(videoId: String): Boolean =
        adoptedPrefs()?.getStringSet(KEY_ONLY_YOUTUBE, emptySet())?.contains(videoId) == true

    // ---- Taken back by name, to be heard -------------------------------------------------------

    private const val ADOPTED = "bitchord_adopted"
    private const val KEY_ADOPTED = "ids"
    private const val KEY_REFUSED = "refused"
    private const val KEY_SINCE = "since_done"
    /** 23 Dec 2026, 21:00 UTC: the version that began taking files back by their name (1.9.546). */
    private const val ADOPTING_SINCE = 1_798_059_600L

    private fun adoptedPrefs(): SharedPreferences? = if (::prefs.isInitialized) appContext?.getSharedPreferences(ADOPTED, Context.MODE_PRIVATE) else null
    @Volatile private var appContext: Context? = null

    /**
     * BitChord Audio: the downloads taken back by their file's name ([prepare]), still to be heard
     * against the song ([com.music.bitchord.data.webdav.LibraryQuality]) — a name says nothing of
     * the sound: '風 - Kaze' took back a file with the Digimon ending in it. The first time, every
     * download recorded since taking back began is in it (nothing says which were taken back).
     */
    fun adoptedToHear(): Set<String> {
        val p = adoptedPrefs() ?: return emptySet()
        if (!p.getBoolean(KEY_SINCE, false)) {
            val since = _savedMetadata.value.values.filter { (it.dateAddedSeconds ?: 0) >= ADOPTING_SINCE }.map { it.videoId }
            p.edit().putStringSet(KEY_ADOPTED, p.getStringSet(KEY_ADOPTED, emptySet()).orEmpty() + since).putBoolean(KEY_SINCE, true).apply()
            Log.d(TAG, "taken back by name: ${since.size} downloads since 23 Dec to be heard, a few each night")
        }
        return p.getStringSet(KEY_ADOPTED, emptySet()).orEmpty().filterTo(HashSet()) { it in _saved.value }
    }

    /** How many times each song's download was taken back by name since the app started. */
    private val takenBack = java.util.concurrent.ConcurrentHashMap<String, Int>()
    fun timesTakenBack(videoId: String): Int = takenBack[videoId] ?: 0

    private fun markAdopted(videoId: String) {
        noteOrigin(videoId, null)
        takenBack.merge(videoId, 1, Int::plus)
        val p = adoptedPrefs() ?: return
        p.edit().putStringSet(KEY_ADOPTED, p.getStringSet(KEY_ADOPTED, emptySet()).orEmpty() + videoId).apply()
    }

    /** BitChord Audio: [videoId]'s download, taken back by name, was heard: off the list. */
    fun heardAdopted(videoId: String) {
        val p = adoptedPrefs() ?: return
        val now = p.getStringSet(KEY_ADOPTED, emptySet()).orEmpty()
        if (videoId in now) p.edit().putStringSet(KEY_ADOPTED, now - videoId).apply()
    }

    /**
     * BitChord Audio: the file [uri] was heard not to be [videoId]'s song: never taken back for
     * it again by its name. The file itself stays where it is.
     */
    fun refuse(videoId: String, uri: String) {
        val p = adoptedPrefs() ?: return
        p.edit().putStringSet(KEY_REFUSED, p.getStringSet(KEY_REFUSED, emptySet()).orEmpty() + "$videoId|$uri").apply()
    }

    /** BitChord Audio: the song the file [uri] was taken back for by its name, still to be heard. */
    fun unheard(uri: String): String? = unheardFiles()[uri]

    /** BitChord Audio: every file still to be heard, with its song: asked once for a whole list of songs. */
    fun unheardFiles(): Map<String, String> {
        val saved = _saved.value
        return adoptedToHear().mapNotNull { id -> saved[id]?.let { it to id } }.toMap()
    }

    /** BitChord Audio: the file [uri] was heard not to be the song its name says. */
    fun refused(uri: String): Boolean =
        adoptedPrefs()?.getStringSet(KEY_REFUSED, emptySet()).orEmpty().any { it.substringAfter('|') == uri }

    private fun refusedFor(videoId: String, uri: String): Boolean =
        adoptedPrefs()?.getStringSet(KEY_REFUSED, emptySet())?.contains("$videoId|$uri") == true

    /** BitChord Audio: what a download is saved as, lossy only — see [prepare]. */
    private val ADOPTABLE_EXTENSIONS = listOf("mp3", "m4a", "opus", "ogg", "webm", "aac")

    /**
     * Why a download didn't start, when the reason is a setting rather than a
     * fault.
     *
     * Names the switch, because a refusal that only says no leaves the user
     * looking for a network problem that isn't there. Shared with the callers
     * that show it as a toast so the two cannot drift apart.
     */
    internal const val WIFI_ONLY_REFUSAL = "Downloads are set to Wi-Fi only"

    /** As `DownloadService.WORKERS`, whose reasoning is the same here. */
    private const val BATCH_WORKERS = 4

    /** Dropped when the sheet is reopened; a failure is worth showing once. */
    fun dismissFailure(videoId: String) {
        if (_active.value[videoId] is DownloadState.Failed) clear(videoId)
    }

    private const val KEY_SAVED = "downloaded_tracks"
}

/** BitChord Audio: everything the app knows of its downloads, as one file ([Downloads.COPY]). */
@kotlinx.serialization.Serializable
internal class SavedList(
    val tracks: Map<String, String> = emptyMap(),
    val metadata: Map<String, SavedSongMetadata> = emptyMap(),
    val collections: Map<String, SavedCollection> = emptyMap(),
) {
    /** What is left of it with only the files that [exists], each asked about once. */
    fun present(exists: (String) -> Boolean): SavedList {
        val known = HashMap<String, Boolean>()
        fun there(uri: String) = known.getOrPut(uri) { exists(uri) }
        val kept = tracks.filterValues(::there)
        return SavedList(
            kept,
            metadata.filterValues { there(it.uri) },
            collections.filterValues { c -> c.videoIds.any { it in kept } },
        )
    }
}

@kotlinx.serialization.Serializable
internal data class SavedSongMetadata(
    val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String? = null,
    val durationText: String? = null,
    /**
     * What release this track is off, when the row it was downloaded from knew.
     *
     * Added after the fact and defaulted, so a record written before it existed
     * still decodes — those entries come back with a null album and are filled
     * in from the file's own tags instead, see LocalMediaRepository.
     */
    val albumName: String? = null,
    val uri: String,
    val downloadFormat: String? = null,
    /** Stable creation time for downloads that MediaStore does not index. */
    val dateAddedSeconds: Long? = null,
)

/**
 * Dates for a downloaded file-backed row.
 *
 * Old metadata has no persisted creation time, so the file timestamp is the
 * only honest migration value. From then on the persisted value stays fixed,
 * while modified time continues to follow the file on disk.
 */
internal fun resolvedDownloadDates(
    persistedAddedSeconds: Long?,
    fileModifiedMillis: Long?,
): Pair<Long?, Long?> {
    val modifiedSeconds = fileModifiedMillis?.takeIf { it > 0 }?.div(1_000)
    return (persistedAddedSeconds ?: modifiedSeconds) to modifiedSeconds
}

/** Premium source labels used in BitChord's Downloads list. */
private fun StreamFormat.downloadBadge(): String? = when {
    isDolbyAtmos -> "DOLBY"
    codec.equals("flac", ignoreCase = true) || codec.equals("x-flac", ignoreCase = true) -> "FLAC"
    // BitChord Audio: a lossy copy says its bitrate too (MP3 · 320 kbps), so
    // the download upgrader knows it has nothing to do there.
    (kbps ?: 0) > 0 -> "${codec?.uppercase() ?: "AUDIO"} · $kbps kbps"
    else -> null
}

/**
 * YouTube does not expose a named quality tier once the resolved file has been
 * saved, so retain the concrete codec/container choice and bitrate alongside
 * the download. This is display metadata only: the bytes are still the exact
 * WebM/Opus or MP4/AAC rendition returned by YouTube.
 */
internal fun youtubeDownloadBadge(extension: String, kbps: Int): String? {
    if (kbps <= 0) return null
    val codec = if (extension.equals("m4a", ignoreCase = true)) "AAC" else "OPUS"
    return "$codec · $kbps kbps"
}

/** Recover display metadata for private YouTube downloads made before it was persisted. */
private fun legacyYoutubeDownloadBadge(context: Context, uri: Uri): String? {
    if (!uri.lastPathSegment.orEmpty().substringBefore('?').endsWith(".webm", ignoreCase = true)) {
        return null
    }
    val bitsPerSecond = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
        } finally {
            retriever.release()
        }
    }.getOrNull() ?: return null
    val kbps = ((bitsPerSecond + 500L) / 1_000L).toInt()
    return youtubeDownloadBadge("webm", kbps)
}

/**
 * What a batch download was asked for as a whole.
 *
 * Built by whichever surface the tap came from — a release page's own download
 * button, a shelf card's menu — because that surface is the only thing that
 * knows the answer, and by the time the tracks reach the queue they are forty
 * unrelated rows. Null everywhere a single track is downloaded on its own,
 * which is the honest answer there: one song off an album is not the album.
 */
data class DownloadTarget(
    /**
     * What this release is filed under: its browse id where it has one, so the
     * same album downloaded twice is one entry rather than two.
     */
    val id: String,
    val title: String,
    val subtitle: String = "",
    val thumbnailUrl: String? = null,
    /** Playlists and albums are grouped alike but not billed alike. */
    val playlist: Boolean = false,
)

/**
 * A release the record says was downloaded whole, as it is written down.
 *
 * Only the tracks' ids, not the tracks: a [Song] is a wide row full of things
 * that go stale — like state, autoplay provenance, a resolved local path — and
 * a second copy of one per release is a second copy to keep in step. The songs
 * are looked up out of what the Downloads page already read off disk instead;
 * see [Downloads.collectionsAmong].
 */
@kotlinx.serialization.Serializable
data class SavedCollection(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val thumbnailUrl: String? = null,
    val playlist: Boolean = false,
    /** In the order the page listed them, which is the order to play them in. */
    val videoIds: List<String> = emptyList(),
)

/** A [SavedCollection] with its surviving tracks attached, ready to draw. */
data class DownloadedCollection(
    val id: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val playlist: Boolean,
    val songs: List<Song>,
)
