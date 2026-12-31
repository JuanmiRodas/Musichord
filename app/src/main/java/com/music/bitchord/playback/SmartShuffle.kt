package com.music.bitchord.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.music.bitchord.data.catalog.MusicRules
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.innertube.UploadedTracks
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.byline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * BitChord Audio: smart shuffle — the shuffle button's second press, as on Spotify.
 *
 * While on, the shuffled queue:
 *  - leaves out soundtracks (anime, games, films, series), instrumentals, Yuki Kajiura's
 *    scores (her songs with a singer stay), and a second version of a song already heard;
 *  - never plays the same artist twice running;
 *  - takes in a suggestion every few songs — from your Supermix, radios of what just
 *    played and other songs of artists you like (in "Liked music"), or radios in the
 *    list's style (any other list) — picked to suit the last two songs' language; never
 *    a file you uploaded to YouTube Music ([withoutUploads]);
 *  - learns: a suggestion skipped in its first 30 s doesn't come back (twice for an
 *    artist: that artist rests), and suggestions come less often; one heard to the end
 *    or liked brings them a little closer.
 * Suggestions are marked ("Smart shuffle" as where they play from) and leave the queue
 * when smart shuffle is turned off.
 */
object SmartShuffle {
    private const val TAG = "SmartShuffle"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + com.music.bitchord.data.JobCost("SmartShuffle"))
    private var prefs: android.content.SharedPreferences? = null

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** Shown as where a suggestion plays from. */
    @Volatile var suggestionLabel: String = "Smart shuffle"

    /** Songs between suggestions: 3 (they're welcome) to 8 (they're skipped). */
    private var gap = 4f
    private var sinceSuggestion = 0
    /** The next move is smart shuffle's own skip, not something you picked. */
    @Volatile private var skipping = false
    private const val AHEAD = 6
    private val inserted = LinkedHashSet<String>()
    private val _suggested = MutableStateFlow<Set<String>>(emptySet())
    /** The queue entries put there as suggestions (the queue marks them). */
    val suggested: StateFlow<Set<String>> = _suggested.asStateFlow()
    private fun published() { _suggested.value = inserted.toSet() }
    private val pool = ArrayDeque<Song>()
    private val blocked = HashSet<String>()
    private val restingArtists = HashMap<String, Int>()
    private val heard = HashSet<String>()
    private var refilling: Job? = null

    private var current: MediaItem? = null
    private var currentSince = 0L

    fun init(context: Context) {
        val p = context.getSharedPreferences("smart_shuffle", Context.MODE_PRIVATE)
        prefs = p
        _enabled.value = p.getBoolean("on", false)
        gap = p.getFloat("gap", 4f)
        blocked += p.getStringSet("blocked", emptySet()).orEmpty()
        MusicRules.now()
    }

    private fun save() {
        prefs?.edit()?.putBoolean("on", _enabled.value)?.putFloat("gap", gap)?.putStringSet("blocked", blocked.toSet())?.apply()
    }

    fun setEnabled(player: Player?, on: Boolean) {
        _enabled.value = on
        save()
        if (on) {
            heard.clear()
            sinceSuggestion = (gap - 1).toInt()
            player?.let { refill(it) }
            TrackLog.d(TAG, "smart shuffle on (a suggestion every ~${gap.toInt()} songs)")
        } else {
            player?.let(::removeSuggestions)
            pool.clear()
            TrackLog.d(TAG, "smart shuffle off")
        }
    }

    private fun removeSuggestions(player: Player) {
        for (i in player.mediaItemCount - 1 downTo 0) {
            if (i == player.currentMediaItemIndex) continue
            val item = player.getMediaItemAt(i)
            if (entryOf(item) in inserted) player.removeMediaItem(i)
        }
        inserted.clear()
        published()
    }

    private fun entryOf(item: MediaItem): String = item.queueEntryId ?: item.mediaId

    private fun isSuggestion(item: MediaItem?) = item != null && entryOf(item) in inserted

    // ---- What is left out --------------------------------------------------------------

    private val SOUNDTRACK = Regex(
        "(?i)\\bo\\.?s\\.?t\\.?\\b|soundtrack|sound track|original (motion picture|score|television|game)|\\bscore\\b|" +
            "\\bbgm\\b|game music|music from|bande originale|banda sonora|colonna sonora|" +
            "サウンドトラック|サントラ|オリジナル・?サウンド|劇伴|原声|配乐|オリジナルスコア",
    )
    private val INSTRUMENTAL = Regex(
        "(?i)instrumental|\\binst\\.?\\b|\\(inst\\)|off ?vocal|karaoke|backing track|\\bbgm\\b|" +
            "インスト|オフボーカル|カラオケ|伴奏|純音樂|纯音乐",
    )

    private fun artistsOf(song: Song) = song.byline.split(Regex(",|&|、| feat\\.? | ft\\.? | x | × ", RegexOption.IGNORE_CASE))
        .map { it.trim() }.filter { it.isNotEmpty() }

    fun excluded(song: Song): Boolean {
        val album = song.albumName.orEmpty()
        if (INSTRUMENTAL.containsMatchIn(song.title)) return true
        // Sung: synced lyrics kept for it — a vocal song, even on a soundtrack or by a
        // composer of scores alone (many of theirs are sung), plays.
        if (runCatching { com.music.bitchord.data.lyrics.EditedLyrics.has(song.videoId) }.getOrDefault(false)) return false
        if (SOUNDTRACK.containsMatchIn(album) || SOUNDTRACK.containsMatchIn(song.title)) return true
        // A composer of scores alone (pCloud says who) is a score; with a singer credited it's a song.
        val artists = artistsOf(song)
        if (artists.isNotEmpty() && artists.all(MusicRules.now()::isScoreArtist)) return true
        return false
    }

    private fun versionKey(song: Song): String {
        val base = song.title
            .replace(Regex("\\s*[(\\[（【].*?[)\\]）】]"), "")
            .replace(Regex("(?i)\\s+[-–—~]\\s+.*$"), "")
            .lowercase().filter { it.isLetterOrDigit() }
        return base + "|" + artistsOf(song).firstOrNull().orEmpty().lowercase().filter { it.isLetterOrDigit() }
    }

    private fun artistKey(song: Song) = artistsOf(song).firstOrNull().orEmpty().lowercase().filter { it.isLetterOrDigit() }

    // ---- The queue moving on -------------------------------------------------------------

    /** The player moved to [item]: what smart shuffle does about it. */
    fun onTransition(player: Player, item: MediaItem?, why: Int = Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
        val previous = current
        val heardFor = System.currentTimeMillis() - currentSince
        current = item
        currentSince = System.currentTimeMillis()
        if (!_enabled.value || item == null) return
        // Learning from the last suggestion.
        if (previous != null && isSuggestion(previous)) {
            val prev = previous.toSong()
            if (heardFor < 30_000) {
                blocked += prev.videoId
                val a = artistKey(prev)
                val skips = (restingArtists[a] ?: 0) + 1
                restingArtists[a] = skips
                gap = (gap + 1f).coerceAtMost(8f)
                TrackLog.d(TAG, "suggestion '${prev.title}' skipped; next in ~${gap.toInt()}${if (skips >= 2) ", '${prev.artist}' rests" else ""}")
            } else {
                gap = (gap - 0.5f).coerceAtLeast(3f)
            }
            save()
        }
        val song = item.toSong()
        // Left out: skipped straight on.
        // Played on purpose (picked in the queue or the list) or one of your liked songs:
        // a soundtrack or an instrumental of yours plays — the leave-outs are for the rest.
        val chosen = !skipping && (why == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK || why == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        skipping = false
        val liked = LocalLikes.liked.value.containsKey(song.videoId) ||
            song.playbackSourceId?.let { id -> id in LikedMusicCache.IDS || id == "liked" } == true
        val reason = when {
            isSuggestion(item) -> null
            !chosen && !liked && excluded(song) -> "soundtrack/instrumental"
            !chosen && versionKey(song) in heard -> "another version already heard"
            else -> null
        }
        if (reason != null && player.hasNextMediaItem()) {
            TrackLog.d(TAG, "skipping '${song.title}' ($reason)")
            skipping = true
            scope.launch { player.seekToNextMediaItem() }
            return
        }
        heard += versionKey(song)
        // The same artist next: something else brought forward.
        avoidSameArtistNext(player, song)
        // A suggestion due?
        if (!isSuggestion(item)) sinceSuggestion++ else sinceSuggestion = 0
        sprinkle(player)
        if (pool.size < 3) refill(player)
    }

    /** A star on a suggestion: they come a little sooner. */
    fun onLiked(videoId: String) {
        if (inserted.isEmpty()) return
        gap = (gap - 0.5f).coerceAtLeast(3f)
        save()
    }

    private fun avoidSameArtistNext(player: Player, now: Song) {
        val idx = player.currentMediaItemIndex
        if (idx + 1 >= player.mediaItemCount) return
        val a = artistKey(now)
        if (a.isEmpty() || artistKey(player.getMediaItemAt(idx + 1).toSong()) != a) return
        val swap = (idx + 2 until minOf(player.mediaItemCount, idx + 40)).firstOrNull {
            artistKey(player.getMediaItemAt(it).toSong()) != a
        } ?: return
        player.moveMediaItem(swap, idx + 1)
    }

    private fun scriptOf(s: Song): String {
        val t = s.title + s.artist
        return when {
            t.any { Character.UnicodeScript.of(it.code) in setOf(Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA) } -> "ja"
            t.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HANGUL } -> "ko"
            t.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } -> "zh"
            else -> "latin"
        }
    }

    /** Suggestions kept spread through the songs ahead, one every ~[gap] songs, [AHEAD] of them. */
    private fun sprinkle(player: Player) {
        if (!_enabled.value || pool.isEmpty()) return
        val idx = player.currentMediaItemIndex
        if (idx < 0) return
        val g = gap.toInt().coerceAtLeast(2)
        var ahead = (idx + 1 until player.mediaItemCount).count { isSuggestion(player.getMediaItemAt(it)) }
        val last = (idx + 1 until player.mediaItemCount).lastOrNull { isSuggestion(player.getMediaItemAt(it)) }
        var at = if (last != null) last + 1 + g else idx + 1 + (g - 1 - sinceSuggestion).coerceAtLeast(0)
        var added = 0
        while (ahead < AHEAD && pool.isNotEmpty() && at <= player.mediaItemCount) {
            if (!insertAt(player, at)) break
            ahead++; added++
            at += g + 1
        }
        if (added > 0) TrackLog.d(TAG, "$added suggestions spread through the queue (one every ~$g songs)")
    }

    private fun insertAt(player: Player, at: Int): Boolean {
        val before = runCatching { player.getMediaItemAt(at - 1).toSong() }.getOrNull()
        val after = if (at < player.mediaItemCount) runCatching { player.getMediaItemAt(at).toSong() }.getOrNull() else null
        val mood = before?.let(::scriptOf)
        val near = setOfNotNull(before?.let(::artistKey), after?.let(::artistKey))
        val pick = pool.firstOrNull { scriptOf(it) == mood && artistKey(it) !in near }
            ?: pool.firstOrNull { artistKey(it) !in near }
            ?: return false
        pool.remove(pick)
        val entry = UUID.randomUUID().toString()
        val song = pick.copy(queueEntryId = entry, queueTier = QueueTier.CONTEXT, radioName = suggestionLabel)
        inserted += entry
        published()
        player.addMediaItem(at, song.toMediaItem())
        return true
    }

    // ---- Where suggestions come from -------------------------------------------------------

    private fun ok(s: Song, inList: Set<String>): Boolean {
        if (s.videoId in blocked || s.videoId in inList || excluded(s)) return false
        if ((restingArtists[artistKey(s)] ?: 0) >= 2) return false
        if (LocalLikes.liked.value.containsKey(s.videoId)) return false
        return pool.none { it.videoId == s.videoId }
    }

    /** BitChord Audio: the pause between looking up suggested videos for their song. */
    private const val VIDEO_LOOKUP_PAUSE_MS = 400L

    /** BitChord Audio: a song's names, cleaned of a video's notes, each with its artist. */
    private fun nameKeys(song: Song): List<String> {
        val artist = com.music.bitchord.data.remote.FileName.key(VideoTitles.cleanArtist(artistsOf(song).firstOrNull() ?: song.byline))
        if (artist.isEmpty()) return emptyList()
        return VideoTitles.titleOptions(song.title, song.byline)
            .map { com.music.bitchord.data.remote.FileName.key(it) }
            .filter { it.length >= 2 }
            .map { "$it|$artist" }
    }

    private fun nameKeysOf(songs: Collection<Song>): Set<String> =
        songs.flatMapTo(HashSet()) { runCatching { nameKeys(it) }.getOrDefault(emptyList()) }

    /** BitChord Audio: the song release of the video [s] (YouTube's pairing, or by its cleaned name). */
    private suspend fun songVersionOf(s: Song): Song? {
        val official = runCatching { YtMusicRepository.resolveAudio(s) }.getOrNull()
            ?.takeIf { it.videoId != s.videoId && !it.isVideo }
        val audio = official ?: runCatching { VideoTitles.findRelease(s) }.getOrNull()
        return audio?.takeIf { it.videoId != s.videoId && !it.isVideo }?.copy(isVideoOrigin = true)
    }

    private fun refill(player: Player) {
        if (refilling?.isActive == true) return
        val idx = player.currentMediaItemIndex
        val queue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        val inList = queue.map { it.mediaId }.toHashSet()
        val now = player.currentMediaItem?.toSong()
        val recent = (maxOf(0, idx - 2)..idx).mapNotNull { runCatching { player.getMediaItemAt(it).toSong() }.getOrNull() }
        val liked = now?.playbackSourceId?.let { id -> id in LikedMusicCache.IDS || id == "liked" } == true ||
            now?.playbackSourceId == null && inList.size > 100
        refilling = scope.launch {
            val found = withContext(Dispatchers.IO) {
                val out = ArrayList<Song>()
                OwnLibrary.awaitUploads()
                val uploads = OwnLibrary.uploads.value.mapTo(HashSet()) { it.videoId }
                if (liked) {
                    // Your Supermix: the songs it has that you haven't liked.
                    runCatching {
                        val mix = YtMusicRepository.mixedForYou().getOrNull().orEmpty()
                            .firstOrNull { it.title.contains("supermix", true) } ?: YtMusicRepository.mixedForYou().getOrNull().orEmpty()
                            .firstOrNull { it.browseId?.removePrefix("VL")?.startsWith("RDTMAK") == true }
                        mix?.browseId?.let { b -> YtMusicRepository.browseSongs(if (b.startsWith("VL")) b else "VL$b").getOrNull()?.songs }
                    }.getOrNull().orEmpty().let { withoutUploads(it, uploads) }.shuffled().take(12).let(out::addAll)
                    // Other songs by artists you like.
                    recent.lastOrNull()?.let { s ->
                        runCatching { OwnLibrary.songsBy(artistsOf(s).first()) }.getOrDefault(emptyList())
                            .let { withoutUploads(it, uploads) }.shuffled().take(3).let(out::addAll)
                    }
                }
                // Radios of what just played (in any list: the list's own style).
                for (s in recent.takeLast(2)) {
                    val seed = LocalLikes.youTubeOf(s.videoId) ?: s.videoId.takeIf { LocalLikes.isYouTubeId(it) } ?: continue
                    runCatching { YtMusicRepository.radio(seed).getOrNull().orEmpty() }.getOrDefault(emptyList())
                        .drop(1).take(10).let(out::addAll)
                }
                // BitChord Audio: a video suggested is swapped for its song version up front
                // (a few per refill, they are lookups), and a song you already like under
                // another id — the song for its video, the video for its song — is not
                // suggested at all.
                val likedNames = nameKeysOf(LikedMusicCache.likedSongs.value + LocalLikes.liked.value.values +
                    queue.mapNotNull { runCatching { it.toSong() }.getOrNull() })
                // Every suggestion is checked with YouTube for the song release it pairs with
                // (one at a time, a short pause between — they are requests): a video, flagged
                // or not ("You've Got the Love" came as a plain row), is offered as its song. A
                // title saying "video" with no pairing is looked up by name; with no song
                // release at all it is not offered. This runs while the list's own songs play,
                // before any suggestion reaches the queue.
                var noSong = 0
                val songs = withoutUploads(out, uploads).distinctBy { it.videoId }.mapNotNull { s ->
                    kotlinx.coroutines.delay(VIDEO_LOOKUP_PAUSE_MS)
                    val paired = runCatching { YtMusicRepository.songReleaseOf(s) }.getOrNull()
                    if (paired != null) {
                        TrackLog.d(TAG, "suggestion '${s.title}' (a video) offered as its song '${paired.title}'", about = s.videoId)
                        return@mapNotNull paired.copy(isVideoOrigin = true)
                    }
                    if (!s.isVideo && !com.music.bitchord.data.SongVersions.looksLikeVideo(s)) return@mapNotNull s
                    songVersionOf(s)?.also {
                        TrackLog.d(TAG, "suggestion '${s.title}' (a video) offered as its song '${it.title}'", about = s.videoId)
                    } ?: run { noSong++; null }
                }
                if (noSong > 0) TrackLog.d(TAG, "suggestions: $noSong videos with no song release left out")
                val (known, fresh) = songs.partition { nameKeys(it).any(likedNames::contains) }
                if (known.isNotEmpty()) {
                    TrackLog.d(TAG, "suggestions: ${known.size} left out, already liked as another version " +
                        "(${known.take(3).joinToString { "'" + it.title + "'" }})")
                }
                fresh
            }
            found.shuffled().filter { ok(it, inList) }.distinctBy { it.videoId }.forEach { pool.addLast(it) }
            while (pool.size > 30) pool.removeFirst()
            sprinkle(player)
            TrackLog.d(TAG, "suggestions ready: ${pool.size} (${if (liked) "liked music: Supermix, radios, artists" else "radios in the list's style"})")
        }
    }
}

/**
 * BitChord Audio: [songs] without the files you uploaded to YouTube Music — Juanmi doesn't
 * want them suggested. An upload is told by its type, never by its name: it is in your
 * uploads ([uploads], their ids) or YouTube marked its row as privately owned.
 */
internal fun withoutUploads(songs: List<Song>, uploads: Set<String>): List<Song> =
    songs.filterNot { it.videoId in uploads || UploadedTracks.contains(it.videoId) }
