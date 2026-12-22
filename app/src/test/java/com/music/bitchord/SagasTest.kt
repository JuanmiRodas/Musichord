package com.music.bitchord

import com.music.bitchord.data.catalog.Sagas
import com.music.bitchord.data.catalog.SeriesV3.Item
import com.music.bitchord.data.catalog.SeriesV3.Saga
import com.music.bitchord.data.catalog.SeriesV3.Show
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** A page of many games and series: its songs under the saga, the game or series, and the season. */
class SagasTest {

    private val sagas = listOf(Saga("symphonia", "Tales of Symphonia"), Saga("rebirth", "Tales of Rebirth"))
    private val anime = "Tales of Symphonia: The Animation"
    private val shows = listOf(
        Show("tos", "Tales of Symphonia", "", null, "symphonia"),
        Show("ratatosk", "Knight of Ratatosk", "", null, "symphonia"),
        Show("sylvarant", "$anime - Sylvarant", "", null, "symphonia", anime, "Sylvarant-hen (2007)"),
        Show("tethealla", "$anime - Tethe'alla", "", null, "symphonia", anime, "Tethe'alla-hen (2010)"),
        Show("tor", "Tales of Rebirth", "", null, "rebirth"),
    )

    private fun song(slot: String, show: String?) = Item.Track(
        key = "$show $slot", slot = slot, show = show, song = null, title = slot, subtitle = "", cover = null, versions = 0,
    )

    private fun text(items: List<Item>) =
        items.map { if (it is Item.Heading) "#".repeat(it.level) + " " + it.text else (it as Item.Track).slot }

    @Test fun `each name is written once, down to the season`() {
        val items = listOf(
            song("OP", "tor"), Item.Heading("x", "tos"), song("OP-NGC", "tos"), song("OP-PS2", "tos"),
            song("OP1", "sylvarant"), song("ED1", "sylvarant"), song("OP1", "tethealla"), song("?", null),
        )
        assertEquals(
            listOf(
                "# Tales of Symphonia", "## Tales of Symphonia", "OP-NGC", "OP-PS2",
                "## $anime", "### Sylvarant-hen (2007)", "OP1", "ED1", "### Tethe'alla-hen (2010)", "OP1",
                "# Tales of Rebirth", "OP", "?",
            ),
            text(Sagas.arrange(items, sagas, shows)),
        )
    }

    @Test fun `a page without sagas, or a tab without shows, stays as it is`() {
        val items = listOf(Item.Heading("Season", "tos"), song("OP1", "tos"))
        assertSame(items, Sagas.arrange(items, emptyList(), shows))
        val loose = listOf(Item.Heading("Albums", null), song("a", null))
        assertSame(loose, Sagas.arrange(loose, sagas, shows))
    }

    @Test fun `a chip stands for its whole saga`() {
        assertEquals(setOf("tos", "ratatosk", "sylvarant", "tethealla"), Sagas.showsOf("symphonia", shows))
        assertEquals(setOf("tos"), Sagas.showsOf("tos", shows))
    }

    @Test fun `headings with nothing under them go`() {
        fun left(vararg rows: String) = Sagas.withoutEmpty(rows.toList()) { r -> r.count { it == '#' }.takeIf { it > 0 } }
        assertEquals(listOf("#a", "##b", "s", "#d", "s"), left("#z", "#a", "##b", "s", "##c", "#d", "s", "#e"))
        assertEquals(listOf("#a", "##b", "###c", "s"), left("#a", "##x", "##b", "###c", "s"))
    }
}
