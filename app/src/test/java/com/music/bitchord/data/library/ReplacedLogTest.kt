package com.music.bitchord.data.library

import com.music.bitchord.data.library.ReplacedLog.Line
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** What is kept of a replaced file, for how long, and what may be deleted. */
class ReplacedLogTest {
    private val zone = ZoneId.of("Europe/Madrid")
    private val at = LocalDate.of(2026, 12, 30).atTime(16, 33).atZone(zone).toInstant().toEpochMilli()
    private val line = Line("a", at, "replaced", null, "Amaral/1998 - Amaral/07 - x.mp3", "Amaral/1998 - Amaral/07 - x.mp3", "removed/2026-12-30/Amaral/1998 - Amaral/07 - x.mp3", 200.0)

    @Test
    fun `it goes after six months or five plays, whichever comes first`() {
        assertFalse(ReplacedLog.due(line, 4, LocalDate.of(2027, 6, 29), zone))
        assertTrue(ReplacedLog.due(line, 0, LocalDate.of(2027, 6, 30), zone))
        assertTrue(ReplacedLog.due(line, 5, LocalDate.of(2027, 1, 2), zone))
    }

    @Test
    fun `only a file inside removed can ever be deleted`() {
        assertTrue(ReplacedLog.isBackup(line.backup))
        for (p in listOf("Amaral/x.mp3", "removed/", "removed/x.mp3", "removed/2026-12-30/", "removed/2026/../../Amaral/x.mp3", "removed//x.mp3", "/removed/a/x.mp3"))
            assertFalse(p, ReplacedLog.isBackup(p))
    }

    @Test
    fun `one put back or deleted is over, and a line that isn't whole is left alone`() {
        assertEquals(listOf(line), ReplacedLog.kept(listOf(line)))
        assertTrue(ReplacedLog.kept(listOf(line, Line("b", at + 1, "restored", "a"))).isEmpty())
        assertTrue(ReplacedLog.kept(listOf(line, Line("b", at + 1, "deleted", "a"))).isEmpty())
        assertTrue(ReplacedLog.kept(listOf(line.copy(f = ""), line.copy(at = 0), line.copy(backup = "Amaral/x.mp3"), line.copy(was = ".bitchord-library/x.mp3"))).isEmpty())
    }

    @Test
    fun `the same file written down twice is one`() {
        assertEquals(1, ReplacedLog.kept(listOf(line, line.copy(id = "z"))).size)
    }

    @Test
    fun `a new file cut short, empty or of another length doesn't count as playing`() {
        assertTrue(ReplacedLog.whole(199_000, 200_000, 200.0))
        assertTrue(ReplacedLog.whole(199_000, 200_000, null))
        assertFalse(ReplacedLog.whole(120_000, 200_000, null))
        assertFalse(ReplacedLog.whole(0, 0, null))
        assertFalse(ReplacedLog.whole(150_000, 150_000, 200.0))
    }
}
