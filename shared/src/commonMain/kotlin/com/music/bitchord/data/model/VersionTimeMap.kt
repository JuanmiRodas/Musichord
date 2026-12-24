package com.music.bitchord.data.model

/**
 * YouTube Music's own word on how a music video and the song it is a video of
 * line up — the `segmentMap` its Song/Video switch reads. Each segment is a
 * stretch the two cuts share: where it starts in the one playing, where it
 * starts in the other, and how long it runs.
 *
 * Nothing is measured to get this. It arrives with the pair itself, so a
 * switch that has one lands on the same moment without fetching or decoding
 * either stream.
 */
class VersionTimeMap(segments: List<Segment>) {

    /** A stretch both cuts share, [durationMs] long in each. */
    data class Segment(val fromStartMs: Long, val toStartMs: Long, val durationMs: Long)

    val segments: List<Segment> = segments.sortedBy { it.fromStartMs }

    init {
        require(this.segments.isNotEmpty()) { "a time map needs at least one segment" }
    }

    /**
     * Where [positionMs] in the playing cut falls in the other one.
     *
     * Inside a shared stretch it is exact. Outside one — a video's spoken
     * intro, a skit between verses — there is no matching moment, so it lands
     * where the music picks up again; past the last stretch, at its end.
     */
    fun map(positionMs: Long): Long {
        for (segment in segments) {
            if (positionMs < segment.fromStartMs) return segment.toStartMs
            val into = positionMs - segment.fromStartMs
            if (into < segment.durationMs) return segment.toStartMs + into
        }
        val last = segments.last()
        return last.toStartMs + last.durationMs
    }

    /**
     * BitChord Audio: where a picture that follows the song should be at [positionMs] — [map] for
     * something that keeps moving. Outside the shared stretches [map] stays on one moment: right for
     * one jump, but a picture held to it was sent back to that moment every few seconds, playing
     * the same bit over and over (a stretch that begins at 2:20 of the song: a loop until then).
     * Here it runs: up to the stretch that comes next, on from the one before (halfway through a
     * gap it goes from one to the other), and past the last one, on to the video's end. What
     * would fall before the video's start is taken from its end, [lengthMs] being its length,
     * so that it arrives in time; with no length known, its start.
     */
    fun follow(positionMs: Long, lengthMs: Long?): Long {
        val before = segments.lastOrNull { it.fromStartMs <= positionMs }
        val next = segments.firstOrNull { it.fromStartMs > positionMs }
        val beforeEnd = before?.let { it.fromStartMs + it.durationMs }
        val by = when {
            before == null -> next!!
            next == null || positionMs < beforeEnd!! -> before
            positionMs < beforeEnd + (next.fromStartMs - beforeEnd) / 2 -> before
            else -> next
        }
        val at = by.toStartMs + (positionMs - by.fromStartMs)
        return when {
            at >= 0L -> at
            lengthMs != null && lengthMs > 0L -> at.mod(lengthMs)
            else -> 0L
        }
    }

    /** Whether [follow] is reading the video's end, on its way round to its start. */
    fun comesRound(positionMs: Long): Boolean = follow(positionMs, null) == 0L && follow(positionMs, Long.MAX_VALUE) != 0L

    /** How much of a song [songMs] long the shared stretches are, 0 to 1. */
    fun coverage(songMs: Long): Float =
        if (songMs <= 0L) 1f else (segments.sumOf { it.durationMs }.toFloat() / songMs).coerceAtMost(1f)

    /** The same pairing read from the other side. */
    fun inverted(): VersionTimeMap =
        VersionTimeMap(segments.map { Segment(it.toStartMs, it.fromStartMs, it.durationMs) })
}

/** The other version of a track, as YouTube Music pairs it, and how the two line up. */
data class VersionPair(val song: Song, val timeMap: VersionTimeMap?)
