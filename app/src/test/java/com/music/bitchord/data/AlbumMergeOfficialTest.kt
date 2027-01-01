package com.music.bitchord.data

import com.music.bitchord.data.AlbumAppearances.Album
import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumMergeOfficialTest {

    @Test
    fun coronelPrefersMasGuapaOverRarezas() {
        val rarezas = Album(
            name = "Rarezas",
            browseId = "dir:La Oreja de Van Gogh/2000 - Rarezas",
            source = "pCloud",
            type = "album",
            date = "2000",
        )
        val masGuapa = Album(
            name = "Mas Guapa",
            browseId = "MPREb_sOcDjbkeP6J",
            source = "YouTube Music",
            type = "album",
            date = "2009",
        )
        val merged = AlbumMerge.merge("Coronel", listOf(rarezas, masGuapa))
        assertEquals("MPREb_sOcDjbkeP6J", merged.first().browseId)
        assertEquals("Mas Guapa", merged.first().name)
    }

    @Test
    fun ayumiPrefersMemorialAddressOverRandom() {
        val random = Album(
            name = "Random",
            browseId = "dir:Ayumi Hamasaki (浜崎あゆみ)/1999 - Random",
            source = "pCloud",
            type = "album",
            date = "1999",
        )
        val memorial = Album(
            name = "Memorial address",
            browseId = "MPREb_memorial123",
            source = "YouTube Music",
            type = "album",
            date = "2003",
        )
        val merged = AlbumMerge.merge("ANGEL'S SONG", listOf(random, memorial))
        assertEquals("MPREb_memorial123", merged.first().browseId)
        assertEquals("Memorial address", merged.first().name)
    }

    @Test
    fun officialReleasePrecedesUnverifiedFolder() {
        val folder = Album(
            name = "First Smile",
            browseId = "dir:savage genius/2005 - Forever",
            source = "pCloud",
            type = "album",
            date = "2005",
        )
        val official = Album(
            name = "First Smile Official",
            browseId = "MPREb_firstsmile",
            source = "YouTube Music",
            type = "album",
            date = "2020",
        )
        val merged = AlbumMerge.merge("Forever...", listOf(folder, official))
        assertEquals("MPREb_firstsmile", merged.first().browseId)
    }

    @Test
    fun mergingSameTitleKeepsOfficialBrowseIdAndSource() {
        val local = Album(
            name = "Guapa",
            browseId = "dir:La Oreja de Van Gogh/2006 - Guapa",
            source = "pCloud",
            cover = "https://local/cover.jpg",
            type = "album",
            date = "2006",
        )
        val official = Album(
            name = "Guapa",
            browseId = "MPREb_7Sv2PxMpNgW",
            source = "YouTube Music",
            type = "album",
            date = "2006",
        )
        val merged = AlbumMerge.merge("Dulce Locura", listOf(local, official))
        assertEquals(1, merged.size)
        assertEquals("MPREb_7Sv2PxMpNgW", merged[0].browseId)
        assertEquals("YouTube Music", merged[0].source)
        assertEquals("https://local/cover.jpg", merged[0].cover)
    }

    @Test
    fun singlePrecedesAlbumInSameOfficialYear() {
        val album = Album(
            name = "First Love",
            browseId = "MPREb_album",
            source = "YouTube Music",
            type = "album",
            date = "1999",
        )
        val single = Album(
            name = "First Love",
            browseId = "MPREb_single",
            source = "YouTube Music",
            type = "single",
            date = "1999",
        )
        val merged = AlbumMerge.merge("First Love", listOf(album, single))
        assertEquals(2, merged.size)
        assertEquals("MPREb_single", merged[0].browseId)
        assertEquals("MPREb_album", merged[1].browseId)
    }
}
