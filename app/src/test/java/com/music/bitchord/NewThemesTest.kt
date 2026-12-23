package com.music.bitchord

import com.music.bitchord.data.catalog.NewThemes
import com.music.bitchord.data.catalog.NewThemes.Listed
import com.music.bitchord.data.catalog.NewThemes.Season
import com.music.bitchord.data.catalog.SeriesNews
import com.music.bitchord.data.video.AnimeThemes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: which openings and endings are new for a series page, and where they go. */
class NewThemesTest {

    private fun aired(stem: String, slug: String, title: String = "$stem $slug"): AnimeThemes.Aired {
        val number = slug.drop(2).toIntOrNull() ?: 1
        val file = "$stem-$slug.webm"
        return AnimeThemes.Aired(
            AnimeThemes.Theme(stem, slug, title, null, listOf("Someone"), "https://v.animethemes.moe/$file", "", 1080, null),
            slug.startsWith("ED"), number, null, setOf(file), emptyList(), null,
        )
    }

    private fun anime(stem: String, year: Int, vararg slugs: String, format: String = "TV") =
        AnimeThemes.Anime(stem.lowercase(), stem, null, null, year, format, slugs.map { aired(stem, it) })

    private fun listed(show: String?, slot: String, video: String? = null, name: String = slot) =
        Listed(show, slot, slot.startsWith("ED"), setOfNotNull(video), listOf(name))

    private fun find(listed: List<Listed>, vararg animes: AnimeThemes.Anime, seasons: List<Season> = emptyList()) =
        NewThemes.find(listed, animes.toList(), seasons, 2026) { names, t -> t.title in names }

    private fun places(found: List<NewThemes.Found>) = found.map { it.show to it.slot }

    @Test fun onlyWhatComesAfterTheLastOne() {
        val page = listOf(listed("tv", "OP1", "OnePiece-OP1.webm"), listed("tv", "OP3", "OnePiece-OP3v2-NCBD1080.webm"), listed("tv", "ED1", "OnePiece-ED1.webm"))
        // OP2 isn't new: the page was made without it.
        assertEquals(listOf("tv" to "OP4"), places(find(page, anime("OnePiece", 1999, "OP1", "OP2", "OP3", "OP4", "ED1"))))
    }

    @Test fun numberedAsThePageNumbersThem() {
        // The second year of a season the page has as one: its OP1 is the page's OP3.
        val page = listOf(listed("s", "OP2", "First-OP2.webm"), listed("s", "OP3", "Second-OP1.webm"))
        assertEquals(listOf("s" to "OP4"), places(find(page, anime("Second", 2020, "OP1", "OP2"))))
    }

    @Test fun oneThereAlreadyIsNotAddedAgain() {
        val first = listed("s", "OP1", "A-OP1.webm")
        // By its place, whatever it is called; by its title, whatever its number.
        assertTrue(find(listOf(first, listed("s", "OP2", name = "In kanji")), anime("A", 2026, "OP1", "OP2")).isEmpty())
        assertTrue(find(listOf(first, listed("s", "OP7", name = "A OP2")), anime("A", 2026, "OP1", "OP2")).isEmpty())
    }

    @Test fun aSongWithNoVideoIsKnownByItsTitle() {
        val page = listOf(listed(null, "OP1", name = "A OP1"))
        assertEquals(listOf(null to "OP2"), places(find(page, anime("A", 2026, "OP1", "OP2"))))
    }

    @Test fun firstEndingOfARecentSeasonOnly() {
        val page = listOf(listed("s", "OP1", "A-OP1.webm"))
        assertEquals(listOf("s" to "ED1"), places(find(page, anime("A", 2026, "OP1", "ED1"))))
        assertTrue(find(page, anime("A", 2004, "OP1", "ED1")).isEmpty())
    }

    @Test fun aNewSeason() {
        val page = listOf(listed("a", "OP1", "A-OP1.webm"))
        val seasons = listOf(Season("a", listOf("A")), Season("the-second", listOf("ABé!")))
        // One the page lists with no songs yet, by its name.
        find(page, anime("Abe", 2026, "OP1"), seasons = seasons).single().let { assertEquals("the-second", it.show); assertNull(it.season) }
        // One it hasn't got.
        find(page, anime("B_Two", 2026, "OP"), seasons = seasons).single().let { assertEquals("b-two" to "OP1", it.show to it.slot); assertEquals("b_two", it.season?.slug) }
        assertTrue(find(page, anime("B", 2019, "OP1"), seasons = seasons).isEmpty())
        assertTrue(find(page, anime("B", 2026, "OP1", format = "MOVIE"), seasons = seasons).isEmpty())
    }

    @Test fun songsThatSayNoSeasonAreTheFirstOnes() {
        val seasons = listOf(Season("a", listOf("A")), Season("b", listOf("B")))
        // The page's OP1 has another title there: it is still the first season's opening, not a new one.
        assertTrue(find(listOf(listed(null, "OP1", name = "In kanji")), anime("A", 2026, "OP1"), seasons = seasons).isEmpty())
        assertEquals(listOf(null to "ED1"), places(find(listOf(listed(null, "OP1", name = "In kanji")), anime("A", 2026, "ED1"), seasons = seasons)))
    }

    @Test fun labelsOfItsOwnAreLeftAlone() =
        assertTrue(find(listOf(listed("s", "Theme", "A-OP1.webm")), anime("A", 2026, "OP1", "OP2")).isEmpty())

    @Test fun videoNames() {
        NewThemes.videoOf("Bakemonogatari-ED1v3-NCBD1080.webm")!!.let { assertEquals("Bakemonogatari", it.anime); assertTrue(it.ending); assertEquals(1, it.number) }
        assertEquals(1, NewThemes.videoOf("Baccano-OP.webm")!!.number)
        assertNull(NewThemes.videoOf("Something.webm"))
    }

    @Test fun aThemeWithNoSongGoesByTheMacsName() = assertEquals("none:be4d9ef8791e", SeriesNews.recOf("one_piece", "OP28"))

    @Test fun onceAWeek() {
        val hour = 3_600_000L
        val now = 1_000_000 * hour
        assertTrue(SeriesNews.due(now, 0, 0))
        assertFalse(SeriesNews.due(now, now - 167 * hour, now - 167 * hour))
        assertTrue(SeriesNews.due(now, now - 168 * hour, now - 168 * hour))
        // One that couldn't be finished waits a few hours, not a week.
        assertFalse(SeriesNews.due(now, 0, now - hour))
        assertTrue(SeriesNews.due(now, 0, now - 7 * hour))
    }
}
