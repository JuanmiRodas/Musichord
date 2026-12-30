package com.music.bitchord.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which downloads are looked for in the library, and which were settled before. */
class DownloadsToLibraryTest {
    private val saved = mapOf("a" to "content://1", "b" to "content://2", "c" to "file:///3")

    @Test
    fun `the first time, what the copy to Music sent is left as it was decided`() {
        assertEquals(setOf("c"), StarredToLibrary.unseen(saved, null, setOf("content://1", "content://2")::contains))
    }

    @Test
    fun `after that, only what is new, whatever its file`() {
        assertEquals(setOf("c"), StarredToLibrary.unseen(saved, setOf("a", "b")) { false })
        assertTrue(StarredToLibrary.unseen(saved, saved.keys) { false }.isEmpty())
    }

    @Test
    fun `a download made again with another file isn't new`() {
        val again = saved + ("a" to "content://99")
        assertTrue(StarredToLibrary.unseen(again, saved.keys) { false }.isEmpty())
    }

    @Test
    fun `there is one answer at most for each reason`() {
        assertEquals(StarredToLibrary.Say.entries.size, StarredToLibrary.Say.entries.map { it.of }.toSet().size)
    }
}
