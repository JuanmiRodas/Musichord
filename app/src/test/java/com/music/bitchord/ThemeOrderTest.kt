package com.music.bitchord

import com.music.bitchord.data.catalog.SeriesV3.Item
import com.music.bitchord.data.catalog.ThemeOrder
import com.music.bitchord.data.catalog.ThemeOrder.Layout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** How a series lists its openings and endings: together or apart, and in what order. */
class ThemeOrderTest {

    private fun theme(slot: String, show: String?, year: Int?, episodes: String = "") = Item.Track(
        key = "$show $slot", slot = slot, show = show, song = null, title = slot, subtitle = "", cover = null,
        versions = 0, year = year, episode = ThemeOrder.firstEpisode(episodes),
    )

    private fun list(ops: List<Item.Track>, eds: List<Item.Track>, shows: List<String>, separated: Boolean) =
        ThemeOrder.together(ops, eds, shows, separated, { it.uppercase() }, "Openings", "Endings")
            .map { if (it is Item.Heading) "# ${it.text}" else (it as Item.Track).slot }

    private fun layout(vararg perSeason: Int, asked: String? = null) =
        runBlocking { ThemeOrder.layout(Layout.of(asked), perSeason.sum(), perSeason.size) { perSeason.toList() } }

    @Test fun `openings and endings go as they aired`() {
        val ops = listOf(theme("OP1", null, 2006, "1-29"), theme("OP2", null, 2006, "30-48"))
        val eds = listOf(theme("ED1", null, 2006, "1-14"), theme("ED2", null, 2006, "15-29"), theme("ED3", null, 2006, "30-40"), theme("ED4", null, 2006, "41-48"))
        assertEquals(listOf("OP1", "ED1", "ED2", "OP2", "ED3", "ED4"), list(ops, eds, emptyList(), false))
    }

    @Test fun `the opening is first though the ending starts an episode earlier`() {
        assertEquals(listOf("OP1", "ED1"), list(listOf(theme("OP1", "a", 2022, "2-13")), listOf(theme("ED1", "a", 2022, "1")), listOf("a"), false))
    }

    @Test fun `without episodes they are spread evenly`() {
        val ops = listOf(theme("OP1", null, 2020), theme("OP2", null, 2020))
        val eds = (1..4).map { theme("ED$it", null, 2020) }
        assertEquals(listOf("OP1", "ED1", "ED2", "OP2", "ED3", "ED4"), list(ops, eds, emptyList(), false))
    }

    @Test fun `seasons go from the oldest, whatever the page's order`() {
        val ops = listOf(theme("OP1", "z", 1989, "1-199"), theme("OP1", "gt", 1996, "1-64"))
        val eds = listOf(theme("ED1", "z", 1989, "1-199"), theme("ED1", "gt", 1996, "1-26"), theme("ED1", "special", 1990))
        assertEquals(
            listOf("# Z", "OP1", "ED1", "# SPECIAL", "ED1", "# GT", "OP1", "ED1"),
            list(ops, eds, listOf("z", "gt", "special"), true),
        )
    }

    @Test fun `a long season keeps its openings and endings apart`() {
        val ops = (1..6).map { theme("OP$it", "dp", 2006, "$it") }
        assertEquals(
            listOf("# DP · Openings") + (1..6).map { "OP$it" } + listOf("# DP · Endings", "ED1"),
            list(ops, listOf(theme("ED1", "dp", 2006, "1")), listOf("dp"), true),
        )
    }

    @Test fun `each series is laid out by how many openings it has`() {
        assertEquals(Layout.ONE_RUN, layout(1, 1, 1, 1)) // tsubasa-chronicle
        assertEquals(Layout.BY_SEASON, layout(1, 1, 1, 1, 2, 1, 1, 1, 2, 1, 1, 1)) // digimon
        assertEquals(Layout.BY_SEASON, layout(5, 5, 6, 4, 4, 4, 4, 1, 7)) // pokemon
        assertEquals(Layout.APART, layout(9, 9, 20, 12)) // naruto
        assertEquals(Layout.APART, layout(11)) // sgt-frog-keroro-gunso
    }

    @Test fun `a page that asks for a layout gets it, and one the app doesn't know is decided by the rule`() {
        assertEquals(Layout.APART, layout(63, 2, 1, 1))
        assertEquals(Layout.APART_ONE_RUN, layout(63, 2, 1, 1, asked = "apart"))
        assertEquals(Layout.ONE_RUN, layout(63, 2, 1, 1, asked = "together"))
        assertEquals(Layout.APART, layout(63, 2, 1, 1, asked = "sideways"))
        assertEquals(Layout.APART, layout(63, 2, 1, 1, asked = ""))
    }

    @Test fun `the first episode of a range`() {
        assertEquals(27, ThemeOrder.firstEpisode("27-30, 39"))
        assertEquals(1, ThemeOrder.firstEpisode("1–82"))
        assertEquals(null, ThemeOrder.firstEpisode("special"))
    }
}
