package com.music.bitchord

import com.music.bitchord.data.catalog.CatalogStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A catalog file written by two at once is still there, whole, for both of them. */
class CatalogStoreWriteTest {

    @Test
    fun `two writes at once leave the file in place`() {
        val dir = Files.createTempDirectory("catalog").toFile()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val text = "{\"entries\":[" + "1,".repeat(2_000) + "1]}"
            repeat(300) { n ->
                val file = dir.resolve("openings/$n.json")
                val together = CyclicBarrier(2)
                val seen = List(2) {
                    pool.submit<String> {
                        together.await(10, TimeUnit.SECONDS)
                        CatalogStore.replace(file, text)
                        file.readText()
                    }
                }.map { it.get(10, TimeUnit.SECONDS) }
                assertEquals(listOf(text, text), seen)
            }
            assertTrue(dir.resolve("openings").list().orEmpty().none { it.endsWith(".tmp") })
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
