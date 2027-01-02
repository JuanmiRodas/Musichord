package com.music.bitchord.download

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.music.bitchord.R
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.library.LikeBook
import com.music.bitchord.data.library.LikeHistory
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Keeps the playlists downloaded whole in step with their online copies, while
 * [AppSettings.syncDownloadedPlaylists] is on, and the account's Liked Music
 * downloaded, while [AppSettings.downloadLikedSongs] is.
 *
 * Liked Music is filed as one more downloaded playlist, under
 * [YtMusicRepository.LIKED_MUSIC], so it reads back on the Downloads page like
 * any other. What sets it apart is that the setting stands in for the tap: the
 * first check fetches the whole of it without asking, and a like made in the
 * app brings a quick look at its newest page instead of waiting for the next
 * whole read.
 *
 * BitChord Audio: Liked Music is no part of the scheduled check. Its whole list
 * is read once, each night, for the list of likes ([LikeBook]), and what that
 * read finds is downloaded then ([likedRead]); opening the app looks at the newest page.
 *
 * What is new is worked out fresh on every check and nothing about it is stored
 * until it has been dealt with. That is what makes a check safe to lose at any
 * point: Android stopping the job, the process dying or a page failing all leave
 * the remaining tracks new, and the next check simply finds them again.
 *
 * Only ever adds. A track the listener deleted is still named by its playlist's
 * record, so it does not come back; a track removed online keeps its file.
 */
object PlaylistSync {

    private const val TAG = "BitChord"
    private const val PERIODIC_WORK = "playlist_sync"
    private const val ONE_OFF_WORK = "playlist_sync_now"
    private const val LIKED_WORK = "liked_sync_soon"
    private const val PREFS = "bitchord_playlist_sync"
    private const val KEY_LAST_CHECK = "last_complete_check"
    private const val KEY_LAST_ATTEMPT = "last_attempt" // fork
    private const val CHANNEL_ID = "playlist_updates"
    internal const val KEY_APPROVED = "approved"
    /** Fork: the record a "New songs in X" tap approves; only that one fetches its big batch. */
    internal const val KEY_APPROVED_ID = "approved_id"
    internal const val KEY_LIKED_ONLY = "liked_only"
    /** BitChord Audio: the setting for Liked Music was just turned on: its whole list, now. */
    internal const val KEY_LIKED_WHOLE = "liked_whole"

    /** Android batches this with whatever else is waking the phone in the last [FLEX_HOURS]. */
    private const val PERIOD_HOURS = 12L
    private const val FLEX_HOURS = 4L

    /** How stale the last whole check may be when the app comes to the front. */
    private const val CATCH_UP_MILLIS = 6L * 60 * 60 * 1000

    /** The most one playlist may fetch without being asked; about 1.7 GB of lossless. */
    internal const val ASK_ABOVE = 50

    /**
     * How long after a like the quick look waits. Each like restarts it, so a
     * run of likes is one request rather than one each, and the rating has
     * reached YouTube by the time its list is read.
     */
    private const val LIKED_SETTLE_SECONDS = 20L

    /** BitChord Audio: grace period before deleting an unliked song's download (re-liking cancels it). */
    internal const val UNLIKE_DELETE_DELAY_MS = 10_000L

    /** Between requests for pages and for playlists: none of this is in a hurry. */
    private const val PAUSE_MILLIS = 400L

