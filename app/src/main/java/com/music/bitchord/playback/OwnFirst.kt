package com.music.bitchord.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceMap
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * BitChord Audio: a song you have as a file plays from the file — by putting
 * the file in the queue in the song's place, the way [AudioFirst] puts a
 * video's audio release there.
 *
 * Done on the queue rather than inside the stream resolver because the
 * resolver never runs for a large part of what gets played: a download (your
 * offline Liked Music), a track whose bytes are already cached. Swapping the
 * item covers all of them alike, and the player then shows the file as what
 * is playing, with its own quality.
 *
 * Three points, as with [AudioFirst]: the item a play request starts on, the
 * next few items as the queue moves, and — for one that slipped through — a
 * cross-fade to the file just after it became current.
 *
 * Which file, and whether at all, is [OwnFileMatcher.decide]: the one you
 * picked from the player, else the best match if it is lossless or at least
 * 256 kbps. Nothing happens offline (the download is what can play then), in
 * a Listen Together party, or for a song pinned to YouTube.
 */
internal class OwnFirst(
    private val scope: CoroutineScope,
    private val currentPlayer: () -> Player?,
    private val swapCurrent: (MediaItem) -> Boolean,
    /** An upcoming song has been decided: what to read ahead may be another thing now. */
    private val onDecided: () -> Unit = {},
) {
    private val inFlight = HashSet<String>()

    /** BitChord Audio: upcoming songs being decided for the first time → since when; and those decided → when. */
    private val deciding = HashMap<String, Long>()
    private val decided = HashMap<String, Long>()
    /** What was allowed when they were decided (on Wi-Fi or not, for one). */
    private var decidedUnder: Pair<Boolean, Boolean>? = null

    /**
     * Whether [mediaId] may yet be replaced by your file, so nothing should be read ahead for it
     * from YouTube. Not for longer than [DECIDE_MS]: past that, reading ahead is worth more.
     */
    fun isDeciding(mediaId: String): Boolean = deciding[mediaId]?.let { System.currentTimeMillis() - it < DECIDE_MS } == true

    private val enabled: Boolean
        get() = AppSettings.ownFilesAllowedNow &&
            AppSettings.sourcePreference.value != AppSettings.SOURCE_YOUTUBE_FIRST &&
            !ListenTogether.state.value.inParty

    /**
     * BitChord Audio: JioSaavn's strictly matched copy (see [SourceMap]) may
     * stand in for a YouTube song even while JioSaavn is off for live
     * substitution — on any connection, the way a download may use it.
     */
    /** Anything at all to do: online and not in a party (each path checks its own rule). */
    private val anyEnabled: Boolean
        get() = AppSettings.meteredConnection.value != null && !ListenTogether.state.value.inParty

    private val saavnEnabled: Boolean
        get() = AppSettings.sourcePreference.value != AppSettings.SOURCE_YOUTUBE_FIRST &&
            !ListenTogether.state.value.inParty &&
            AppSettings.meteredConnection.value != null &&
            SourceMap.saavnPlayable()

    /** The best copy for [song]: your file when it is the best, else JioSaavn's when better than YouTube's. */
    private suspend fun bestFor(song: Song): Song? {
        val copy = bestForUnchecked(song)?.takeIf { it.videoId !in broken } ?: return null
        // BitChord Audio: a library file that won't answer (moved or renamed on pCloud since
        // it was indexed) isn't put in the song's place — it cost up to 44 s of retries.
        // For a song YouTube blocks here there is nothing else to play: it is waited for.
        val only = com.music.bitchord.data.library.LibraryLinks.isBlocked(song.videoId)
        if (WebDavConfig.isWebDavId(copy.videoId) &&
            !com.music.bitchord.data.sources.SourceResolver.ownFileReachable(copy.videoId, if (only) ONLY_COPY_WAIT_MS else 2_500)
        ) {
            if (!only) broken += copy.videoId
            return null
        }
        return copy
    }

    private suspend fun bestForUnchecked(song: Song): Song? {
        // BitChord Audio: downloaded (the same song: its length checked) — it plays from the
        // phone, before any copy picked for it, your server's or JioSaavn's.
        val songSeconds = song.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
            ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }
        if (song.localUri != null || com.music.bitchord.download.Downloads.playableCopyOf(song.videoId, songSeconds) != null) return null
        // A copy you picked by hand comes first, on any connection: it is
        // your choice, not the own-files rule (which waits for Wi-Fi).
        when (val choice = com.music.bitchord.data.sources.PreferredSource.get(song)) {
            is com.music.bitchord.data.sources.PreferredSource.Chosen ->
                // Unless you said it is another song.
                return if (!com.music.bitchord.data.sources.NotSame.blocked(song.videoId, choice.song.videoId) && AppSettings.meteredConnection.value != null && !ListenTogether.state.value.inParty) {
                    asStandIn(choice.song, song)
                } else {
                    null
                }
            com.music.bitchord.data.sources.PreferredSource.YouTube ->
                if (!YouTubeRefusals.has(song.videoId)) return null else return if (enabled) fileFor(song) else null
            is com.music.bitchord.data.sources.PreferredSource.File ->
                if (!com.music.bitchord.data.sources.NotSame.blocked(song.videoId, choice.id)) {
                    return if (enabled) fileFor(song) else null
                }
            null -> Unit
        }
        if (enabled) fileFor(song)?.let { return it }
        if (!saavnEnabled) return null
        val copy = SourceMap.saavnSongFor(song) ?: return null
        return asStandIn(copy, song)
    }

    /** [copy] in [song]'s place in the queue, sharing its heart. */
    private fun asStandIn(copy: Song, song: Song): Song? {
        if (copy.videoId == song.videoId || com.music.bitchord.data.sources.NotSame.blocked(copy.videoId, song.videoId)) return null
        com.music.bitchord.data.LocalLikes.link(copy, song)
        com.music.bitchord.data.sources.SongOrigins.record(copy, song)
        val rec by lazy(LazyThreadSafetyMode.NONE) {
            runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(song.videoId) }.getOrNull()
        }
        val mappedFile by lazy(LazyThreadSafetyMode.NONE) {
            runCatching { SourceMap.entry(song.videoId)?.file?.let(com.music.bitchord.data.webdav.WebDavRepository::song) }.getOrNull()
        }
        val resolvedAlbum = copy.albumName?.takeIf { it.isNotBlank() }
            ?: song.albumName?.takeIf { it.isNotBlank() }
            ?: rec?.album?.takeIf { it.isNotBlank() }
            ?: mappedFile?.albumName?.takeIf { it.isNotBlank() }
        val resolvedDuration = copy.durationText?.takeIf { it.isNotBlank() }
            ?: song.durationText?.takeIf { it.isNotBlank() }
            ?: rec?.seconds?.takeIf { it > 0 }?.let { Math.round(it).toInt() }?.let { s -> "%d:%02d".format(s / 60, s % 60) }
            ?: mappedFile?.durationText?.takeIf { it.isNotBlank() }
        return copy.copy(
            albumName = resolvedAlbum,
            durationText = resolvedDuration,
            queueTier = song.queueTier,
            queueEntryId = song.queueEntryId,
            radioName = song.radioName,
            playbackSource = song.playbackSource,
            playbackSourceType = song.playbackSourceType,
            playbackSourceId = song.playbackSourceId,
        )
    }

    private fun wants(song: Song): Boolean =
        // A video row too when you picked a copy for it by hand (your file in
        // place of a "MUSIC VIDEO" upload, say): the pick holds.
        (!song.isVideo || com.music.bitchord.data.sources.PreferredSource.get(song).let {
            it is com.music.bitchord.data.sources.PreferredSource.File || it is com.music.bitchord.data.sources.PreferredSource.Chosen
        }) &&
            !WebDavConfig.isWebDavId(song.videoId) &&
            SourceRegistry.parseTrackKey(song.videoId) == null &&
            song.localUri == null &&
            (!OriginalVersion.isPinned(song.videoId) || YouTubeRefusals.has(song.videoId))

    private suspend fun fileFor(song: Song): Song? {
        val seconds = song.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
            ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }
        val refused = YouTubeRefusals.has(song.videoId)
        // BitChord Audio: the Mac's release mapping for this one song (two small shards, fetched
        // only when pCloud has newer ones): which file of yours it is, on whichever release.
        runCatching { com.music.bitchord.data.library.Releases.of(song.videoId) }
        fun decide() = runCatching { OwnFileMatcher.decide(song.title, song.artist, seconds, song.albumName, song.videoId, youTubeRefused = refused) }.getOrNull()
        var verdict = decide()
        // BitChord Audio: a lossy file below JioSaavn's 320 kbps is only chosen
        // once JioSaavn has been asked for the song — the background lookup may
        // not have reached it yet, and a better copy there wins.
        val candidate = (verdict as? OwnFileMatcher.Play)?.file
        if (candidate != null && WebDavConfig.isWebDavId(candidate.videoId) &&
            OwnFileMatcher.qualityRank(candidate, seconds) < SourceMap.SAAVN_KBPS &&
            SourceMap.saavnPlayable()
        ) {
            runCatching { SourceMap.ensureSaavn(song) }
            verdict = decide()
        }
        // BitChord Audio: an artist page that takes this song from YouTube Music does so because the
        // only file of it is lossless: that file isn't put in its place, unless YouTube won't play it.
        (verdict as? OwnFileMatcher.Play)?.file?.let { file ->
            if (!refused && com.music.bitchord.data.sources.PreferredSource.get(song) == null &&
                OwnFileMatcher.qualityRank(file, seconds) >= 9_000 &&
                com.music.bitchord.data.library.ArtistPages.prefersYouTube(song.videoId)
            ) return null
        }
        (verdict as? OwnFileMatcher.Keep)?.unheard?.let {
            com.music.bitchord.data.sources.HeardLinks.ask(song.videoId, song.title, it.videoId)
        }
        return when (val v = verdict) {
            is OwnFileMatcher.Play -> if (v.file.videoId == song.videoId) null else v.file.also {
                com.music.bitchord.data.LocalLikes.link(it, song)
            }.let { file ->
                // BitChord Audio: played from a YouTube album's page (a compilation), your file
                // keeps that album's cover and name — the release you are looking at.
                if (song.playbackSourceId?.startsWith("MPREb") == true && !song.thumbnailUrl.isNullOrBlank()) {
                    file.copy(thumbnailUrl = song.thumbnailUrl, albumName = song.albumName ?: file.albumName)
                } else file
            }.copy(
                queueTier = song.queueTier,
                queueEntryId = song.queueEntryId,
                radioName = song.radioName,
                playbackSource = song.playbackSource,
                playbackSourceType = song.playbackSourceType,
                playbackSourceId = song.playbackSourceId,
            )
            else -> null
        }
    }

    /** The item a play request starts on, as your file. */
    suspend fun resolveStart(items: List<MediaItem>, startIndex: Int): List<MediaItem> {
        if (!anyEnabled) return items
        val item = items.getOrNull(startIndex) ?: return items
        val song = item.toSong()
        if (!wants(song)) return items
        // BitChord Audio: the song is held for this at most two seconds — past that it starts as queued
        // and the copy is cross-faded in once found (see [onBecameCurrent]).
        // Not so for a song YouTube blocks here: it has nothing to start on but the file.
        val file = withContext(Dispatchers.Default) {
            val wait = if (com.music.bitchord.data.library.LibraryLinks.isBlocked(song.videoId)) ONLY_COPY_WAIT_MS else START_WAIT_MS
            kotlinx.coroutines.withTimeoutOrNull(wait) { bestFor(song) }
        } ?: return items
        TrackLog.d(TAG, "own-first: '${song.title}' starts from your file", about = song.videoId)
        return items.toMutableList().also { it[startIndex] = file.toMediaItem().withQueueIdentityOf(it[startIndex]) }
    }

    /** The next few items, replaced by your files while still upcoming. Main thread. */
    fun lookAhead(player: Player) {
        if (!anyEnabled) return
        val count = player.mediaItemCount
        if (count == 0) return
        val current = player.currentMediaItemIndex.coerceAtLeast(0)
        val end = minOf(count - 1, current + LOOK_AHEAD)
        if (end <= current) return
        val rule = enabled to saavnEnabled
        if (rule != decidedUnder) {
            decided.clear()
            decidedUnder = rule
        }
        for (index in current + 1..end) {
            val item = player.getMediaItemAt(index)
            val song = item.toSong()
            if (!wants(song)) continue
            val known = decided[item.mediaId]
            if (known != null && System.currentTimeMillis() - known < DECIDED_MS) continue
            if (!inFlight.add(item.mediaId)) continue
            if (known == null) {
                deciding[item.mediaId] = System.currentTimeMillis()
                scope.launch {
                    kotlinx.coroutines.delay(DECIDE_MS + 100)
                    if (item.mediaId in deciding) onDecided()
                }
            }
            scope.launch {
                try {
                    replaceAhead(item, song)
                } finally {
                    if (decided.size > 500) decided.clear()
                    decided[item.mediaId] = System.currentTimeMillis()
                    if (deciding.remove(item.mediaId) != null) onDecided()
                }
            }
        }
    }

    private suspend fun replaceAhead(item: MediaItem, song: Song) {
        val file = try {
            withContext(Dispatchers.Default) { bestFor(song) }
        } finally {
            inFlight -= item.mediaId
        }
        file ?: return
        val live = currentPlayer() ?: return
        val at = (live.currentMediaItemIndex + 1 until live.mediaItemCount).firstOrNull {
            live.getMediaItemAt(it).mediaId == item.mediaId
        } ?: return
        live.replaceInQueue(at, file.toMediaItem())
        TrackLog.d(TAG, "own-first: queued '${song.title}' replaced by your file", about = song.videoId)
    }

    /** A song that became current from YouTube anyway: cross-faded to your file. Main thread. */
    fun onBecameCurrent(item: MediaItem?) {
        if (!anyEnabled || item == null) return
        val song = item.toSong()
        if (!wants(song) || !inFlight.add(item.mediaId)) return
        claimed[item.mediaId] = System.currentTimeMillis()
        scope.launch {
            val file = try {
                withContext(Dispatchers.Default) { bestFor(song) }
            } finally {
                inFlight -= item.mediaId
            }
            if (file == null) { claimed -= item.mediaId; return@launch }
            val live = currentPlayer() ?: return@launch
            if (live.currentMediaItem?.mediaId != item.mediaId) return@launch
            // Already playing a better copy (JioSaavn's 320 kbps found at play
            // time): not swapped down to the file.
            val playingFrom = com.music.bitchord.data.NerdStats.sourceFor(item.mediaId).orEmpty()
            val fileRank = if (WebDavConfig.isWebDavId(file.videoId)) OwnFileMatcher.qualityRank(file) else SourceMap.SAAVN_KBPS
            if (playingFrom.contains("JioSaavn", ignoreCase = true) && fileRank < 9_000 && fileRank <= SourceMap.SAAVN_KBPS) {
                TrackLog.d(TAG, "own-first: '${song.title}' stays on JioSaavn (better than your $fileRank kbps file)", about = song.videoId)
                claimed -= item.mediaId
                return@launch
            }
            // BitChord Audio: settled as the song starts; found later, it waits for the next play.
            if (live.currentPosition > QualityUpgrade.LATE_SWAP_LIMIT_MS) {
                TrackLog.d(TAG, "own-first: '${song.title}' found ${live.currentPosition / 1000}s in; plays from it next time", about = song.videoId)
                return@launch
            }
            if (swapCurrent(file.toMediaItem())) {
                TrackLog.d(TAG, "own-first: '${song.title}' cross-faded to your file", about = song.videoId)
            }
        }
    }

    companion object {
        private const val TAG = "BitChord"

        /** Copies that wouldn't play this session: not put back in a song's place. */
        val broken: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** Songs own-first is switching (or just switched) to your file: mediaId → when. */
        private val claimed = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** Whether own-first took [mediaId] over in the last minute — no other swap then. */
        fun claimedRecently(mediaId: String): Boolean =
            claimed[mediaId]?.let { System.currentTimeMillis() - it < 60_000L } == true
        private const val LOOK_AHEAD = 3
        /** How long reading ahead waits for a song to be decided. */
        private const val DECIDE_MS = 8_000L
        /** How long "no file of yours for it" holds: every pause and play asked again, for each song ahead. */
        private const val DECIDED_MS = 5 * 60_000L
        private const val START_WAIT_MS = 2_000L
        /** How long your file is waited for when YouTube blocks the song here. */
        const val ONLY_COPY_WAIT_MS = 15_000L
    }
}
