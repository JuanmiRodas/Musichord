package com.music.bitchord.playback

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.model.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A bounded queue snapshot for restoring playback after process death.
 *
 * Queue contents are serialized only when Media3 reports that the playlist
 * changed. The frequently changing index and position are stored separately as
 * primitives, so progress sampling never walks or serializes the song list.
 */
object LastPlayed {

    class Snapshot(val songs: List<Song>, val index: Int, val positionMs: Long)

    private lateinit var prefs: SharedPreferences
    private val json = Json { ignoreUnknownKeys = true }

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        heard = context.getSharedPreferences("bitchord_heard", Context.MODE_PRIVATE)
    }

    // ---- BitChord Audio: what has been heard, and when ---------------------------------
    // The queue snapshot can lag the music by hours (a speaker took over the queue, the app
    // died between writes); restored as it was, it played again the songs heard since —
    // the same queue as that morning. Each song started is noted here (its own small file,
    // which [clear] leaves alone), and a restored queue drops what was heard after it was saved.

    private var heard: SharedPreferences? = null

    private fun noteHeard(id: String) {
        val h = heard ?: return
        val now = System.currentTimeMillis()
        val all = h.all
        val edit = h.edit().putLong(id, now)
        if (all.size > MAX_HEARD) {
            all.entries.sortedBy { (it.value as? Long) ?: 0L }.take(all.size - MAX_HEARD)
                .forEach { edit.remove(it.key) }
        }
        edit.apply()
    }

    /** Ids started after [since] (ms). */
    fun heardSince(since: Long): Set<String> =
        heard?.all?.filter { ((it.value as? Long) ?: 0L) > since }?.keys.orEmpty()

    /** When [id] was last started (0: not noted). */
    fun heardAt(id: String): Long = (heard?.all?.get(id) as? Long) ?: 0L

    /** When the queue snapshot was last written (0: unknown). */
    fun queueSavedAt(): Long = if (this::prefs.isInitialized) prefs.getLong(KEY_QUEUE_AT, 0L) else 0L

    internal fun window(size: Int, index: Int): IntRange {
        if (size <= 0) return IntRange.EMPTY
        val safeIndex = index.coerceIn(0, size - 1)
        val start = (safeIndex - MAX_QUEUE_HISTORY).coerceAtLeast(0)
        return start until (safeIndex + 1 + KEEP_AHEAD).coerceAtMost(size)
    }

    /** Persist at most 25 previous entries, the current one, and 50 upcoming entries. */
    fun saveQueue(songs: List<Song>, index: Int) {
        if (songs.isEmpty()) {
            clear()
            return
        }
        val safeIndex = index.coerceIn(songs.indices)
        val bounds = window(songs.size, safeIndex)
        val stored = StoredQueue(
            tracks = songs.subList(bounds.first, bounds.last + 1).map { StoredTrack.from(it) },
        )
        val encoded = runCatching {
            json.encodeToString(StoredQueue.serializer(), stored)
        }.getOrNull() ?: return
        prefs.edit()
            .putString(KEY_QUEUE, encoded)
            .putInt(KEY_INDEX, safeIndex - bounds.first)
            .putLong(KEY_QUEUE_AT, System.currentTimeMillis())
            .apply()
    }

    /**
     * Atomically replaces the restart snapshot and waits until it reaches disk.
     * Used at an explicit queue boundary, where restoring the queue from before
     * that boundary would be worse than the small cost of a synchronous write.
     */
    fun saveQueueImmediately(songs: List<Song>, index: Int, positionMs: Long) {
        if (songs.isEmpty()) {
            clearImmediately()
            return
        }
        val safeIndex = index.coerceIn(songs.indices)
        val bounds = window(songs.size, safeIndex)
        val stored = StoredQueue(
            tracks = songs.subList(bounds.first, bounds.last + 1).map { StoredTrack.from(it) },
        )
        val encoded = runCatching {
            json.encodeToString(StoredQueue.serializer(), stored)
        }.getOrNull() ?: return
        prefs.edit()
            .putString(KEY_QUEUE, encoded)
            .putInt(KEY_INDEX, safeIndex - bounds.first)
            .putLong(KEY_POSITION, positionMs.coerceAtLeast(0L))
            .putLong(KEY_QUEUE_AT, System.currentTimeMillis())
            .commit()
    }

    /** Update only cheap scalar state; this performs no queue conversion or JSON work. */
    fun savePlaybackState(index: Int, positionMs: Long) {
        if (!prefs.contains(KEY_QUEUE)) return
        prefs.edit()
            .putInt(KEY_INDEX, index.coerceAtLeast(0))
            .putLong(KEY_POSITION, positionMs.coerceAtLeast(0L))
            .apply()
    }

    fun load(): Snapshot? {
        val raw = prefs.getString(KEY_QUEUE, null) ?: return null
        val stored = runCatching { json.decodeFromString<StoredQueue>(raw) }.getOrNull()
            ?: return null
        if (stored.tracks.isEmpty()) return null
        val songs = stored.tracks.map(StoredTrack::toSong)
        val index = if (prefs.contains(KEY_INDEX)) {
            prefs.getInt(KEY_INDEX, 0)
        } else {
            stored.legacyIndex ?: 0
        }
        val positionMs = if (prefs.contains(KEY_POSITION)) {
            prefs.getLong(KEY_POSITION, 0L)
        } else {
            stored.legacyPositionMs ?: 0L
        }
        return Snapshot(
            songs = songs,
            index = index.coerceIn(songs.indices),
            positionMs = positionMs.coerceAtLeast(0L),
        )
    }

    // ---- BitChord Audio: the exact resume point --------------------------------------

    /** What was playing and where, kept apart from the queue snapshots — see [resume]. */
    class Resume(val song: Song, val entryId: String?, val positionMs: Long)

    /** The song now playing: written once per track (a few hundred bytes), synchronously. */
    fun saveResumeSong(song: Song, entryId: String?) {
        if (!this::prefs.isInitialized) return
        noteHeard(song.videoId)
        prefs.edit()
            .putString(KEY_RESUME_SONG, songToJson(song))
            .putString(KEY_RESUME_ENTRY, entryId)
            .putLong(KEY_RESUME_POSITION, 0L)
            .commit()
    }

    /** Where in it: every progress tick, a single long. */
    fun saveResumePosition(mediaId: String?, positionMs: Long) {
        if (!this::prefs.isInitialized || mediaId == null) return
        val saved = prefs.getString(KEY_RESUME_SONG, null) ?: return
        if (!saved.contains("\"" + mediaId.replace("\"", "\\\"") + "\"")) return
        prefs.edit().putLong(KEY_RESUME_POSITION, positionMs.coerceAtLeast(0L)).apply()
    }

    /**
     * The song that was playing when the app went away, and the place in it.
     * The queue snapshots can lag (written on queue edits, refused for a list
     * that changed shape), and a reopened app went back several songs; this is
     * the one record kept exact, and what a restored queue is put back onto.
     */
    fun resume(): Resume? {
        if (!this::prefs.isInitialized) return null
        val song = prefs.getString(KEY_RESUME_SONG, null)?.let(::songFromJson) ?: return null
        return Resume(song, prefs.getString(KEY_RESUME_ENTRY, null), prefs.getLong(KEY_RESUME_POSITION, 0L))
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /** Remove a stale queue before another one is installed. */
    fun clearImmediately() {
        prefs.edit().clear().commit()
    }

    /** BitChord Audio: one song as compact JSON (what a Cast queue entry carries). */
    fun songToJson(song: Song): String = json.encodeToString(StoredTrack.serializer(), StoredTrack.from(song))

    fun songFromJson(text: String): Song? =
        runCatching { json.decodeFromString(StoredTrack.serializer(), text).toSong() }.getOrNull()

    @Serializable
    private data class StoredQueue(
        val tracks: List<StoredTrack>,
        /** Compatibility with queue snapshots written before scalar state was separated. */
        val index: Int? = null,
        /** Compatibility with queue snapshots written before scalar state was separated. */
        val positionMs: Long? = null,
    ) {
        val legacyIndex: Int? get() = index
        val legacyPositionMs: Long? get() = positionMs
    }

    @Serializable
    private data class StoredTrack(
        val id: String,
        val title: String,
        val artist: String,
        val artwork: String? = null,
        val auto: Boolean = false,
        val tier: String? = null,
        val entryId: String? = null,
        val local: String? = null,
        val path: String? = null,
        val duration: String? = null,
        val album: String? = null,
        val explicit: Boolean? = null,
        val video: Boolean = false,
        val radio: String? = null,
        val source: String? = null,
        val sourceType: String? = null,
        val sourceId: String? = null,
    ) {
        fun toSong(): Song {
            val resolvedTier = when (tier) {
                "USER_QUEUE" -> com.music.bitchord.data.model.QueueTier.USER_QUEUE
                "CONTEXT" -> com.music.bitchord.data.model.QueueTier.CONTEXT
                "AUTOPLAY" -> com.music.bitchord.data.model.QueueTier.AUTOPLAY
                else -> if (auto) com.music.bitchord.data.model.QueueTier.AUTOPLAY else com.music.bitchord.data.model.QueueTier.CONTEXT
            }
            return Song(
                videoId = id,
                title = title,
                artist = artist,
                thumbnailUrl = artwork,
                durationText = duration,
                albumName = album,
                isExplicit = explicit,
                isVideo = video,
                queueTier = resolvedTier,
                queueEntryId = entryId,
                radioName = radio,
                playbackSource = source,
                playbackSourceType = sourceType?.let {
                    runCatching { com.music.bitchord.data.model.PlaybackSourceType.valueOf(it) }.getOrNull()
                },
                playbackSourceId = sourceId,
                localUri = local,
                localPath = path,
            )
        }

        companion object {
            fun from(song: Song) = StoredTrack(
                id = song.videoId,
                title = song.title,
                artist = song.artist,
                artwork = song.thumbnailUrl,
                auto = song.fromAutoplay,
                tier = song.queueTier.name,
                entryId = song.queueEntryId,
                local = song.localUri,
                path = song.localPath,
                duration = song.durationText,
                album = song.albumName,
                explicit = song.isExplicit,
                video = song.isVideo,
                radio = song.radioName,
                source = song.playbackSource,
                sourceType = song.playbackSourceType?.name,
                sourceId = song.playbackSourceId,
            )
        }
    }

    private const val KEEP_AHEAD = 50
    private const val PREFS_NAME = "bitchord_last_played"
    private const val KEY_QUEUE = "queue"
    private const val KEY_INDEX = "index"
    private const val KEY_POSITION = "position"
    private const val KEY_RESUME_SONG = "resume_song"
    private const val KEY_RESUME_ENTRY = "resume_entry"
    private const val KEY_RESUME_POSITION = "resume_position"
    private const val KEY_QUEUE_AT = "queue_at"
    private const val MAX_HEARD = 600
}