    /** One check at a time, however many of the triggers fire together. */
    private val running = Mutex()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + com.music.bitchord.data.JobCost("PlaylistSync"))
    private val pendingUnlikes = ConcurrentHashMap<String, Job>()

    /** Whether either setting wants checks run at all. */
    private val enabled: Boolean
        get() = AppSettings.syncDownloadedPlaylists.value || AppSettings.downloadLikedSongs.value

    /**
     * Follows the two settings and the Wi-Fi rule their schedule depends on.
     *
     * Off, this never touches WorkManager, which is initialised on demand for
     * that reason: switches that default to off should cost a launch nothing.
     */
    fun init(app: Application) {
        scope.launch {
            var was: Pair<Boolean, Boolean>? = null
            AppSettings.syncDownloadedPlaylists
                .combine(AppSettings.downloadLikedSongs) { playlists, liked -> playlists to liked }
                .combine(AppSettings.wifiOnlyDownloads) { settings, wifiOnly -> settings to wifiOnly }
                .distinctUntilChanged()
                .collect { (settings, wifiOnly) ->
                    val (playlists, liked) = settings
                    val before = was
                    if (playlists || liked) {
                        // BitChord Audio: only playlists are on a schedule; the likes come with each night's read.
                        if (playlists) schedule(app, wifiOnly, replace = before != null)
                        else WorkManager.getInstance(app).cancelUniqueWork(PERIODIC_WORK)
                        // Only a switch just turned on, not every launch with
                        // one already on: the catch-up below handles those.
                        val turnedOn = before != null &&
                            ((playlists && !before.first) || (liked && !before.second))
                        if (turnedOn) checkNow(app, likedWhole = liked && before?.second == false)
                    } else if (before != null) {
                        cancel(app)
                    }
                    was = settings
                }
        }
        scope.launch {
            // Anything that turns a song liked or unliked, from any surface: the player,
            // a menu, the notification. A rating read off the library or a
            // menu counts too, which costs one page at most and is how a like
            // made on another device gets noticed while the app is open.
            var before = LikeState.overrides.value
            LikeState.overrides.collect { now ->
                val newlyLikedIds = now.filter { (id, status) ->
                    status == LikeStatus.LIKE && before[id] != LikeStatus.LIKE
                }.keys
                val likedCollection = Downloads.collections.value[YtMusicRepository.LIKED_MUSIC]?.videoIds.orEmpty()
                val newlyUnlikedIds = now.filter { (id, status) ->
                    status == LikeStatus.INDIFFERENT && before[id] != LikeStatus.INDIFFERENT &&
                        (before[id] == LikeStatus.LIKE || LikedMusicCache.wasUnliked(id) || id in likedCollection)
                }.keys
                before = now
                for (id in newlyLikedIds) cancelPendingUnlike(id)
                if (newlyLikedIds.isNotEmpty() && AppSettings.downloadLikedSongs.value) checkLikedSoon(app)
                if (AppSettings.downloadLikedSongs.value) {
                    for (id in newlyUnlikedIds) scheduleUnlikeDelete(app, id)
                }
            }
        }
        scope.launch {
            // BitChord Audio: local-only likes (pCloud / JioSaavn) don't go through LikeState.overrides.
            var beforeLocal = LocalLikes.liked.value.keys
            var firstEmission = true
            LocalLikes.liked.collect { now ->
                val current = now.keys
                if (firstEmission) {
                    firstEmission = false
                    beforeLocal = current
                    return@collect
                }
                val added = current - beforeLocal
                val removed = beforeLocal - current
                beforeLocal = current
                for (id in added) cancelPendingUnlike(id)
                if (AppSettings.downloadLikedSongs.value) {
                    for (id in removed) scheduleUnlikeDelete(app, id)
                }
            }
        }
        scope.launch {
            // BitChord Audio: clean up old unliked downloads once downloads and likes are loaded.
            if (!AppSettings.downloadLikedSongs.value) return@launch
            Downloads.saved.first { it.isNotEmpty() }
            LikedMusicCache.likedIds.combine(LikeBook.version) { yt, _ -> LikeBook.leads || yt.isNotEmpty() }
                .first { it }
            delay(15_000L)
            runCatching { pruneUnlikedDownloads(app, "startup") }
                .onFailure { Log.w(TAG, "unliked downloads startup prune failed: ${it.message}") }
        }
        LikedMusicCache.onWalked = { songs ->
            scope.launch {
                runCatching { likedRead(app, songs) }.onFailure { Log.w(TAG, "liked songs of the night: ${it.message}") }
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (!enabled || !catchUpDue(app)) return
                if (AppSettings.syncDownloadedPlaylists.value) checkNow(app)
            }
        })
        // BitChord Audio: opening the app reads the newest likes for the list of likes; here only what it found.
        LikedMusicCache.onNew = { if (AppSettings.downloadLikedSongs.value) checkLikedSoon(app) }
        LikeBook.onPending = { n -> post(app, PENDING_NOTICE, pendingNotification(app, n)) }
    }

    /**
     * Queues a check to run as soon as its conditions allow.
     *
     * @param approvedId the playlist whose batch over [ASK_ABOVE] is fetched (only that one), replacing a
     *   check still waiting so that the answer is not lost to one that won't.
     */
    fun checkNow(context: Context, approvedId: String? = null, likedWhole: Boolean = false) { // fork: was approved: Boolean, which approved every playlist's batch
        val approved = approvedId != null
        val request = OneTimeWorkRequestBuilder<PlaylistSyncWorker>()
            .setConstraints(constraints(AppSettings.wifiOnlyDownloads.value))
            .setInputData(workDataOf(KEY_APPROVED to approved, KEY_APPROVED_ID to approvedId, KEY_LIKED_WHOLE to likedWhole))
            .addTag(ONE_OFF_WORK) // fork: approvals are unique per playlist; cancel() reaches them by tag
            .build()
        val policy = if (approved || likedWhole) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        // fork: one unique work per approved playlist, so a second tap doesn't replace the first one's
        WorkManager.getInstance(context).enqueueUniqueWork(if (approved) "${ONE_OFF_WORK}_$approvedId" else ONE_OFF_WORK, policy, request)
    }

    /**
     * Queues a look at the newest page of Liked Music, where a new like lands,
     * [LIKED_SETTLE_SECONDS] from now. Replaces one still waiting, so the
     * wait restarts with every like.
     */
    private fun checkLikedSoon(context: Context) {
        val request = OneTimeWorkRequestBuilder<PlaylistSyncWorker>()
            .setConstraints(constraints(AppSettings.wifiOnlyDownloads.value))
            .setInitialDelay(LIKED_SETTLE_SECONDS, TimeUnit.SECONDS)
            .setInputData(workDataOf(KEY_LIKED_ONLY to true))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(LIKED_WORK, ExistingWorkPolicy.REPLACE, request)
    }

    internal fun cancel(context: Context) {
        val work = WorkManager.getInstance(context)
        work.cancelUniqueWork(PERIODIC_WORK)
        work.cancelUniqueWork(ONE_OFF_WORK)
        work.cancelAllWorkByTag(ONE_OFF_WORK) // fork: the per-playlist approvals
        work.cancelUniqueWork(LIKED_WORK)
    }

    private fun schedule(context: Context, wifiOnly: Boolean, replace: Boolean) {
        val request = PeriodicWorkRequestBuilder<PlaylistSyncWorker>(
            PERIOD_HOURS,
            TimeUnit.HOURS,
            FLEX_HOURS,
            TimeUnit.HOURS,
        ).setConstraints(constraints(wifiOnly)).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    private fun constraints(wifiOnly: Boolean): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .setRequiresStorageNotLow(true)
        .build()

    private fun catchUpDue(context: Context): Boolean = catchUpDue( // fork: the last attempt counts too
        System.currentTimeMillis(),
        prefs(context).getLong(KEY_LAST_CHECK, 0L),
        prefs(context).getLong(KEY_LAST_ATTEMPT, 0L),
    )

    /**
     * Fork: a catch-up is due when the last complete check and the last attempt are both
     * [CATCH_UP_MILLIS] old. One playlist that always fails (deleted online, private) kept every
     * check incomplete, so every app open re-read every followed playlist.
     */
    internal fun catchUpDue(now: Long, lastComplete: Long, lastAttempt: Long): Boolean =
        now - lastComplete >= CATCH_UP_MILLIS && now - lastAttempt >= CATCH_UP_MILLIS

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- A check ------------------------------------------------------------

    /**
     * Goes through every eligible playlist in turn, then Liked Music when that is asked for.
     *
     * Only a check that read every playlist to its end is stamped as done, so
     * one that failed partway is due again the next time the app is opened.
     *
     * @param likedOnly the quick look after a like: the newest page of Liked
     *   Music and nothing else. Never stamped, since it reads no whole list.
     * @param likedWhole BitChord Audio: all of Liked Music too (its setting just turned on).
     */
    internal suspend fun check(context: Context, approvedId: String?, likedOnly: Boolean = false, likedWhole: Boolean = false) { // fork: was approved: Boolean
        val approved = approvedId != null
        // An approval or a like waits its turn: the check already running may
        // be past the part that would have covered it. Anything else would only
        // repeat that check.
        if (approved || likedOnly) running.lock() else if (!running.tryLock()) return
        try {
            if (!storageWritable(context)) return
            if (!approved) prefs(context).edit().putLong(KEY_LAST_ATTEMPT, System.currentTimeMillis()).apply() // fork
            var whole = true
            if (!likedOnly && AppSettings.syncDownloadedPlaylists.value) {
                // fork: an approval checks its own playlist only; it used to check them all, approved
                for (id in approvedId?.let { listOf(it) } ?: Downloads.collections.value.keys.toList()) {
                    if (!AppSettings.syncDownloadedPlaylists.value || !AppSettings.downloadsAllowedNow) {
                        whole = false
                        break
                    }
                    val record = Downloads.collections.value[id] ?: continue
                    val browseId = syncableBrowseId(record) ?: continue
                    // Its own pass below while that setting is on.
                    if (browseId == YtMusicRepository.LIKED_MUSIC && AppSettings.downloadLikedSongs.value) continue
                    val listing = readWholePlaylist(
                        first = { YtMusicRepository.browseSongs(browseId) },
                        more = { YtMusicRepository.moreSongs(it) },
                    )
                    if (!listing.complete) whole = false
                    update(context, record, listing, approved = record.id == approvedId) // fork: was approved
                    delay(PAUSE_MILLIS)
                }
            }
            if (AppSettings.downloadLikedSongs.value && approvedId == null && (likedOnly || likedWhole)) {
                if (!AppSettings.downloadsAllowedNow || !checkLiked(context, approved, likedOnly)) whole = false
            }
            // fork: one playlist read isn't a complete check
            if (whole && !likedOnly && !approved) prefs(context).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        } finally {
            running.unlock()
        }
    }

    /**
     * Brings the downloaded Liked Music up to date with the account's.
     *
     * With no record of it yet this is the first fill, which reads the whole
     * list and fetches it without asking: turning the setting on was the ask.
     * After that a [newestOnly] look reads one page, since a like always lands
     * at the top, and leaves anything deeper to the night's whole read ([likedRead]).
     *
     * Only ever adds, like the playlists: un-liking a song keeps its file.
     *
     * @return whether the list was read to its end.
     */
    private suspend fun checkLiked(context: Context, approved: Boolean, newestOnly: Boolean): Boolean {
        val existing = Downloads.collections.value[YtMusicRepository.LIKED_MUSIC]
        val listing = if (newestOnly && existing != null) {
            val page = YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC).getOrNull()
                ?: return false
            Listing(page.songs.distinctBy { it.videoId }, complete = true, cover = page.header?.thumbnailUrl)
        } else {
            readWholePlaylist(
                first = { YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC) },
                more = { YtMusicRepository.moreSongs(it) },
            )
        }
        likedListed(context, existing, listing, approved, announce = !newestOnly)
        if (!newestOnly && listing.complete && listing.songs.isNotEmpty()) {
            pruneUnlikedDownloadsLocked(context, "liked-walk")
        }
        return listing.complete
    }

    /**
     * BitChord Audio: Liked Music was just read whole for the list of likes (each night): its songs
     * not downloaded yet are, without the list being read a second time.
     */
    private suspend fun likedRead(context: Context, songs: List<Song>) {
        if (!AppSettings.downloadLikedSongs.value || !AppSettings.downloadsAllowedNow || !storageWritable(context)) return
        running.withLock {
            val existing = Downloads.collections.value[YtMusicRepository.LIKED_MUSIC]
            likedListed(context, existing, Listing(songs, complete = true), approved = false, announce = true)
            if (songs.isNotEmpty()) pruneUnlikedDownloadsLocked(context, "liked-walk")
        }
    }

    // ---- Unlike grace cleanup & old unliked pruning ------------------------

    /** BitChord Audio: reusable cancellable grace timer (also unit-tested with virtual time). */
    internal fun scheduleGraceJob(
        targetScope: CoroutineScope,
        jobs: ConcurrentHashMap<String, Job>,
        id: String,
        delayMs: Long,
        action: suspend () -> Unit,
    ): Job {
        jobs.remove(id)?.cancel()
        lateinit var created: Job
        created = targetScope.launch {
            try {
                delay(delayMs)
                action()
            } finally {
                jobs.remove(id, created)
            }
        }
        jobs[id] = created
        return created
    }

    private fun cancelPendingUnlike(id: String) {
        val group = setOf(id) + runCatching { LocalLikes.heartCopiesOf(id) }.getOrDefault(emptySet())
        for (c in group) pendingUnlikes.remove(c)?.cancel()
    }

    private fun isStillLiked(id: String): Boolean {
        if (LocalLikes.hasLike(id)) return true
        if (LocalLikes.heartsOf(id).any(LocalLikes::hasLike)) return true
        if (LocalLikes.sameAs(id).any { it != id && LocalLikes.hasLike(it) }) return true
        val song = Downloads.recordedSong(id)
        if (song != null && com.music.bitchord.data.AlbumAppearances.likedCopy(song) != null) return true
        return false
    }

    private fun scheduleUnlikeDelete(context: Context, id: String, delayMs: Long = UNLIKE_DELETE_DELAY_MS) {
        scheduleGraceJob(scope, pendingUnlikes, id, delayMs) {
            if (!AppSettings.downloadLikedSongs.value) return@scheduleGraceJob
            val group = linkedSetOf(id)
            runCatching { LocalLikes.heartCopiesOf(id) }.getOrNull()?.let(group::addAll)
            DownloadedCopies.foundFor(id)?.let(group::add)
            if (group.any(::isStillLiked)) return@scheduleGraceJob

            val saved = Downloads.saved.value
            val downloadedCandidates = LinkedHashSet<String>()
            for (c in group) if (c in saved) downloadedCandidates += c
            Downloads.localCopyOf(id)?.let { uri ->
                for ((ownerId, ownerUri) in saved) {
                    if (ownerUri == uri && !isStillLiked(ownerId)) downloadedCandidates += ownerId
                }
            }
            val toDelete = Downloads.unsharedDownloads(
                candidates = downloadedCandidates,
                ignoredCollectionId = YtMusicRepository.LIKED_MUSIC,
                collections = Downloads.collections.value,
                saved = saved,
            )
            Downloads.removeFromCollection(YtMusicRepository.LIKED_MUSIC, group + toDelete)
            if (toDelete.isNotEmpty()) {
                val gone = Downloads.deleteAll(context, toDelete)
                Log.d(TAG, "unlike cleanup: deleted ${gone.size} file(s) for $id after ${delayMs / 1000}s (${gone.joinToString()})")
            }
        }
    }

    /**
     * BitChord Audio: pure selector for old unliked downloads to remove. Only targets tracks
     * listed in Liked Music or explicitly unliked; standalone manual downloads are never touched.
     */
    internal fun unlikedDownloadsToPrune(
        likedCollectionIds: Collection<String>,
        saved: Map<String, String>,
        collections: Map<String, SavedCollection>,
        isExplicitlyUnliked: (String) -> Boolean,
        isLiked: (String) -> Boolean,
    ): Pair<Set<String>, Set<String>> {
        val candidates = likedCollectionIds.toMutableSet()
        for (id in saved.keys) if (isExplicitlyUnliked(id)) candidates += id
        val unliked = candidates.filterNot(isLiked).toSet()
        val toDelete = Downloads.unsharedDownloads(unliked, YtMusicRepository.LIKED_MUSIC, collections, saved)
        val toDrop = likedCollectionIds.filterTo(LinkedHashSet()) { it in unliked }
        return toDelete to toDrop
    }

    internal suspend fun pruneUnlikedDownloads(context: Context, reason: String) {
        running.withLock { pruneUnlikedDownloadsLocked(context, reason) }
    }

    private suspend fun pruneUnlikedDownloadsLocked(context: Context, reason: String) {
        if (!AppSettings.downloadLikedSongs.value) return
        val saved = Downloads.saved.value
        if (saved.isEmpty()) return
        if (!LikeBook.leads && LikedMusicCache.likedIds.value.size < 10) return
        val collections = Downloads.collections.value
        val likedIds = collections[YtMusicRepository.LIKED_MUSIC]?.videoIds.orEmpty()
        val localUnlikes = LocalLikes.unlikes()
        val (rawDelete, rawDrop) = unlikedDownloadsToPrune(
            likedCollectionIds = likedIds,
            saved = saved,
            collections = collections,
            isExplicitlyUnliked = { id -> LikedMusicCache.wasUnliked(id) || id in localUnlikes },
            isLiked = ::isStillLiked,
        )
        val waiting = pendingUnlikes.keys
        val toDelete = rawDelete - waiting
        val toDrop = rawDrop - waiting
        if (toDrop.isNotEmpty()) Downloads.removeFromCollection(YtMusicRepository.LIKED_MUSIC, toDrop)
        val gone = if (toDelete.isNotEmpty()) Downloads.deleteAll(context, toDelete) else emptySet()
        if (gone.isNotEmpty() || toDrop.isNotEmpty()) {
            Log.d(TAG, "unliked downloads prune ($reason): deleted ${gone.size}/${toDelete.size} file(s), dropped ${toDrop.size} from Liked Music")
        }
    }

    private suspend fun likedListed(context: Context, existing: SavedCollection?, listing: Listing, approved: Boolean, announce: Boolean) {
        val record = existing ?: SavedCollection(
            id = YtMusicRepository.LIKED_MUSIC,
            title = context.getString(R.string.auto_liked),
            thumbnailUrl = listing.cover,
            playlist = true,
        )
        update(
            context,
            record,
            listing,
            approved = approved || existing == null,
            create = existing == null,
            // The download following each like is answer enough; a
            // notification for every heart would be noise.
            announce = announce,
        )
    }

    /**
     * @param create write the record even though it is not on file, for the
     *   first fill of Liked Music. Otherwise a record that has gone missing was
     *   deleted meanwhile and is left gone.
     * @param announce post a notification saying how many arrived.
     */
    private suspend fun update(
        context: Context,
        record: SavedCollection,
        listing: Listing,
        approved: Boolean,
        create: Boolean = false,
        announce: Boolean = true,
    ) {
        val fresh = newTracks(listing.songs, record)
        val notification = record.id.hashCode()
        if (fresh.isEmpty()) {
            // fork: only a listing read whole answers an ask; a failed read (no songs) used to clear it
            if (listing.complete) notifications(context)?.cancel(notification)
            return
        }
        // Already on the device for some other reason: joins the playlist
        // without being fetched again.
        // BitChord Audio: under another id too — the same recording (song-links, your file,
        // another YouTube release of it) already downloaded is not downloaded a second time.
        val saved = Downloads.saved.value
        // By its name, artist and length too: YouTube Music gives a liked song another id by itself.
        val (onDevice, lacking) = fresh.partition { it.videoId in saved || Downloads.localCopyOf(it.videoId) != null || Downloads.copyOfSameSong(it) != null }
        // BitChord Audio: only songs still to download are asked about: likes linked to YouTube
        // Music at night came in as so many "new songs" with their files already here.
        val ask = lacking.size > ASK_ABOVE && !approved
        val missing = if (ask) emptyList() else lacking
        if (lacking.isEmpty() && listing.complete) notifications(context)?.cancel(notification)
        val isLiked = record.id == YtMusicRepository.LIKED_MUSIC
        if (isLiked) {
            // BitChord Audio: every new id found in Liked Music, and where its like came from.
            for (song in onDevice + missing) {
                val from = likeOrigin(song)
                val how = if (song.videoId in saved) "already downloaded" else if (song in onDevice) "same recording already downloaded" else "to download"
                Log.d(TAG, "liked sync: new in Liked Music ${song.videoId} '${song.title}' · ${song.artist} — ${from?.let { "from ${it.name.lowercase()}" } ?: "liked already"}, $how")
                if (from == LikeHistory.From.YOUTUBE) {
                    LikeHistory.add(LikeHistory.Op.LIKE, song, from, song.videoId)
                }
            }
        }
        val cover = listing.cover ?: record.thumbnailUrl?.takeIf { it.startsWith("http") }
        val fetch = missing.map { song ->
            if (song.thumbnailUrl.isNullOrBlank() && cover != null) song.copy(thumbnailUrl = cover) else song
        }
        val handled = onDevice.mapTo(HashSet()) { it.videoId } + Downloads.downloadNow(context, fetch, record.title)

        // Read again: the listener may have deleted this download meanwhile, and
        // writing the record back would bring it back from the dead.
        if (ask) post(context, notification, askNotification(context, notification, record.id, record.title, lacking.size)) // fork: + record.id
        val current = Downloads.collections.value[record.id] ?: record.takeIf { create } ?: return
        val order = listingToRecord(listing.songs, current, handled)
        Downloads.rememberCollection(
            DownloadTarget(
                id = current.id,
                title = current.title,
                subtitle = current.subtitle,
                thumbnailUrl = current.thumbnailUrl,
                playlist = true,
            ),
            order,
        )
        val arrivedSongs = missing.filter { it.videoId in handled && it.videoId in Downloads.saved.value }
        val arrived = arrivedSongs.size
        Log.d(TAG, "playlist sync: '${record.title}' — ${fresh.size} new, ${onDevice.size} already on the phone, $arrived downloaded")
        // BitChord Audio: an old like only fetched now isn't announced as added to Liked Music.
        val told = if (isLiked) arrivedSongs.filter { likeOrigin(it) != null } else arrivedSongs
        if (announce && told.isNotEmpty() && (!isLiked || AppSettings.likedSyncNotifications.value)) {
            post(context, notification, doneNotification(context, record.title, told, isLiked))
        }
    }

    /**
     * BitChord Audio: where a like newly seen in Liked Music came from — this phone, the Mac,
     * its import — by the history of the last week; else YouTube Music outside the app, if the list
     * of likes has it as such. Null for a like that was already here: new to the downloads only
     * (YouTube lists it again or under another id, or the app itself liked it there at night).
     */
    private fun likeOrigin(song: Song): LikeHistory.From? {
        val since = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        fun plain(x: String) = x.lowercase().filter { it.isLetterOrDigit() }
        val key = plain(song.title)
        // On YouTube Music only by the list of likes: the history had old likes there as well.
        return LikeHistory.recent(since).firstOrNull {
            it.op == LikeHistory.Op.LIKE && it.from != LikeHistory.From.YOUTUBE && key.isNotEmpty() && plain(it.title) == key
        }?.from
            ?: LikeHistory.From.YOUTUBE.takeIf { LikeBook.likedOutside(song.videoId, since) }
    }

    /**
     * Below Android 10 an exported download needs a permission only a window can
     * ask for, and every track would fail for the want of it.
     */
    private fun storageWritable(context: Context): Boolean =
        !AppSettings.exportDownloads.value || !DownloadStore.needsLegacyPermission() ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    // ---- Reading a playlist -------------------------------------------------

    /**
     * @property complete whether this reached the end of the playlist. False
     *   when a request failed; [songs] is then whatever came before it, which is
     *   still worth acting on since a check only ever adds.
     */
    internal class Listing(val songs: List<Song>, val complete: Boolean, val cover: String? = null)

    /**
     * Every track in a playlist, however many pages it runs to.
     *
     * Its own walk rather than [YtMusicRepository.allSongs], which stops at a
     * page limit and turns a failed page into a shorter list without saying so.
     * Every page is read every time: a new track can be anywhere in a playlist,
     * and one added and one removed leave its count unchanged.
     *
     * Only the rows a page lists as its own, so the suggestions YouTube offers
     * to round a playlist out are never taken for part of it.
     */
    internal suspend fun readWholePlaylist(
        first: suspend () -> Result<YtMusicRepository.SongPage>,
        more: suspend (String) -> Result<YtMusicRepository.SongPage>,
    ): Listing {
        val opening = first().getOrNull() ?: return Listing(emptyList(), complete = false)
        val cover = opening.header?.thumbnailUrl
        val songs = LinkedHashMap<String, Song>()
        opening.songs.forEach { songs.putIfAbsent(it.videoId, it) }
        var next = opening.continuation
        while (next != null) {
            delay(PAUSE_MILLIS)
            val page = more(next).getOrNull() ?: return Listing(songs.values.toList(), complete = false, cover)
            val before = songs.size
            page.songs.forEach { songs.putIfAbsent(it.videoId, it) }
            // A page with nothing new is a feed that has looped back on itself
            // with a token still attached, not one with more to give.
            if (songs.size == before) break
            next = page.continuation
        }
        return Listing(songs.values.toList(), complete = true, cover)
    }

    /**
     * What a check looks at, under the id YouTube answers to: a playlist is
     * filed under whichever id it was downloaded from, with or without its `VL`.
     *
     * Null for an album, and for the two kinds of playlist with no YouTube copy
     * to compare against: Spotify's own and those imported to this device.
     */
    internal fun syncableBrowseId(record: SavedCollection): String? {
        val id = record.id
        return when {
            !record.playlist || ':' in id || id.startsWith("MP") -> null
            id.startsWith("VL") -> id
            else -> "VL$id"
        }
    }

    /** The tracks in [listing] that [record] has never named. */
    internal fun newTracks(listing: List<Song>, record: SavedCollection): List<Song> {
        val known = record.videoIds.toHashSet()
        return listing.filter { it.videoId !in known }
    }

    /**
     * [listing] without whatever is still to be dealt with, in the playlist's
     * own order. A track left out stays new, so the next check tries it again.
     */
    internal fun listingToRecord(listing: List<Song>, record: SavedCollection, handled: Set<String>): List<Song> {
        val known = record.videoIds.toHashSet()
        return listing.filter { it.videoId in known || it.videoId in handled }
    }

    // ---- Notifications ------------------------------------------------------

    private fun notifications(context: Context): NotificationManager? =
        context.getSystemService(NotificationManager::class.java)

    private fun post(context: Context, id: Int, notification: Notification) {
        val manager = notifications(context) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.playlist_updates_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
        runCatching { manager.notify(id, notification) }
            .onFailure { Log.w(TAG, "playlist update not posted: ${it.message}") }
    }

    private fun askNotification(context: Context, id: Int, recordId: String, playlist: String, count: Int): Notification {
        val approve = PendingIntent.getBroadcast(
            context,
            id,
            Intent(context, PlaylistSyncApproval::class.java).putExtra(KEY_APPROVED_ID, recordId), // fork: which playlist the tap approves
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return builder(context)
            .setContentTitle(context.getString(R.string.playlist_sync_ask_title, playlist, count))
            .setContentText(context.getString(R.string.playlist_sync_ask_text))
            .setContentIntent(approve)
            .build()
    }

    /**
     * BitChord Audio: one notification naming the songs, and for Liked Music where each like
     * came from (this phone, the Mac, its import, YouTube Music outside the app).
     */
    private fun doneNotification(context: Context, playlist: String, songs: List<Song>, liked: Boolean): Notification {
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val lines = songs.take(12).map { s ->
            val origin = if (liked) " — " + context.getString(originLabel(likeOrigin(s) ?: LikeHistory.From.YOUTUBE)) else ""
            "${s.title} · ${s.artist}$origin"
        }
        val more = (songs.size - lines.size).takeIf { it > 0 }?.let { "\n" + context.getString(R.string.liked_sync_more, it) } ?: ""
        return builder(context)
            .setContentTitle(context.getString(R.string.playlist_sync_done_title, playlist, songs.size))
            .setContentText(lines.joinToString(", "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n") + more))
            .setContentIntent(open)
            .build()
    }

    /** BitChord Audio: likes YouTube Music doesn't take, once each time there is one more. */
    private fun pendingNotification(context: Context, count: Int): Notification = builder(context)
        .setContentTitle(context.getString(R.string.likes_pending_title))
        .setContentText(context.resources.getQuantityString(R.plurals.likes_pending_notice, count, count))
        .setContentIntent(context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE) })
        .build()
    private const val PENDING_NOTICE = 7_314_201

    /** BitChord Audio: the words for where a like came from. */
    fun originLabel(from: LikeHistory.From): Int = when (from) {
        LikeHistory.From.PHONE -> R.string.like_from_phone
        LikeHistory.From.MAC -> R.string.like_from_mac
        LikeHistory.From.MAC_YOUTUBE -> R.string.like_from_mac_youtube
        LikeHistory.From.IMPORT -> R.string.like_from_import
        LikeHistory.From.YOUTUBE -> R.string.like_from_youtube
        LikeHistory.From.UNLIKED_AGAIN -> R.string.like_from_unliked_again
        LikeHistory.From.BACKUP -> R.string.like_from_backup
        LikeHistory.From.OTHER -> R.string.like_from_other
    }

    private fun builder(context: Context) = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification_logo)
        .setAutoCancel(true)
}

/** The scheduled half of [PlaylistSync]; every trigger ends up here. */
class PlaylistSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // Turned off in a run of the app that died before it could cancel this.
        if (!AppSettings.syncDownloadedPlaylists.value && !AppSettings.downloadLikedSongs.value) {
            PlaylistSync.cancel(applicationContext)
            return Result.success()
        }
        PlaylistSync.check(
            applicationContext,
            inputData.getString(PlaylistSync.KEY_APPROVED_ID), // fork: the approved playlist only
            likedOnly = inputData.getBoolean(PlaylistSync.KEY_LIKED_ONLY, false),
            likedWhole = inputData.getBoolean(PlaylistSync.KEY_LIKED_WHOLE, false),
        )
        // Never a retry: an incomplete check is due again when the app next
        // opens, and a playlist that has been deleted online would otherwise
        // have WorkManager retrying it for as long as the setting stays on.
        return Result.success()
    }
}

/** The tap on a "new songs in this playlist" notification. */
class PlaylistSyncApproval : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // fork: an old notification without the id approves nothing; the next check asks again
        val id = intent.getStringExtra(PlaylistSync.KEY_APPROVED_ID) ?: return
        PlaylistSync.checkNow(context, approvedId = id)
    }
}
