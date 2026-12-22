package com.music.bitchord

import com.music.bitchord.data.catalog.SeriesShelf
import com.music.bitchord.ui.screens.SeriesCard
import org.junit.Assert.assertEquals
import org.junit.Test

/** BitChord Audio: the order of the Library's series, and the folder that says whose a liked song is. */
class SeriesShelfTest {

    private fun card(title: String, likes: Int = 0) = SeriesCard("series:anime/$title", title, null, SeriesShelf.letterOf(title), likes)

    @Test
    fun `filed under its first letter, whatever comes before it or on it`() {
        assertEquals(listOf('H', 'O', 'P', 'N', '#', '#'), listOf(".hack", "Ōban Star-Racers", "Pokémon", "Ñu", "91 Days", "名探偵コナン").map(SeriesShelf::letterOf))
    }

    @Test
    fun `all by name, accents and capitals aside, and the most liked first in the row`() {
        val cards = listOf(card("One Piece", 3), card("xxxHOLiC"), card("Ōban Star-Racers"), card("BEASTARS"), card("91 Days"), card("Bleach", 3), card(".hack", 9))
        val shelf = SeriesShelf.arrange(cards, listOf(40, 1, 2, 3, 1, 50, 5))
        assertEquals(listOf("91 Days", "BEASTARS", "Bleach", ".hack", "Ōban Star-Racers", "One Piece", "xxxHOLiC"), shelf.all.map { it.title })
        // As many likes: the one with more songs.
        assertEquals(listOf(".hack", "Bleach", "One Piece", "BEASTARS"), shelf.top.take(4).map { it.title })
    }

    @Test
    fun `a song is of the series of the deepest folder it is in, once however many copies`() {
        val folders = mapOf("Pokémon" to "anime/pokemon", "Pokémon/Games" to "games/pokemon-games", "Anime/K-On!" to "anime/k-on")
        fun of(vararg p: String) = SeriesShelf.seriesOf(p.toList(), folders)
        assertEquals(setOf("anime/pokemon"), of("Poke\u0301mon/Singles/a.m4a", "Pokémon/Openings/01.alias"))
        assertEquals(setOf("games/pokemon-games"), of("Pokémon/Games/x/b.m4a"))
        assertEquals(setOf("anime/k-on", "anime/pokemon"), of("Anime/K-On!/c.mp3", "Pokémon/c.mp3"))
        assertEquals(emptySet<String>(), of("Anime/K-On! Live/d.mp3", "Adele/21/e.m4a", "f.mp3"))
    }
}
