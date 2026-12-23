package com.music.bitchord

import com.music.bitchord.data.names.OfficialNames
import com.music.bitchord.data.names.OfficialNames.Entry
import com.music.bitchord.data.names.OfficialNames.Kind
import com.music.bitchord.data.names.OfficialNames.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A title not seen with this artist takes the official name it has with another. */
class OfficialNamesTest {

    private fun entry(original: String, latin: String, source: Source) = Entry(original, latin, source, 0L)

    @Test
    fun anotherArtistsOfficialNameServes() {
        OfficialNames.store("t|歌|a", entry("歌", "Uta", Source.MUSICBRAINZ))
        OfficialNames.store("t|歌|b", entry("歌", "Uta B", Source.VGMDB))
        OfficialNames.store("t|花|a", entry("花", "", Source.AUTO))
        assertEquals("Uta", OfficialNames.get(Kind.TITLE, "歌", "Someone")?.latin)
        assertEquals("Uta B", OfficialNames.get(Kind.TITLE, "歌", "B")?.latin)
        assertNull(OfficialNames.get(Kind.TITLE, "花", "Someone"))
        assertNull(OfficialNames.get(Kind.ALBUM, "歌", "Someone"))
        // Gone, the other artist's takes its place; with none left, nothing.
        OfficialNames.drop("t|歌|a")
        assertEquals("Uta B", OfficialNames.get(Kind.TITLE, "歌", "Someone")?.latin)
        OfficialNames.drop("t|歌|b")
        assertNull(OfficialNames.get(Kind.TITLE, "歌", "Someone"))
    }
}
