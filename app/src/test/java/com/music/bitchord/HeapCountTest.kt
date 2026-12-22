package com.music.bitchord

import com.music.bitchord.data.HeapCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The count of an HPROF file, on one written by the machine running the tests. */
class HeapCountTest {

    private class Marked(@JvmField val a: Long)

    @Test
    fun countsTheObjectsOfARealPicture() {
        val kept = List(12_345) { Marked(it.toLong()) }
        val big = ByteArray(5_000_000)
        val file = File.createTempFile("count", ".hprof").also { it.delete() }
        try {
            // Not on Android's list of classes, so asked for by name.
            val type = Class.forName("com.sun.management.HotSpotDiagnosticMXBean")
            val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getPlatformMXBean", Class::class.java).invoke(null, type)
            type.getMethod("dumpHeap", String::class.java, Boolean::class.javaPrimitiveType).invoke(bean, file.path, true)
            val totals = file.inputStream().buffered().use(HeapCount::read)
            val mine = totals.single { it.name == Marked::class.java.name }
            assertEquals(kept.size.toLong(), mine.count)
            assertEquals(kept.size * 16L, mine.bytes)
            assertTrue(totals.single { it.name == "big byte[]" }.bytes >= big.size)
            assertTrue(totals.any { it.name == "java.lang.String" })
        } finally {
            file.delete()
        }
    }
}
