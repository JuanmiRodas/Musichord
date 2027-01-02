package com.music.bitchord.download

import android.content.Context
import android.content.SharedPreferences
import androidx.core.net.toUri
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * BitChord Audio: downloads replaced, in the background, by a better copy —
 * your pCloud file, JioSaavn's 320 kbps — when one turns up.
 *
 * Only on an unmetered connection, one song at a time, a few seconds apart.
 * A download is only replaced when the copy found is lossless or at least
 * [MIN_GAIN_KBPS] better than what is saved; the old file is removed once the
 * new one is saved. Each song is looked at once a month at most.
 */
object DownloadUpgrader {

    private const val TAG = "BitChord"
    private const val PREFS = "bitchord_download_upgrades"
    private const val RECHECK_MS = 30L * 24 * 60 * 60 * 1000
    private const val MIN_GAIN_KBPS = 64

    /** BitChord Audio: a download at this or better is kept as it is — nothing is looked for. */
    private const val GOOD_ENOUGH_KBPS = 250
    private const val PAUSE_MS = 4_000L
    private const val SAVE_TIMEOUT_MS = 10L * 60 * 1000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("DownloadUpgrader"))
    private var job: Job? = null
    private var prefs: SharedPreferences? = null

    private val KBPS = Regex("""(\d{2,4})\s*kbps""", RegexOption.IGNORE_CASE)

    fun start(context: Context) {
        val app = context.applicationContext
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        scope.launch {
            // Each time the phone gets on Wi-Fi.
            AppSettings.meteredConnection.collect { metered ->
                if (metered == false && AppSettings.upgradeDownloads.value && job?.isActive != true) {
                    job = scope.launch { pass(app) }
                }
            }
        }
        // BitChord Audio: downloads whose file in Biblioteca changed since (a new cover, new tags).
        scope.launch {
            delay(10 * 60_000L)
            while (isActive) {
                com.music.bitchord.data.NightShift.work("downloads whose library file changed") {
                    runCatching { refreshChanged(app) }.onFailure { TrackLog.w(TAG, "changed library files: ${it.message}") }
                }
                delay(6 * 60 * 60_000L)
            }
        }
    }

    private const val MADE = "made:"
    private const val MOST_A_NIGHT = 150

    private fun millisOf(http: String?): Long? = http?.let { t ->
        runCatching { java.time.ZonedDateTime.parse(t.trim(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            ?: t.trim().toLongOrNull()?.let { if (it < 100_000_000_000L) it * 1000 else it }
    }

    /**
     * BitChord Audio: a file of Biblioteca changed after its download was made (the Mac gave it
     * a new cover or new tags; in an m4a the size may not even change, so its date is what
     * tells): the download is made again from it, on Wi-Fi, at night, at most [MOST_A_NIGHT] a
     * night; the old file goes only once the new one is saved ([fromLibrary]). The date of each
     * library file comes from its last listing (the tags' stamp), nothing is asked for it.
     */
    private suspend fun refreshChanged(context: Context) {
        val songs = runCatching { Downloads.getDownloadedSongs(context) }.getOrDefault(emptyList())
            .filter { LocalLikes.isYouTubeId(it.videoId) }.distinctBy { it.localUri }
        val metas = Downloads.savedMetadataSnapshot()
        val due = ArrayList<Pair<com.music.bitchord.data.model.Song, String>>()
        for (song in songs) {
            val library = com.music.bitchord.data.library.LibraryLinks.libraryFileFor(song.videoId, song) ?: continue
            val url = com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(library) ?: continue
            val changed = millisOf(com.music.bitchord.data.remote.RemoteTagStore.stampOf(url)?.modified) ?: continue
            val made = maxOf(
                prefs?.getLong(MADE + song.videoId, 0L) ?: 0L,
                (metas[song.videoId]?.dateAddedSeconds ?: 0L) * 1000,
            )
            // Unknown when it was made: taken as up to date now (nothing downloaded on a guess).
            if (made <= 0L) { prefs?.edit()?.putLong(MADE + song.videoId, System.currentTimeMillis())?.apply(); continue }
            if (changed > made + 60 * 60_000L) due += song to library
        }
        if (due.isEmpty()) return
        TrackLog.d(TAG, "changed library files: ${due.size} downloads older than their file in Biblioteca; up to $MOST_A_NIGHT made again tonight")
        var done = 0
        for ((song, library) in due.take(MOST_A_NIGHT)) {
            if (!com.music.bitchord.data.NightShift.breathe() || AppSettings.meteredConnection.value != false) break
            if (playing == song.videoId || !upgradingNow.add(song.videoId)) continue
            try {
                if (fromLibrary(context, song, library)) {
                    prefs?.edit()?.putString(LIB + song.videoId, library)?.putLong(MADE + song.videoId, System.currentTimeMillis())?.apply()
                    done++
                }
            } finally {
                upgradingNow -= song.videoId
            }
            delay(PAUSE_MS)
        }
        TrackLog.d(TAG, "changed library files: $done downloads made again from Biblioteca")
    }

    private fun savedKbps(badge: String?): Int? {
        val b = badge.orEmpty()
        if (b.contains("FLAC", true) || b.contains("DOLBY", true)) return Int.MAX_VALUE
        return KBPS.find(b)?.groupValues?.get(1)?.toIntOrNull()
    }

    private suspend fun pass(context: Context) {
        delay(60_000) // after start-up has settled
        com.music.bitchord.data.NightShift.work("better copies of downloads") { upgradeAll(context) }
    }

    private suspend fun upgradeAll(context: Context) {
        if (!scope.isActive || AppSettings.meteredConnection.value != false || !AppSettings.upgradeDownloads.value) return
        val now = System.currentTimeMillis()
        val songs = runCatching { Downloads.getDownloadedSongs(context) }.getOrDefault(emptyList())
            .filter { LocalLikes.isYouTubeId(it.videoId) }
            .filter { (savedKbps(it.downloadFormat) ?: 0) < GOOD_ENOUGH_KBPS }
            .filter { now - (prefs?.getLong(it.videoId, 0L) ?: 0L) > RECHECK_MS }
            // BitChord Audio: not a song with a file in your library: its "better copy" was that
            // same file, already in Music — adopted as it was, then waited on for 10 minutes,
            // one song after another all night, each with a download notification.
            .filter { com.music.bitchord.data.library.LibraryLinks.libraryFileFor(it.videoId, it) == null }
        if (songs.isEmpty()) return
        TrackLog.d(TAG, "download upgrade: checking ${songs.size} downloads for a better copy")
        for (song in songs) {
            if (!com.music.bitchord.data.NightShift.breathe()) return
            if (!scope.isActive || AppSettings.meteredConnection.value != false || !AppSettings.upgradeDownloads.value) return
            if (song.videoId in upgradingNow) continue
            prefs?.edit()?.putLong(song.videoId, now)?.apply()
            if (upgrade(context, song)) delay(PAUSE_MS)
        }
    }

    // ---- BitChord Audio: the download playing now --------------------------------------

    private val upgradingNow: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Old files of upgraded downloads, kept until their song stops playing. */
    private val retired = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Set by the playback service: what is playing, and a cross-fade to the saved file. */
    @Volatile var playing: String? = null
    @Volatile var swapToSaved: ((videoId: String) -> Unit)? = null

    /** BitChord Audio: set by the playback service — queued rows of a song pointed at its new file. */
    @Volatile var refreshQueued: ((videoId: String) -> Unit)? = null

    /**
     * A download that starts playing at less than 256 kbps: it plays as it is,
     * at once, while a better copy is looked for and downloaded beside it.
     * The song is not switched under the music: the new file plays from its
     * next play, and the old one is deleted once the song is over.
     */
    fun onPlaying(context: Context, videoId: String) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (AppSettings.meteredConnection.value != false) return
        if (!LocalLikes.isYouTubeId(videoId)) return
        val (uri, format) = Downloads.savedEntry(videoId) ?: return
        // BitChord Audio: a good file of the wrong song is put right once this play is over.
        com.music.bitchord.data.webdav.LibraryQuality.correctAfterPlaying(context, videoId)
        // BitChord Audio: a FLAC download is made again from the library's file as it is now
        // (Biblioteca no longer keeps FLAC) — you asked for the phone to follow Biblioteca.
        val flac = format?.contains("FLAC", ignoreCase = true) == true || android.net.Uri.decode(uri).endsWith(".flac", ignoreCase = true)
        if (flac) {
            val library = com.music.bitchord.data.library.LibraryLinks.libraryFileFor(videoId)
                ?.takeUnless { android.net.Uri.decode(it).endsWith(".flac", ignoreCase = true) } ?: return
            if (!AppSettings.ownFilesAllowedNow) return
            if (!upgradingNow.add(videoId)) return
            val app = context.applicationContext
            scope.launch {
                try {
                    val song = Downloads.getDownloadedSongs(app).firstOrNull { it.videoId == videoId && it.localUri == uri } ?: return@launch
                    if (fromLibrary(app, song, library)) prefs?.edit()?.putString(LIB + videoId, library)?.apply()
                } finally {
                    upgradingNow -= videoId
                }
            }
            return
        }
        // The rest only with "Improve downloads" on in Settings.
        if (!AppSettings.upgradeDownloads.value) return
        // BitChord Audio: already good enough — no library copy, no better copy looked for.
        if ((savedKbps(format) ?: 0) >= GOOD_ENOUGH_KBPS) return
        // BitChord Audio: a download not made from the song's file in the Mac's library (an old
        // file with its old name, YouTube's or JioSaavn's copy) is made again from it — the new
        // name, the library's quality — the next time the song plays. Once per file.
        val library = com.music.bitchord.data.library.LibraryLinks.libraryFileFor(videoId)
        if (library != null && prefs?.getString(LIB + videoId, null) != library && AppSettings.ownFilesAllowedNow) {
            if (!upgradingNow.add(videoId)) return
            val app = context.applicationContext
            scope.launch {
                try {
                    val song = Downloads.getDownloadedSongs(app).firstOrNull { it.videoId == videoId && it.localUri == uri } ?: return@launch
                    if (fromLibrary(app, song, library)) prefs?.edit()?.putString(LIB + videoId, library)?.apply()
                } finally {
                    upgradingNow -= videoId
                }
            }
            return
        }
        if (library != null) return
        val now = System.currentTimeMillis()
        if (now - (prefs?.getLong(videoId, 0L) ?: 0L) <= RECHECK_MS) return
        if (!upgradingNow.add(videoId)) return
        val app = context.applicationContext
        scope.launch {
            try {
                prefs?.edit()?.putLong(videoId, now)?.apply()
                val song = Downloads.getDownloadedSongs(app).firstOrNull { it.videoId == videoId && it.localUri == uri } ?: return@launch
                upgrade(app, song)
            } finally {
                upgradingNow -= videoId
            }
        }
    }

    /** The song moved on: old files of songs no longer playing go now. */
    fun onTrackChanged(context: Context) {
        val playing = playing
        for ((videoId, oldUri) in retired.entries.toList()) {
            if (videoId == playing) continue
            retired.remove(videoId)
            runCatching { refreshQueued?.invoke(videoId) }
            runCatching { DownloadStore.delete(context, oldUri.toUri()) }
            TrackLog.d(TAG, "download upgrade: removed the old file of $videoId")
        }
    }

    private const val LIB = "lib:"

    @Volatile private var flacRun: Job? = null

    /**
     * BitChord Audio: every FLAC download on the phone made again from its file in Biblioteca as
     * it is now, one after another, without waiting for each to play (you asked for it). Only on
     * Wi-Fi; each FLAC is removed once its new file is saved. Songs with no library file, or
     * whose library file is still FLAC, stay as they are. Started once a run.
     */
    fun replaceFlacs(context: Context) {
        if (flacRun?.isActive == true) return
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val app = context.applicationContext
        flacRun = scope.launch {
            delay(30_000)
            // BitChord Audio: skip scanning thousands of downloaded files on disk when none are FLAC.
            val hasFlac = Downloads.savedMetadataSnapshot().values.any { m ->
                LocalLikes.isYouTubeId(m.videoId) && (
                    m.downloadFormat?.contains("FLAC", ignoreCase = true) == true ||
                        android.net.Uri.decode(m.uri).endsWith(".flac", ignoreCase = true)
                    )
            }
            if (!hasFlac) return@launch
            val all = runCatching { Downloads.getDownloadedSongs(app) }.getOrDefault(emptyList())
            fun isFlac(s: com.music.bitchord.data.model.Song) = s.downloadFormat?.contains("FLAC", ignoreCase = true) == true ||
                android.net.Uri.decode(s.localUri.orEmpty()).endsWith(".flac", ignoreCase = true)
            val flacs = all.filter { LocalLikes.isYouTubeId(it.videoId) && isFlac(it) }.distinctBy { it.localUri }
            if (flacs.isEmpty()) return@launch
            var done = 0
            var stillFlac = 0
            var failed = 0
            val none = ArrayList<String>()
            fun flacPath(id: String) = android.net.Uri.decode(id).endsWith(".flac", ignoreCase = true)
            TrackLog.d(TAG, "FLAC downloads: ${flacs.size} to make again from Biblioteca")
            for (song in flacs) {
                while (isActive && AppSettings.meteredConnection.value != false) delay(60_000)
                // The song links' file; else the same recording found among the library's files
                // (old downloads were made under ids the links don't list).
                val linked = com.music.bitchord.data.library.LibraryLinks.libraryFileFor(song.videoId)
                val matched = if (linked == null || flacPath(linked)) runCatching {
                    val secs = song.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }?.fold(0) { a, p -> a * 60 + p }?.takeIf { it > 0 }
                    com.music.bitchord.data.sources.OwnFileMatcher.matches(song.title, song.artist, secs, song.albumName)
                        .firstOrNull {
                            com.music.bitchord.data.webdav.WebDavConfig.isWebDavId(it.videoId) && !flacPath(it.videoId) &&
                                com.music.bitchord.data.sources.HeardLinks.confirm(song.videoId, song.title, secs, song.albumName, it)
                        }?.videoId
                }.getOrNull() else null
                val library = linked?.takeUnless(::flacPath) ?: matched
                if (library == null) {
                    // BitChord Audio: no file of it in Biblioteca: downloaded again from the usual
                    // sources (never a FLAC now); the FLAC goes only once the new file is saved.
                    if (!upgradingNow.add(song.videoId)) continue
                    try {
                        if (again(app, song)) done++ else if (linked != null) stillFlac++ else none += "${song.title} — ${song.artist}"
                    } finally {
                        upgradingNow -= song.videoId
                    }
                    delay(PAUSE_MS)
                    continue
                }
                // BitChord Audio: the same version only — its length within 3 s of the FLAC's.
                val secsOf = { t: String? -> t?.split(':')?.mapNotNull { it.trim().toIntOrNull() }?.fold(0) { a, p -> a * 60 + p }?.takeIf { it > 0 } }
                val mine = secsOf(song.durationText)
                val theirs = runCatching {
                    secsOf(com.music.bitchord.data.webdav.WebDavRepository.song(library)?.durationText
                        ?: com.music.bitchord.data.library.LibraryLinks.songFor(library)?.durationText)
                }.getOrNull()
                if (mine != null && theirs != null && kotlin.math.abs(mine - theirs) > 3) {
                    // Another version: downloaded again from the usual sources (never a FLAC now).
                    TrackLog.d(TAG, "FLAC download: '${song.title}' is ${mine}s, Biblioteca's file ${theirs}s — another version; downloaded again")
                    if (!upgradingNow.add(song.videoId)) continue
                    try { if (again(app, song)) done++ else failed++ } finally { upgradingNow -= song.videoId }
                    delay(PAUSE_MS)
                    continue
                }
                if (!upgradingNow.add(song.videoId)) continue
                if (linked == null || flacPath(linked)) Downloads.libraryFileOverride[song.videoId] = library
                try {
                    if (fromLibrary(app, song, library)) {
                        prefs?.edit()?.putString(LIB + song.videoId, library)?.apply()
                        done++
                    } else failed++
                } finally {
                    upgradingNow -= song.videoId
                    Downloads.libraryFileOverride.remove(song.videoId)
                }
                delay(PAUSE_MS)
            }
            none.forEach { TrackLog.d(TAG, "FLAC download kept (no file of it in Biblioteca): $it") }
            TrackLog.d(TAG, "FLAC downloads: $done made again from Biblioteca, ${none.size} with no file there, $stillFlac still FLAC there, $failed not saved (all kept)")
        }
    }

    /** BitChord Audio: [videoId]'s download was just made from [library] — nothing to make again; null: not from it, so an older one's mark goes. */
    fun markFromLibrary(videoId: String, library: String?) {
        if (library == null) {
            if (prefs?.contains(LIB + videoId) == true) prefs?.edit()?.remove(LIB + videoId)?.apply()
            return
        }
        prefs?.edit()?.putString(LIB + videoId, library)?.putLong(MADE + videoId, System.currentTimeMillis())?.apply()
    }

    /**
     * BitChord Audio: [song]'s download made again from [library] (its file in Biblioteca, which
     * the source map now gives for it), under the library's name; the old file goes as with an
     * upgrade. True when the new file is in place.
     */
    private suspend fun fromLibrary(context: Context, song: com.music.bitchord.data.model.Song, library: String): Boolean {
        val oldUri = song.localUri ?: return false
        TrackLog.d(TAG, "download from the library: '${song.title}' ${song.downloadFormat ?: "?"} — made again from ${android.net.Uri.decode(library.substringAfterLast('/'))}")
        Downloads.enqueue(context, song.copy(localUri = null, downloadFormat = null))
        val newUri = withTimeoutOrNull(SAVE_TIMEOUT_MS) {
            Downloads.saved.first { (it[song.videoId] ?: oldUri) != oldUri }[song.videoId]
        }
        if (newUri == null || newUri == oldUri) {
            TrackLog.w(TAG, "download from the library: '${song.title}' wasn't saved again; the old download stays")
            return false
        }
        if (playing == song.videoId) {
            // BitChord Audio: not cut in under the music — the new file plays next time.
            retired[song.videoId] = oldUri
        } else {
            runCatching { DownloadStore.delete(context, oldUri.toUri()) }
        }
        TrackLog.d(TAG, "download from the library: '${song.title}' saved; plays from its new file next time")
        return true
    }

    /** BitChord Audio: [song] downloaded anew; its old file, another recording, goes once the new one is saved. */
    internal suspend fun again(context: Context, song: com.music.bitchord.data.model.Song, keepOld: Boolean = false): Boolean {
        val oldUri = song.localUri ?: return false
        Downloads.enqueue(context, song.copy(localUri = null, downloadFormat = null))
        val newUri = withTimeoutOrNull(SAVE_TIMEOUT_MS) {
            Downloads.saved.first { (it[song.videoId] ?: oldUri) != oldUri }[song.videoId]
        }
        if (newUri == null || newUri == oldUri) {
            TrackLog.w(TAG, "download again: '${song.title}' wasn't saved again; the old download stays")
            return false
        }
        if (keepOld) Unit
        else if (playing == song.videoId) retired[song.videoId] = oldUri
        else runCatching { DownloadStore.delete(context, oldUri.toUri()) }
        TrackLog.d(TAG, "download again: '${song.title}' saved anew")
        return true
    }

    /** A better copy of [song] found, saved, and put in place. True when one was. */
    private suspend fun upgrade(context: Context, song: com.music.bitchord.data.model.Song): Boolean {
        val seconds = song.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
            ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }
        val target = TrackMatcher.Target(title = song.title, artist = song.artist, album = song.albumName, durationSec = seconds, songId = song.videoId)
        val found = runCatching { SourceResolver.forDownload(target, videoId = song.videoId) }.getOrNull() ?: return false
        val had = savedKbps(song.downloadFormat) ?: 0
        val better = found.format.isLossless == true || (found.format.kbps ?: 0) >= had + MIN_GAIN_KBPS
        if (!better) return false
        val oldUri = song.localUri ?: return false
        TrackLog.d(TAG, "download upgrade: '${song.title}' ${song.downloadFormat ?: "?"} → ${found.format.summary}")
        Downloads.enqueue(context, song.copy(localUri = null, downloadFormat = null))
        // The new file is saved under the same id.
        val newUri = withTimeoutOrNull(SAVE_TIMEOUT_MS) {
            Downloads.saved.first { (it[song.videoId] ?: oldUri) != oldUri }[song.videoId]
        }
        if (newUri == null || newUri == oldUri) return false
        if (playing == song.videoId) {
            // BitChord Audio: not cut in under the music — the new file plays next time.
            retired[song.videoId] = oldUri
            TrackLog.d(TAG, "download upgrade: '${song.title}' saved; plays from its new file next time")
        } else {
            runCatching { DownloadStore.delete(context, oldUri.toUri()) }
        }
        return true
    }
}
