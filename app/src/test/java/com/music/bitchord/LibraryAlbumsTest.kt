package com.music.bitchord

import com.music.bitchord.data.LibraryAlbums
import com.music.bitchord.data.library.LibraryNames
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.remote.FileName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: the Library tab's albums: those you like enough of, each once. */
class LibraryAlbumsTest {

    private fun card(id: String, title: String, by: String) = ShelfItem(title, by, null, null, id)

    private fun own(title: String, artist: String, files: IntRange, official: Int?, single: Boolean = false, release: String? = null) = LibraryAlbums.Own(
        card = card("own-$title-$artist", title, "\u2601 $artist"), artist = artist, official = official, single = single, release = release,
        files = files.map { it.toLong() }.toLongArray(), titles = files.toList().toIntArray(),
    )

    @Test fun `forty percent of the official list, or of four files or more`() {
        assertTrue(LibraryAlbums.enough(liked = 4, official = 10, have = 4))
        assertFalse(LibraryAlbums.enough(liked = 3, official = 10, have = 3))
        assertTrue(LibraryAlbums.enough(liked = 2, official = null, have = 4))
        assertFalse(LibraryAlbums.enough(liked = 3, official = null, have = 3))
        assertFalse(LibraryAlbums.enough(liked = 0, official = null, have = 9))
    }

    @Test fun `one song in two files is liked once`() {
        val album = LibraryAlbums.Own(card("a", "A", "x"), "x", null, false, null, longArrayOf(1, 2, 3), intArrayOf(7, 7, 8))
        assertEquals(2, album.songs)
        assertEquals(1, album.liked(setOf(1L, 2L)))
    }

    @Test fun `liked and saved albums, most liked first, no singles and nothing twice`() {
        val saved = listOf(card("MPREb_s", "Saved", "Album \u2022 Somebody"), card("MPREb_x", "One Song", "Single \u2022 Somebody"))
        val picked = LibraryAlbums.pick(
            saved = saved,
            own = listOf(
                own("Liked", "Ann", 1..10, 10),
                own("Barely", "Ann", 21..30, 10),
                own("Hit", "Ann", 1..1, 1, single = true),
                own("Saved", "Somebody", 1..10, 10),
                own("Linked", "Bob", 1..10, 10, release = "MPREb_s"),
            ),
            youTube = listOf(
                LibraryAlbums.Liked(card("MPREb_1", "Liked", "Ann"), "Ann", 9, 10, false),
                LibraryAlbums.Liked(card("MPREb_2", "Only There", "Cat"), "Cat", 8, 10, false),
                LibraryAlbums.Liked(card("MPREb_3", "No List", "Cat"), "Cat", 8, null, false),
            ),
            likes = (1L..6L).toSet() + 21L,
            likedOf = { 0 },
        )
        assertEquals(listOf("MPREb_2", "own-Liked-Ann", "MPREb_s"), picked.map { it.browseId })
    }

    @Test fun `a folder's name is no album`() {
        LibraryNames.learnSeries(sequenceOf("webdav:https://ewebdav.pcloud.com/Biblioteca/One%20Piece/Openings/01%20-%20A.mp3"))
        assertTrue(LibraryNames.isRoleAlbum("One Piece OP/END Single", null))
        assertTrue(LibraryNames.isRoleAlbum("One Piece Pel\u00edculas", null))
        assertFalse(LibraryNames.isRoleAlbum("One Piece OP17 Single - Wake up!", null))
        assertTrue(LibraryAlbums.isNoAlbum("Unsorted", 1))
        assertTrue(LibraryAlbums.isNoAlbum("One Piece", 5))
        assertFalse(LibraryAlbums.isNoAlbum("One Piece", 1))
        assertFalse(LibraryAlbums.isNoAlbum("Red", 1))
    }

    @Test fun `a title in quotes is one part of a file's name`() {
        val name = "Feel My Rhythm - Red Velvet - 'The ReVe Festival 2022 - Feel My Rhythm'"
        assertEquals(listOf("Feel My Rhythm", "Red Velvet", "'The ReVe Festival 2022 - Feel My Rhythm'"), FileName.parts(name))
        assertEquals("Red Velvet", LibraryNames.of("Red Velvet/$name.m4a").artist)
        assertEquals(listOf("Hits", "'80s Girl", "Ann"), FileName.parts("Hits - '80s Girl - Ann"))
    }
}
