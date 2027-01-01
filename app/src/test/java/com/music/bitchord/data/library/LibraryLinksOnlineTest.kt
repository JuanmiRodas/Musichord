package com.music.bitchord.data.library

import com.music.bitchord.data.webdav.WebDavConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: a song the library has only aliases of is known by its real file, in OnlineOnly. */
class LibraryLinksOnlineTest {
    private val online = "OnlineOnly/Yuki Kajiura/2027 - Álbum/01 - Song + more.mp3"

    @Test fun aFileOfOnlineOnlyIsAtTheTopOfPcloud() {
        val id = "webdav:https://ewebdav.pcloud.com/OnlineOnly/Yuki%20Kajiura/2027%20-%20A%CC%81lbum/01%20-%20Song%20%2B%20more.mp3"
        assertEquals(WebDavConfig.pathKey(id), LibraryLinks.fileKey(online, "Biblioteca"))
    }

    @Test fun itsAliasesAndTheOthersAreInTheLibrary() {
        assertEquals("w:Biblioteca/Anime/Openings/01 - x.alias", LibraryLinks.fileKey("Anime/Openings/01 - x.alias", "Biblioteca"))
        assertEquals("w:Biblioteca/a/OnlineOnly/x.mp3", LibraryLinks.fileKey("/a/OnlineOnly/x.mp3", "Biblioteca"))
        assertTrue(LibraryLinks.isOnline("/$online"))
        assertFalse(LibraryLinks.isOnline("OnlineOnly.mp3"))
    }

    @Test fun itsFolderIsTheArtists() {
        assertEquals("Yuki Kajiura", LibraryLinks.folderOf(online))
        assertEquals("ZARD", LibraryLinks.folderOf("ZARD/1993 - x/01.m4a"))
        assertEquals(null, LibraryLinks.folderOf("x.m4a"))
    }
}
