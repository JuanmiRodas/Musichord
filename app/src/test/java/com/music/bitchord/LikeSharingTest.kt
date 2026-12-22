package com.music.bitchord

import com.music.bitchord.data.LikePlaces
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.SongVersions
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.RecordingIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** BitChord Audio: which song a star belongs to, and where a like goes in the list. */
class LikeSharingTest {

    @Before fun setUp() = NotSame.clearForTest()

    private fun song(id: String, title: String = id, artist: String = "Someone", album: String? = null, length: String? = null) =
        Song(videoId = id, title = title, artist = artist, thumbnailUrl = null, albumName = album, durationText = length)

    @Test fun `only YouTube's own ids are YouTube's`() {
        assertTrue(LocalLikes.isYouTubeId("a-b_c1D2e3F"))
        for (id in listOf(
            "bc-01234567-89ab-5cde-8f01-23456789abcd", "01234567-89ab-5cde-8f01-23456789abcd",
            "webdav:https://host/a.mp3", "content://media/1", "", "short",
        )) assertFalse(id, LocalLikes.isYouTubeId(id))
        assertTrue(LibraryLinks.isReference("bc-01234567-89ab-5cde-8f01-23456789abcd"))
        assertTrue(LibraryLinks.isReference("01234567-89ab-5cde-8f01-23456789abcd"))
        assertFalse(LibraryLinks.isReference("a-b_c1D2e3F"))
    }

    @Test fun `a number in the title is another recording, the same one written otherwise is not`() {
        assertTrue(RecordingIdentity.otherNumber("Morning Theme! 2009", "Morning Theme!"))
        assertTrue(RecordingIdentity.otherNumber("Morning Theme", "Morning Theme 2"))
        assertTrue(RecordingIdentity.otherNumber("Morning Theme 2", "Morning Theme 3"))
        assertTrue(RecordingIdentity.otherNumber("Morning Theme! 2009 (\u671d 2009)", "Morning Theme! (\u671d)"))
        assertFalse(RecordingIdentity.otherNumber("Morning Theme 2009", "Morning Theme 2009 (Official)"))
        assertFalse(RecordingIdentity.otherNumber("Morning Theme (2009 Remaster)", "Morning Theme"))
        assertFalse(RecordingIdentity.otherNumber("1999", "1999"))
        // Tied to a title in another script that says nothing of it, or the same number there.
        assertTrue(RecordingIdentity.otherNumber("Morning Theme! 2009", "\u671d\u306e\u6b4c (Series ep. 96-133 OP)"))
        assertFalse(RecordingIdentity.otherNumber("Morning Theme 2", "\u671d\u306e\u6b4c\uff12"))
    }

    @Test fun `a file listed under another release keeps its star, another version doesn't borrow it`() {
        // The same song shown under a compilation: nothing says it is another one.
        assertFalse(RecordingIdentity.conflicts("Bright Day", "Someone", "Bright Day", 240.0, song("x", "Bright Day", album = "Best Collection", length = "4:01")))
        assertTrue(RecordingIdentity.conflicts("Bright Day", "Someone", "Bright Day", 240.0, song("x", "Bright Day (Live)", length = "4:01")))
        assertTrue(RecordingIdentity.conflicts("Bright Day", "Someone", null, 240.0, song("x", "Bright Day (Instrumental)", length = "4:00")))
        assertTrue(RecordingIdentity.conflicts("Bright Day", "Someone", null, 240.0, song("x", "Bright Day", artist = "Another Band", length = "4:00")))
        assertTrue(RecordingIdentity.conflicts("Bright Day", "Someone", null, 240.0, song("x", "Bright Day", length = "5:10")))
        assertTrue(RecordingIdentity.conflicts("Bright Day", "Someone", null, 240.0, song("x", "Bright Day 2009", length = "4:01")))
    }

    @Test fun `hearts found for a page add to the library's and never take them away`() {
        LocalLikes.aliasAll(mapOf("webdav:https://h/one.mp3" to "yyyyyyyyyy1"))
        LocalLikes.aliasFound(mapOf("webdav:https://h/two.mp3" to "yyyyyyyyyy2"))
        assertEquals("yyyyyyyyyy1", LocalLikes.links.value["webdav:https://h/one.mp3"])
        LocalLikes.aliasFound(mapOf("webdav:https://h/three.mp3" to "yyyyyyyyyy3"))
        assertEquals(setOf("yyyyyyyyyy1", "yyyyyyyyyy2", "yyyyyyyyyy3"), LocalLikes.links.value.values.toSet())
        // The library read again: its own replaced, the pages' kept.
        LocalLikes.aliasAll(mapOf("webdav:https://h/four.mp3" to "yyyyyyyyyy4"))
        assertNull(LocalLikes.links.value["webdav:https://h/one.mp3"])
        assertEquals("yyyyyyyyyy2", LocalLikes.links.value["webdav:https://h/two.mp3"])
    }

    // ── Places ─────────────────────────────────────────────────────────────

    private fun among(mine: List<Triple<String, String?, Long>>, list: List<Pair<String, Long>>, datedSince: Long = 100L): String {
        val at = mine.associate { it.first to it.third }
        val places = mine.associate { it.first to it.second }
        val times = list.toMap()
        return LikePlaces.among(
            mine.map { song(it.first) }, list.map { song(it.first) },
            { places[it] }, { at.getValue(it) }, { times.getValue(it) }, datedSince,
        ).joinToString("") { it.videoId }
    }

    private val old = listOf("a" to 0L, "b" to 0L, "c" to 0L)

    @Test fun `a new like stays on top until a newer one, the latest first`() {
        assertEquals("yxabc", among(listOf(Triple("x", "a,b,c", 200L), Triple("y", "a,b,c", 300L)), old))
        assertEquals("nxabc", among(listOf(Triple("x", "a,b,c", 200L)), listOf("n" to 400L) + old))
    }

    @Test fun `the song a like was placed above goes, the like stays where it was`() {
        assertEquals("nxbc", among(listOf(Triple("x", "a,b,c", 200L)), listOf("n" to 400L, "b" to 0L, "c" to 0L)))
        // None of them left: by date, above those from before dates were kept — never at the end.
        assertEquals("nxbc", among(listOf(Triple("x", "z", 200L)), listOf("n" to 400L, "b" to 0L, "c" to 0L)))
        assertEquals("nmxabc", among(listOf(Triple("x", null, 200L)), listOf("n" to 400L, "m" to 300L) + old))
    }

    @Test fun `an undated like goes at the end and none is lost`() {
        assertEquals("abcx", among(listOf(Triple("x", null, 0L)), old))
        assertEquals("xabc", among(listOf(Triple("x", LikePlaces.TOP, 200L)), old))
        assertEquals("b,c", LikePlaces.above(listOf("a", "b", "x", "c").map { song(it) }, 1, "x"))
        assertNull(LikePlaces.above(emptyList(), 0, "x"))
    }

    @Test fun `a video's title without what says it is a video`() {
        assertEquals("Bright Day", SongVersions.songTitle("Bright Day (Official Music Video)"))
        assertEquals("Someone - Bright Day", SongVersions.songTitle("Someone - Bright Day [MV]"))
        assertEquals("Bright Day (Live)", SongVersions.songTitle("Bright Day (Live)"))
    }
}
