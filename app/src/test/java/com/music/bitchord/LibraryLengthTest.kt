package com.music.bitchord

import com.music.bitchord.data.webdav.LibraryIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BitChord Audio: a song's length read straight from how the library keeps it. */
class LibraryLengthTest {
    @Test fun `the length is read without opening the song`() {
        assertEquals("3:45", LibraryIndex.lengthIn("""{"videoId":"webdav:x","title":"A","durationText":"3:45","albumName":"B"}"""))
    }

    @Test fun `a title that talks of lengths is not taken for one`() {
        assertEquals("1:02:03", LibraryIndex.lengthIn("""{"title":"say \"durationText\":\"9:99\"","durationText":"1:02:03"}"""))
        assertNull(LibraryIndex.lengthIn("""{"title":"say \"durationText\":\"9:99\""}"""))
    }

    @Test fun `no length says so`() = assertNull(LibraryIndex.lengthIn("""{"title":"A"}"""))
}
