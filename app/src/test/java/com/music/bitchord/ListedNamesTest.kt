package com.music.bitchord

import com.music.bitchord.data.catalog.ListedNames
import com.music.bitchord.data.catalog.ListedNames.Names
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** BitChord Audio: an upload in Recents under its song's names instead of its channel's. */
class ListedNamesTest {
    private val names = Names("Heart no Tsubasa (Miyu Version)", "Kaori Nazuka", null, 0)
    private fun row(credit: String) = ShelfItem("Daa! Daa! Daa! OST 29 Heart no Tsubasa", credit, "yt.jpg", "jklW6QUUf4k", null)

    @Test
    fun `an upload gets the song's title and artist and keeps its picture when there is no cover`() {
        val out = ListedNames.named(row("Toon And Anime Productions"), names)
        assertEquals(listOf(names.title, "Kaori Nazuka", "yt.jpg"), listOf(out.title, out.subtitle, out.thumbnailUrl))
        assertEquals("cover.jpg", ListedNames.named(row("ke Anime • 14 K visualizaciones"), Names("T", "Saori Nara", "cover.jpg", 0)).thumbnailUrl)
    }

    @Test
    fun `a row already credited to the artist, or a song the mapping lacks, stays as it is`() {
        for ((credit, n) in listOf("Kaori Nazuka" to names, "Kaori Nazuka • 3 M views" to names, "ke Anime" to Names("", "", null, 0), "ke Anime" to null)) {
            val row = row(credit)
            assertSame(row, ListedNames.named(row, n))
        }
    }

    @Test
    fun `the channel's page is not left as the artist's`() {
        val song = Song(videoId = "jklW6QUUf4k", title = "x", artist = "ke Anime", thumbnailUrl = null, artistId = "UCx")
        val out = ListedNames.named(song, names)
        assertEquals("Kaori Nazuka" to null, out.artist to out.artistId)
    }
}
