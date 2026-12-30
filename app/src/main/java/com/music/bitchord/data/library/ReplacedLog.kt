package com.music.bitchord.data.library

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * BitChord Audio: what became of the library's files that a better one took the place of, from the
 * lines each device writes (REPLACED_FILES.md). Only rules here: [ReplacedFiles] does the work.
 */
object ReplacedLog {
    /** A replaced file is kept this long, or until the new one was played [PLAYS] times. */
    const val MONTHS = 6L
    const val PLAYS = 5
    const val FOLDER = "removed/"

    /** One line. [op]: replaced, restored or deleted; the last two say of which ([of]). Paths of [f] and [was] are the library's; [backup] is `.bitchord-library`'s. */
    data class Line(
        val id: String, val at: Long, val op: String, val of: String? = null,
        /** The file that plays now. */
        val f: String = "",
        /** Where the old one was. */
        val was: String = "",
        val backup: String = "",
        /** How long the new one is, in seconds. */
        val seconds: Double? = null,
    )

    private fun nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)

    /** Whether [path] is a kept file and nothing else: the only thing that is ever deleted. */
    fun isBackup(path: String): Boolean {
        val p = path.split('/')
        return path.startsWith(FOLDER) && p.size >= 3 && p.none { it.isBlank() || it == "." || it == ".." }
    }

    private fun isSong(path: String): Boolean =
        '/' in path && path.split('/').none { it.isBlank() || it.startsWith(".") }

    /** The old files still kept, the last replaced first. A line that isn't whole is nobody's. */
    fun kept(lines: Collection<Line>): List<Line> {
        val over = lines.filter { it.op == "restored" || it.op == "deleted" }.mapNotNullTo(HashSet()) { it.of }
        return lines.filter { it.op == "replaced" && it.id !in over && it.at > 0 && isBackup(it.backup) && isSong(it.f) && isSong(it.was) }
            .distinctBy { nfc(it.backup) }.sortedByDescending { it.at }
    }

    /** The day after which its plays are the new file's: that day's may be the old one's. */
    fun day(line: Line, zone: ZoneId): LocalDate = Instant.ofEpochMilli(line.at).atZone(zone).toLocalDate()

    /** When it goes, however little the new one is played. */
    fun until(line: Line, zone: ZoneId): LocalDate = day(line, zone).plusMonths(MONTHS)

    fun due(line: Line, plays: Int, today: LocalDate, zone: ZoneId): Boolean = plays >= PLAYS || !today.isBefore(until(line, zone))

    /** How long a file lasts, as heard to its end, against what it should. */
    fun whole(heardMs: Long, saidMs: Long, seconds: Double?): Boolean {
        if (heardMs < 10_000 || heardMs < saidMs - 5_000) return false
        return seconds == null || seconds <= 0 || kotlin.math.abs(heardMs - seconds * 1000) <= 5_000
    }
}
