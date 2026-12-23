package com.music.bitchord

import com.music.bitchord.data.LibraryAlbums
import com.music.bitchord.data.ScreensStore
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.UserPlaylist
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** BitChord Audio: the screens the app opens with, as they were left. */
class ScreensStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val shelf = HomeShelf(
        "おすすめ", listOf(ShelfItem("Título", "Álbum", null, "vid", null, isVideo = true), ShelfItem("B", "", "https://x/y", null, "MPREb_1")),
        subtitle = "s", moreBrowseId = "FE", moreParams = null, layout = ShelfLayout.VIDEO,
    )

    @Test fun `home and the library come back as they were`() {
        val file = folder.root.resolve("s.bin")
        val page = LibraryPage(emptyList(), emptyList(), listOf(shelf))
        val lists = listOf(UserPlaylist("PL1", "Mine", "3 songs", null))
        ScreensStore.save(file, ScreensStore.Screens("me:1", listOf(shelf), page, lists))
        val back = ScreensStore.load(file)!!
        assertEquals("me:1", back.identity)
        assertEquals(listOf(shelf), back.home)
        assertEquals(page.shelves, back.library!!.shelves)
        assertEquals(lists, back.playlists)
    }

    @Test fun `one cut short, or of nobody signed in`() {
        val file = folder.root.resolve("s.bin")
        ScreensStore.save(file, ScreensStore.Screens(null, listOf(shelf), null, emptyList()))
        assertNull(ScreensStore.load(file)!!.library)
        file.writeBytes(file.readBytes().copyOf(20))
        assertNull(ScreensStore.load(file))
        assertNull(ScreensStore.load(folder.root.resolve("none")))
    }

    @Test fun `your albums are kept for the same library, for a day`() {
        val file = folder.root.resolve("m.bin")
        val own = LibraryAlbums.Own(shelf.items[1], "Artist", null, false, "dir:x", longArrayOf(5, -6), intArrayOf(1, 2))
        ScreensStore.saveMine(file, ScreensStore.Mine("k", listOf(own), shelf.items, savedAt = 1_000))
        val back = ScreensStore.loadMine(file, "k", 100, now = 1_050)!!
        assertEquals(own.card, back.albums.single().card)
        assertNull(back.albums.single().official)
        assertArrayEquals(own.files, back.albums.single().files)
        assertArrayEquals(own.titles, back.albums.single().titles)
        assertEquals(shelf.items, back.artists)
        assertNull(ScreensStore.loadMine(file, "k", 100, now = 1_100))
        assertNull(ScreensStore.loadMine(file, "other", 100, now = 1_050))
    }
}
