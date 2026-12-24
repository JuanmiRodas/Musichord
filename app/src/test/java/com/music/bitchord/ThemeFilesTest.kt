package com.music.bitchord

import com.music.bitchord.data.video.ThemeFiles
import com.music.bitchord.data.video.ThemeFiles.Pace
import com.music.bitchord.data.video.readGrowing
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/** BitChord Audio: AnimeThemes' videos watched while they download, unless they come too slowly. */
class ThemeFilesTest {
    private val mb = 1L shl 20

    @Test fun `the morning of the log is too slow, a usual day is not`() {
        // 65 MB in 267 s, 15 MB in 235 s (24 December) after five seconds.
        assertEquals(Pace.TOO_SLOW, ThemeFiles.pace(5_000, 5 * 65 * mb / 267, 65 * mb))
        assertEquals(Pace.TOO_SLOW, ThemeFiles.pace(5_000, 5 * 15 * mb / 235, 15 * mb))
        // 52 MB in 25 s, 22 MB in 39 s (22 and 23 December), within a second or so.
        assertEquals(Pace.KEEPS_UP, ThemeFiles.pace(1_000, 52 * mb / 25, 52 * mb))
        assertEquals(Pace.KEEPS_UP, ThemeFiles.pace(1_000, 22 * mb / 39, 22 * mb))
    }

    @Test fun `nothing is said at once`() {
        assertEquals(Pace.UNKNOWN, ThemeFiles.pace(300, 200_000, 20 * mb))
        assertEquals(Pace.UNKNOWN, ThemeFiles.pace(2_000, 0, 20 * mb))
        assertEquals(Pace.TOO_SLOW, ThemeFiles.pace(6_000, 0, -1))
    }

    @Test fun `one that trickled behind another is measured from when it is watched`() {
        assertEquals(Pace.KEEPS_UP, ThemeFiles.pace(1_000, 6 * mb, 30 * mb, before = 4 * mb))
        assertEquals(Pace.TOO_SLOW, ThemeFiles.pace(5_000, 5 * mb, 30 * mb, before = 4 * mb))
    }

    @Test fun `a read past what has arrived waits for it, and ends with the file`() {
        val part = File.createTempFile("theme", ".part").apply { deleteOnExit() }
        val file = ThemeFiles.Growing(part, part)
        val all = ByteArray(5_000) { (it % 251).toByte() }
        val writer = thread {
            part.outputStream().use { out ->
                for (at in all.indices step 1_000) {
                    Thread.sleep(60)
                    out.write(all, at, 1_000)
                    file.got += 1_000
                }
            }
            file.ended = true
        }
        val read = ArrayList<Byte>()
        val buffer = ByteArray(700)
        file.open().use { input ->
            while (true) {
                val n = readGrowing(file, input, read.size.toLong(), buffer, 0, buffer.size)
                if (n < 0) break
                for (i in 0 until n) read += buffer[i]
            }
        }
        writer.join()
        assertArrayEquals(all, read.toByteArray())
    }

    @Test fun `a download cut short is an error, not the end of the video`() {
        val part = File.createTempFile("theme", ".part").apply { deleteOnExit() }
        val file = ThemeFiles.Growing(part, part).apply { failed = true }
        file.open().use { input ->
            assertThrows(IOException::class.java) { readGrowing(file, input, 0, ByteArray(10), 0, 10) }
        }
    }
}
