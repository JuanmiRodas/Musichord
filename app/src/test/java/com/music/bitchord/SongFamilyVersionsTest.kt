package com.music.bitchord

import com.music.bitchord.data.SongFamily
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: "Other versions" shows who sang the song first, and karaoke copies last. */
class SongFamilyVersionsTest {
    private fun song(title: String, artist: String, album: String, length: String, plays: Long? = null) =
        Song(videoId = "$title|$artist|$album", title = title, artist = artist, thumbnailUrl = null, durationText = length, albumName = album, plays = plays)

    private val soraya = song("I Should Be so Lucky", "Soraya", "Dolce Vita", "3:20")
    private val copies = listOf(
        song("I Should Be so Lucky (Originally Performed By Kylie Minogue)", "Chart Collective", "Karaoke Kylie Minogue, Vol. 2", "3:32", 90),
        song("I Should Be So Lucky (Originally Performed By Kylie Minogue)", "Paris Music", "Karaoke Hits 1987, Vol. 6", "3:32", 400),
        song("I Should Be So Lucky - Sound-A-Like", "Studio Group", "A Tribute To Kylie Minogue Vol 1", "3:29", 50),
        song("I Should Be So Lucky", "Delusion", "Pop Goddess: A Tribute to Kylie Minogue", "3:30", 3_000),
    )
    private val kylie = song("I Should Be so Lucky", "Kylie Minogue", "Kylie", "3:25", 33_000_000)
    private val stranger = song("I Should Be So Lucky", "Pop Tracks", "80s Throwback", "3:12", 28_000)

    private fun artists(of: Song, pool: List<Song>, vouched: List<String> = emptyList()) =
        SongFamily.performancesAmong(of, pool, emptySet(), vouched).map { it.artist }

    @Test fun `the original comes first, named by its karaoke copies`() {
        val got = artists(soraya, copies + stranger + kylie)
        assertEquals("Kylie Minogue", got.first())
        assertEquals(5, got.size)
        assertFalse("Pop Tracks" in got)
    }

    @Test fun `the original counts though it lasts the same as the cover`() {
        assertEquals("Kylie Minogue", artists(soraya, copies + kylie.copy(durationText = "3:20")).first())
    }

    @Test fun `the studio original before its live take`() {
        val live = song("I Should Be So Lucky (Live)", "Kylie Minogue", "Live in Sydney", "3:40", 99_000_000)
        val got = SongFamily.performancesAmong(soraya, copies + live + kylie, emptySet())
        assertEquals(listOf(kylie), got.filter { it.artist == "Kylie Minogue" })
    }

    @Test fun `real artists by how much they are played, before the copies`() {
        val a = song("I Should Be So Lucky", "Small Band", "One", "3:00", 10)
        val b = song("I Should Be So Lucky", "Big Band", "Two", "3:01", 5_000_000)
        assertEquals(listOf("Kylie Minogue", "Big Band", "Small Band"), artists(soraya, copies + a + b + kylie, listOf("Small Band", "Big Band")).take(3))
    }

    @Test fun `a common title is not one song`() {
        val mine = song("Happy", "Somebody Else", "Mine", "4:00")
        val other = song("Happy", "Pharrell Williams", "GIRL", "3:53", 900_000_000)
        val copy = song("Happy (Originally Performed By Pharrell Williams)", "Karaoke Crew", "Karaoke Hits", "3:55")
        assertEquals(emptyList<String>(), artists(mine, listOf(other, copy)))
        assertEquals(listOf("Pharrell Williams", "Karaoke Crew"), artists(mine, listOf(copy, other), listOf("Pharrell Williams")))
    }

    @Test fun `the artist's own other recordings stay first`() {
        val live = song("I Should Be so Lucky (Live)", "Soraya", "En directo", "3:50", 5)
        assertEquals(listOf("Soraya", "Kylie Minogue"), artists(soraya, copies + kylie + live).take(2))
    }

    @Test fun `whose song a copy says it is`() {
        fun named(title: String, album: String = "X") = SongFamily.originalNamedBy(song(title, "Y", album, "3:00"))
        assertEquals("Kylie Minogue", named("Lucky", "A Tribute To Kylie Minogue Vol 1"))
        assertEquals("Kylie Minogue", named("Lucky (In The Style Of 'Kylie Minogue')"))
        assertEquals("Kylie Minogue", named("Lucky (Made Popular By Kylie Minogue) [Instrumental Version]"))
        assertEquals("Kylie Minogue", named("Lucky (As Made Famous By Kylie Minogue)"))
        assertEquals("AAA", named("恋音と雨空 (原曲歌手:AAA)"))
        assertNull(named("Lucky"))
        assertTrue(SongFamily.tellingTitle("I Should Be So Lucky"))
        assertFalse(SongFamily.tellingTitle("Without You"))
    }
}
