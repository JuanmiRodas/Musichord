package com.music.bitchord

import com.music.bitchord.data.library.Releases
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.isTechnical
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: an album only the library has opens from its files, and no page shows a server's error. */
class FolderAlbumTest {
    private val id = "dir:Yuki Kajiura/Lives/2026 - Yuki Kajiura LIVE vol.#21 60 Songs"

    @Test
    fun `it is an album, of its folder, by whose folder it is in`() {
        assertTrue(Releases.isFolderAlbum(id))
        assertFalse(Releases.isFolderAlbum("MPREb_1D129vWqXiy"))
        assertEquals(BrowseType.ALBUM, MainViewModel.browseTypeOf(id))
        assertEquals(Triple("Yuki Kajiura/Lives/2026 - Yuki Kajiura LIVE vol.#21 60 Songs", "Yuki Kajiura LIVE vol.#21 60 Songs", "Yuki Kajiura"), Releases.folderParts(id))
        assertEquals("1999", Releases.folderParts("dir:Prince/1982.10.27 - 1999/").second)
    }

    @Test
    fun `a server's words stay in the log and a person's are shown`() {
        assertTrue(isTechnical("Client request(POST https://music.youtube.com/youtubei/v1/browse?prettyPrint=false&hl=es) invalid: 400 . Text: \"{"))
        assertTrue(isTechnical("java.net.SocketTimeoutException: timeout"))
        assertTrue(isTechnical("HTTP 503 from server"))
        assertFalse(isTechnical("No hay canciones aquí"))
        assertFalse(isTechnical("Inicia sesión para ver tu historial"))
    }
}
