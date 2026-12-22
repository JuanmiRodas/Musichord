package com.music.bitchord

import com.music.bitchord.data.covers.FoundCovers
import com.music.bitchord.data.covers.ReleaseCovers
import com.music.bitchord.data.covers.ReleaseCovers.Pick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseCoversTest {

    @Test
    fun `a release is still known when the catalogue gives it another id`() {
        val before = ReleaseCovers.refs("anime/tales-of", "rel:641e6291f88d", "flying", null, "single", "2000-11-29")
        val after = ReleaseCovers.refs("anime/tales-of", "rel:0123456789ab", "Flying", null, "single", "2000")
        assertTrue(before.intersect(after.toSet()).isNotEmpty())
    }

    @Test
    fun `another release of the name is not the same one`() {
        val single = ReleaseCovers.refs("anime/tales-of", "rel:1", "flying", null, "single", "2000-11-29").toSet()
        for (other in listOf(
            ReleaseCovers.refs("anime/tales-of", "rel:2", "flying", null, "album", "2000"),
            ReleaseCovers.refs("anime/tales-of", "rel:3", "flying", null, "single", "2004"),
            ReleaseCovers.refs("anime/one-piece", "rel:4", "flying", null, "single", "2000"),
        )) assertTrue(single.intersect(other.toSet()).isEmpty())
    }

    @Test
    fun `the later pick wins and a cover taken off stays off`() {
        val picked = mapOf("rel:1" to Pick(10, "release-covers/ab.jpg", "https://x/a.jpg", "flying", setOf("rel:1")))
        val off = mapOf("rel:1" to Pick(20, null, null, "flying", setOf("rel:1")))
        assertNull(ReleaseCovers.later(picked, off).getValue("rel:1").file)
        assertNull(ReleaseCovers.later(off, picked).getValue("rel:1").file)
    }

    @Test
    fun `the cover most files have is the album's`() {
        val files = listOf("1" to "a", "2" to "b", "3" to null, "4" to "b", "5" to null, "6" to null)
        assertEquals("2", FoundCovers.mostCommon(files) { it.second }?.first)
        assertNull(FoundCovers.mostCommon(listOf("1" to null)) { it.second })
    }
}
