package com.music.bitchord.data

/**
 * BitChord Audio: this run's log as it is sent: its first part whole, with the header, then only
 * the lines new since the last part that arrived, each part a file of its own. The names sort in
 * order: `21-59-28.log`, `21-59-28.p002.log`, `21-59-28.p003.log`…
 *
 * GitHub and pCloud take a file whole each time, so one growing file sent all of it again every
 * few minutes (27 MB in a day), and a long run's first lines were lost from it.
 */
internal class LogParts(
    private val header: () -> String,
    private val since: (Long) -> Pair<String, Long> = TrackLog::since,
) {
    class Part(val number: Int, val text: String, internal val upTo: Long)

    private var sent = 0L
    private var parts = 0

    /** What hasn't arrived yet, or null when there is nothing new. Asked again, a part that failed has the lines since too. */
    @Synchronized
    fun next(): Part? {
        val (text, upTo) = since(sent)
        if (text.isEmpty()) return null
        return Part(parts + 1, if (parts == 0) header() + text else text, upTo)
    }

    @Synchronized
    fun arrived(part: Part) {
        sent = part.upTo
        parts = part.number
    }

    companion object {
        /** The file part [number] of the run [run] goes to. */
        fun nameOf(run: String, number: Int): String = if (number <= 1) "$run.log" else "$run.p%03d.log".format(java.util.Locale.ROOT, number)
    }
}
