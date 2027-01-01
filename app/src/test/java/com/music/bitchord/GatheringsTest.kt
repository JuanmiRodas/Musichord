package com.music.bitchord

import com.music.bitchord.data.library.Gatherings
import com.music.bitchord.data.library.Gatherings.Track
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatheringsTest {

    @After
    fun forget() = Gatherings.set(emptyList())

    @Test
    fun `a game's folder of songs from many albums is no release`() {
        assertTrue(Gatherings.gathers(listOf(
            Track("Boy's Color", "Kishidan", "a"), Track("Golden Best Hitomi Yaida", "Hitomi Yaida", "b"), Track("Shanghai Honey", "ORANGE RANGE", "c"),
        )))
        // The same with its pictures not known, as on a series page.
        assertTrue(Gatherings.gathers(listOf(
            Track("What's Goin' On A.I", "AI"), Track("FAITH", "HYDE"), Track("Kibun Jou Jou", "mihimaru GT"), Track(null, "the Checkers"),
        )))
    }

    @Test
    fun `an artist's loose songs are no release either`() {
        val rarezas = listOf("Dulce locura", "Guapa", "El viaje de Copperpot", "Lo que te conté").mapIndexed { i, album -> Track(album, "La Oreja de Van Gogh", "p$i") }
        assertTrue(Gatherings.gathers(rarezas))
    }

    @Test
    fun `an album is a release, whatever pictures its files carry`() {
        // Each with its single's picture.
        assertFalse(Gatherings.gathers((1..10).map { Track("Mas Guapa", "La Oreja de Van Gogh", "p$it") }))
        // Its discs are one album.
        assertFalse(Gatherings.gathers((1..9).map { Track("Inuyasha Best Album Disc ${it % 3 + 1}", "Artist", "p$it") }))
    }

    @Test
    fun `a compilation whose files carry one picture is a release`() {
        assertFalse(Gatherings.gathers((1..8).map { Track("Album $it", "Singer $it", "same") }))
    }

    @Test
    fun `a compilation its songs are filed under is a release, though each carries its single's picture`() {
        assertFalse(Gatherings.gathers((1..8).map { Track("Digimon Best Hit Parade", "Singer $it", "p$it") }))
    }

    @Test
    fun `a folder whose songs were all given one song's album is no release`() {
        val osu = "Osu Ouendan Tatakae/01 - Osu! Tatakae! Ouendan"
        val songs = listOf("Kishidan", "Hitomi Yaida", "ORANGE RANGE").mapIndexed { i, by -> Track("Boy's Color", by, "p$i") }
        assertFalse(Gatherings.isNamed(osu, "Boy's Color"))
        assertTrue(Gatherings.gathers(songs, named = Gatherings.isNamed(osu, "Boy's Color")))
        assertTrue(Gatherings.isNamed("Digimon/2001 - Best Hit Parade", "Digimon Adventure 02 Best Hit Parade (デジモンアドベンチャー02 ベストヒットパレード)"))
    }

    @Test
    fun `two songs say nothing`() {
        assertFalse(Gatherings.gathers(listOf(Track("A side", "Uno", "a"), Track("Otra cosa", "Dos", "b"))))
    }

    @Test
    fun `its cover is known at any address`() {
        Gatherings.set(listOf(Gatherings.Found("rel:1", "Osu/01", "abc.jpg", "What's Goin' On A.I")))
        assertTrue(Gatherings.isCover("img/abc.jpg"))
        assertTrue(Gatherings.isCover("https://x.test/Biblioteca/.bitchord-library/covers/img/480/abc.jpg#bc-embedded:webdav:https://x.test/a.m4a"))
        assertFalse(Gatherings.isCover("img/abd.jpg"))
        assertFalse(Gatherings.isCover(null))
        // The song it was taken from keeps it.
        assertFalse(Gatherings.isCover("img/abc.jpg", "Osu/01/12 - Believe - AI - What's Goin' On A.I.m4a"))
        assertTrue(Gatherings.isCover("img/abc.jpg", "Osu/01/15 - COUNTDOWN - HYDE - FAITH.m4a"))
        assertTrue(Gatherings.isPage("dir:Osu/01"))
        assertFalse(Gatherings.isPage("MPREb_Osu"))
    }
}
