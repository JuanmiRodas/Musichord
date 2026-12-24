package com.music.bitchord

import com.music.bitchord.data.HeapOwners
import com.music.bitchord.data.MemoryWatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.ref.WeakReference

/** BitChord Audio: who holds the memory, on a picture written by the machine running the tests. */
class HeapOwnersTest {

    private object Songs { @JvmField var kept: List<ByteArray>? = null }
    private object Covers { @JvmField var kept: Map<String, Any>? = null; @JvmField var weak: WeakReference<ByteArray>? = null }

    @Test
    fun `each store answers for what it holds`() {
        Songs.kept = List(200) { ByteArray(20_000) }
        Covers.kept = mapOf("a" to listOf(LongArray(500_000)), "b" to Songs.kept!!.first())
        // Held weakly here, by a thread's own memory really.
        val mine = ByteArray(3_000_000)
        Covers.weak = WeakReference(mine)
        val folder = File.createTempFile("owners", "").also { it.delete(); it.mkdirs() }
        val file = File(folder, "m.hprof")
        try {
            val type = Class.forName("com.sun.management.HotSpotDiagnosticMXBean")
            val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getPlatformMXBean", Class::class.java).invoke(null, type)
            type.getMethod("dumpHeap", String::class.java, Boolean::class.javaPrimitiveType).invoke(bean, file.path, true)
            val from = System.nanoTime()
            val owners = HeapOwners.read(file, folder)
            println("owners of ${file.length() / 1_000_000} MB in ${(System.nanoTime() - from) / 1_000_000} ms: " + owners.take(8).joinToString { "${it.name} ${it.bytes / 1024} KB" })
            val by = owners.associateBy { it.name }
            assertTrue(by.getValue("HeapOwnersTest\$Songs.kept").bytes in 3_980_000..4_020_000)
            assertTrue(by.getValue("HeapOwnersTest\$Covers.kept").bytes in 4_000_000..4_030_000)
            assertTrue((by["HeapOwnersTest\$Covers.weak"]?.bytes ?: 0) < 1_000)
            assertTrue(by.getValue("running code").bytes >= mine.size)
            // All there is, once.
            val all = file.inputStream().use(com.music.bitchord.data.HeapCount::read).sumOf { it.bytes }
            assertEquals(all, owners.sumOf { it.bytes })
        } finally {
            folder.deleteRecursively()
            Songs.kept = null; Covers.kept = null
        }
        assertNull(Songs.kept)
    }

    @Test
    fun `regions of a kind go together`() {
        assertEquals("native memory", MemoryWatch.regionOf("[anon:scudo:primary]"))
        assertEquals("Java (main space)", MemoryWatch.regionOf("[anon:dalvik-main space (region space)]"))
        assertEquals("threads' stacks", MemoryWatch.regionOf("[anon:stack_and_tls:1234]"))
        assertEquals("libquickjs.so", MemoryWatch.regionOf("/data/app/x/lib/arm64/libquickjs.so"))
        assertEquals("graphics", MemoryWatch.regionOf("/dev/kgsl-3d0"))
    }
}
