package com.music.bitchord.data

import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.NotSame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.util.concurrent.atomic.AtomicInteger

/**
 * BitChord Audio: whether a song is liked, the way the player screen says it —
 * this session's taps, the whole saved Liked Music, your files through the
 * YouTube song they play for, and songs liked only here. The notification,
 * the lock screen and the widget read it too, so their star is the screen's.
 *
 * [toggle] is the player screen's own heart while the app is open (it knows
 * other uploads of a liked song and your own files); without it the caller
 * falls back to a plain YouTube rating.
 */
object LikeLookup {

    @Volatile
    var toggle: ((String) -> Unit)? = null

    fun status(videoId: String): LikeStatus? = statusOf(videoId, null)

    fun status(song: Song): LikeStatus? = statusOf(song.videoId, song)

    private fun statusOf(videoId: String, song: Song?): LikeStatus? {
        val overrides = LikeState.overrides.value
        overrides[videoId]?.let { return it }
        if (LocalLikes.hasLike(videoId)) return LikeStatus.LIKE
        // The same songs, in the same order, a tap on the star acts on.
        var tapped: LikeStatus? = null
        for (heart in LocalLikes.heartsOf(videoId, song)) {
            if (LocalLikes.hasLike(heart)) return LikeStatus.LIKE
            tapped = tapped ?: overrides[heart]
        }
        return tapped
    }

    fun isLiked(videoId: String): Boolean = status(videoId) == LikeStatus.LIKE

    fun isLiked(song: Song): Boolean = status(song) == LikeStatus.LIKE

    private val changeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + JobCost("LikeLookup"))
    private val changeSeq = AtomicInteger(0)

    /** Changes whenever any of what [status] reads changes. Shared so rows don't recompute collection hashes. */
    val changes: StateFlow<Int> = combine(
        listOf<kotlinx.coroutines.flow.Flow<Any?>>(
            LikeState.overrides,
            LocalLikes.liked,
            LocalLikes.links,
            LikedMusicCache.likedIds,
            com.music.bitchord.data.library.LikeBook.version,
            NotSame.version,
        ),
    ) { changeSeq.incrementAndGet() }
        .stateIn(changeScope, SharingStarted.Eagerly, 0)
}
