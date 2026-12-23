package com.music.bitchord

import com.music.bitchord.data.LogParts
import com.music.bitchord.data.SharedAnswers
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.library.CloudDocs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogPartsTest {
    @Test
    fun `each part has only the lines the last one that arrived did not`() {
        TrackLog.d("T", "one")
        val log = LogParts({ "header\n" }, TrackLog::since)
        val first = log.next()!!
        assertTrue(first.text.startsWith("header\n") && first.text.contains("one"))
        // It didn't arrive: the same part again, with what came since.
        TrackLog.d("T", "two")
        val again = log.next()!!
        assertEquals(1, again.number)
        assertTrue(again.text.contains("one") && again.text.contains("two"))
        log.arrived(again)
        assertNull(log.next())
        TrackLog.d("T", "three")
        val second = log.next()!!
        assertEquals(2, second.number)
        assertTrue(second.text.contains("three"))
        assertFalse(second.text.contains("two") || second.text.contains("header"))
    }

    @Test
    fun `lines let go of before being sent are told of`() {
        val from = TrackLog.written
        repeat(400) { TrackLog.d("T", "x".repeat(1_999)) }
        val (text, to) = TrackLog.since(from)
        assertEquals(from + 400, to)
        assertTrue(text.startsWith("… "))
        assertEquals(400, text.substringAfter("… ").substringBefore(' ').toInt() + text.lines().count { it.contains("xxx") })
    }

    @Test
    fun `the parts sort in order`() {
        val names = listOf(1, 2, 3, 12, 130).map { LogParts.nameOf("21-59-28", it) }
        assertEquals("21-59-28.log", names[0])
        assertEquals("21-59-28.p002.log", names[1])
        assertEquals(names, names.sorted())
    }

    @Test
    fun `the same question at once is asked once, and one without an answer again`() = runBlocking {
        var asked = 0
        val answers = SharedAnswers<String, List<Int>>(2, 1_000)
        List(5) { async { answers.get("a") { asked++; delay(20); emptyList() } } }.awaitAll()
        assertEquals(1, asked)
        repeat(2) { assertNull(answers.get("b") { asked++; null }) }
        assertEquals(3, asked)
    }

    @Test
    fun `a backup sent less than a day ago waits`() {
        assertTrue(CloudDocs.sentToday("1:2|33|1000", 2_000))
        assertFalse(CloudDocs.sentToday("1:2|33|1000", 1_000 + 24 * 3_600_000L))
        assertFalse(CloudDocs.sentToday("1:2|33", 2_000))
        assertFalse(CloudDocs.sentToday("", 2_000))
    }
}
