package com.music.bitchord

import com.music.bitchord.data.library.LibraryNames
import com.music.bitchord.data.webdav.WebDavConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: who a library file is by, from its path. */
class LibraryNamesTest {

    private fun names(path: String) = LibraryNames.of(path).let { listOf(it.title, it.artist, it.album) }

    @Test fun `the artist is never the folder that sorts it`() {
        assertEquals(listOf("Bright Day!", "Tea Band (\u8336)", "Bright Day!"), names("Anime/Club!/Club! - OP01 - Bright Day! - Tea Band (\u8336) - Bright Day! - 2009.mp3"))
        assertEquals(listOf("Bright Day", "Tea Band", "Club"), names("Anime/Club!/Club! - Insert - Bright Day - Tea Band - Club - 2009.mp3"))
        assertEquals(listOf("Until the End... (\u7d42\u308b)", "FOUR", "Ball Endings"), names("Anime/Ball/Endings/02 - Until the End... (\u7d42\u308b) - FOUR - Ball Endings - 1994.m4a"))
        assertEquals(listOf("Future", "ELISE", "future"), names("Anime/ab - a tale/ab - a tale - ED09 - Future - ELISE - future - 2008.m4a"))
        assertEquals(listOf("Magical", "Jane Singer", "Cat_ The Movie"), names("Anime/Cat/Pel\u00edculas/1984 - 01 - Magical - Jane Singer - Cat_ The Movie.m4a"))
        assertEquals(listOf("Bright Day (\u671d - Asa)", "Jane", null), names("Show/Singles/2010 - X/02 - Bright Day (\u671d - Asa) - Jane - 2010.m4a"))
        assertEquals("Jane Singer", LibraryNames.of("Jane Singer/2001 - One/01 - One Thing - Again - Jane Singer - One - 2001.mp3").artist)
        assertNull(LibraryNames.of("Anime/Show/Bright Day.mp3").artist)
    }

    @Test fun `a folder, a number or the album is no artist, whoever the file names is`() {
        val path = "Anime/Ball/Endings/02 - Until the End - FOUR (\u56db) - Ball Endings - 1994.m4a"
        for (a in listOf("Anime", "Ball", "02", "Endings", "Ball Endings", "ED02", "")) assertTrue(a, LibraryNames.isNoArtist(a, path))
        for (a in listOf("FOUR", "\u56db", "FOUR (\u56db)", "Somebody Else")) assertFalse(a, LibraryNames.isNoArtist(a, path))
        // A singer whose folder it is, on an album called the same.
        assertFalse(LibraryNames.isNoArtist("Jane Singer", "Jane Singer/2001 - Jane Singer/01 - One - Jane Singer - Jane Singer - 2001.mp3"))
        assertFalse(LibraryNames.isNoArtist("Jane Singer", "Jane Singer/One.mp3"))
    }

    @Test fun `a like kept under a folder's name gets its file's artist`() {
        fun like(artist: String, id: String) = com.music.bitchord.data.model.Song(videoId = id, title = "Until the End", artist = artist, thumbnailUrl = null)
        val id = "webdav:https://ewebdav.pcloud.com/Biblioteca/Anime/Ball/Endings/02%20-%20Until%20the%20End%20-%20FOUR%20-%20Ball%20Endings%20-%201994.m4a"
        assertEquals("FOUR", LibraryNames.named(like("Anime", id)).artist)
        assertEquals("FOUR", LibraryNames.named(like("Ball Endings", id)).artist)
        assertEquals("Somebody", LibraryNames.named(like("Somebody", id)).artist)
        // Not the library's: nothing to go by.
        assertEquals("Anime", LibraryNames.named(like("Anime", "a-b_c1D2e3F")).artist)
        val song = WebDavConfig.songFor(id.removePrefix("webdav:"))
        assertEquals(listOf("Until the End", "FOUR", "Ball Endings"), listOf(song.title, song.artist, song.albumName))
    }

    @Test fun `one file, however its address is written`() {
        assertEquals(
            WebDavConfig.pathKey("webdav:https://host/Biblioteca/Caf%C3%A9/K-On!%20(a).mp3"),
            WebDavConfig.pathKey("webdav:https://other/Biblioteca/Cafe%CC%81/K-On%21%20%28a%29.mp3"),
        )
        assertEquals("a-b_c1D2e3F", WebDavConfig.pathKey("a-b_c1D2e3F"))
    }
}
