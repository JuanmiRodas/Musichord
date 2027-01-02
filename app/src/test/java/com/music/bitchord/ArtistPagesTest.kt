package com.music.bitchord

import com.music.bitchord.data.library.ArtistPages
import com.music.bitchord.data.library.ArtistPages.Artist
import com.music.bitchord.data.library.ArtistPages.Card
import com.music.bitchord.data.library.ArtistPages.Group
import com.music.bitchord.data.library.ArtistPages.Section
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: an artist page laid out by hand, with what YouTube Music adds to it. */
class ArtistPagesTest {

    private val labels = ArtistPages.Labels(
        "Albums", "Singles", "Soundtracks", "Projects", "Lives", "Events", "Compilations", "Videos",
    ) { "$it releases" }

    private val project = Artist("other", "Other", null, listOf(Section("albums", items = listOf(Card("r9", "Nine", "2001", "own", cover = "covers/9.jpg")))))
    private val artist = Artist(
        "a", "A", "UC1",
        listOf(
            Section("albums", items = listOf(Card("r1", "Newest", "2023-12-06", "own"), Card("MPREb_2", "Old", "2003", "yt"))),
            Section("singles", items = listOf(Card("MPREb_3", "Song", "2020-01-01", "both", singer = "Singer"))),
            Section("soundtracks", groups = listOf(Group("g", "Series", "2024-02-01", "2019", "covers/g.jpg", listOf(Card("r4", "OST", "2024-02-01", "own")), listOf(Card("r5", "Theme", "2019", "own"))))),
            Section("projects", artists = listOf("other", "missing")),
            Section("lives", title = "A Live", items = listOf(Card("r6", "A LIVE vol.2", "2022", "own"))),
        ),
    )
    private val pages = ArtistPages.Pages(setOf("MPREb_2", "MPREb_3", "MPREb_hidden"), emptySet(), mapOf("a" to artist, "other" to project))

    private fun yt(id: String, title: String, year: String) = ShelfItem(title, "Album • $year", null, null, id)

    private fun shelves(vararg youtube: HomeShelf) =
        ArtistPages.shelves(artist, pages, youtube.toList(), labels, { it }, { it.lowercase() }, { "live" in it.lowercase() })

    @Test
    fun `sections keep their order and YouTube's other shelves come last`() {
        val related = HomeShelf("Fans might also like", listOf(ShelfItem("B", "", null, null, "UC2")))
        val out = shelves(HomeShelf("Albums", listOf(yt("MPREb_2", "Old", "2003"))), related)
        assertEquals(listOf("Albums", "Singles", "Soundtracks", "Projects", "A Live", "Fans might also like"), out.map { it.title })
    }

    @Test
    fun `a release the layout accounts for is not shown twice`() {
        val out = shelves(HomeShelf("Albums", listOf(yt("MPREb_hidden", "Hidden", "2010"), yt("MPREb_2", "Old", "2003"), yt("MPREb_x", "newest", "2023"))))
        assertEquals(listOf("Newest", "Old"), out.first { it.title == "Albums" }.items.map { it.title })
    }

    @Test
    fun `a new release takes its place by year, in its own section`() {
        val out = shelves(
            HomeShelf("Albums", listOf(yt("MPREb_n1", "Brand new", "2026"), yt("MPREb_n2", "Between", "2010"), yt("MPREb_n3", "A LIVE vol.3", "2025"))),
            HomeShelf("Singles & EPs", listOf(yt("MPREb_n4", "New song", "2025"))),
        )
        assertEquals(listOf("Brand new", "Newest", "Between", "Old"), out.first { it.title == "Albums" }.items.map { it.title })
        assertEquals(listOf("New song", "Song"), out.first { it.title == "Singles" }.items.map { it.title })
        assertEquals(listOf("A LIVE vol.3", "A LIVE vol.2"), out.first { it.title == "A Live" }.items.map { it.title })
    }

    @Test
    fun `a release whole in the library is only yours unless YouTube Music has it`() {
        fun mark(c: Card) = ArtistPages.shelfItem(c, { it }).subtitle
        assertEquals("☁▶ 2011", mark(Card("MPREb_9", "In both", "2011", "own")))
        assertEquals("☁ 2010", mark(Card("r9", "Only yours", "2010", "own")))
        assertEquals("2023", mark(Card("MPREb_8", "Only there", "2023", "yt")))
    }

    @Test
    fun `cards say who sings and open the right page`() {
        val out = shelves()
        val single = out.first { it.title == "Singles" }.items.single()
        assertEquals("☁▶ Singer · 2020", single.subtitle)
        assertTrue(ArtistPages.isRelease(single.browseId!!))
        assertEquals("MPREb_2", out.first { it.title == "Albums" }.items.last().browseId)
        val series = out.first { it.title == "Soundtracks" }.items.single()
        assertEquals("2 releases · 2019–2024", series.subtitle)
        assertTrue(ArtistPages.isGroup(series.browseId!!))
        val other = out.first { it.title == "Projects" }.items.single()
        assertEquals("other", ArtistPages.artistKeyOf(other.browseId!!))
        assertEquals("covers/9.jpg", other.thumbnailUrl)
    }

    @Test
    fun `a release is found by the id it had before, unless another has it now`() {
        fun ask(vararg ids: String) = HashMap<String, String>().also { out ->
            listOf(Triple("MPREb_1", listOf("r1", "r2"), "Linked"), Triple("r2", emptyList(), "Its own"), Triple("r3", emptyList(), "Other"))
                .forEach { (id, was, title) -> ArtistPages.take(id, was, title, ids.toSet(), out) }
        }
        assertEquals(mapOf("r1" to "Linked"), ask("r1"))
        assertEquals(mapOf("r2" to "Its own"), ask("r2"))
        assertEquals(mapOf("MPREb_1" to "Linked"), ask("MPREb_1"))
    }

    @Test
    fun `every copy of a track knows the others, however its name is written`() {
        val copies = HashMap<String, List<String>>()
        ArtistPages.together(listOf("L/1/a.m4a", "OnlineOnly/1/a.mp3", "L/1/a (2).m4a"), copies)
        ArtistPages.together(listOf("L/2/b.m4a"), copies)
        ArtistPages.together(listOf("L/3/\u30ab\u3099.m4a", "L/3/\u30ac.m4a", "L/3/c.m4a"), copies)
        assertEquals(listOf("L/1/a.m4a", "L/1/a (2).m4a"), copies["OnlineOnly/1/a.mp3"])
        assertEquals(null, copies["L/2/b.m4a"])
        assertEquals(listOf("L/3/c.m4a"), copies["L/3/\u30ac.m4a"])
    }

    @Test
    fun `the Mac's own id of a release is its page, YouTube Music's is not`() {
        assertEquals("artistpage:release/r7cc297c934cf", ArtistPages.pageOf("r7cc297c934cf"))
        assertEquals(null, ArtistPages.pageOf("MPREb_1D129vWqXiy"))
        assertEquals(null, ArtistPages.pageOf("artistpage:release/r7cc297c934cf"))
    }

    @Test
    fun `release keeps unowned tracks greyed while songsOf omits them`() {
        val o = org.json.JSONObject(
            """{"t":"For You","a":"Tatsuro Yamashita","tr":[
              {"d":1,"n":1,"t":"Sparkle","s":255},
              {"d":1,"n":2,"t":"Music Book","s":306,"v":"abc123"}
            ]}"""
        )
        val forPage = ArtistPages.songs("r0123456789ab", o, includeMissing = true)
        assertEquals(2, forPage.size)
        assertTrue(com.music.bitchord.data.AlbumReference.isMissing(forPage[0]))
        assertEquals("Sparkle", forPage[0].title)
        assertEquals(1, forPage[0].trackNumber)
        assertEquals("4:15", forPage[0].durationText)
        assertEquals("abc123", forPage[1].videoId)

        val playable = ArtistPages.songs("r0123456789ab", o, includeMissing = false)
        assertEquals(listOf("abc123"), playable.map { it.videoId })
    }

    @Test
    fun `artistByName matches bilingual local artist names even when channel is set`() {
        val tatsuro = Artist("tatsuroyamashita", "Tatsuro Yamashita", "UCRissFBsWNatZGatPn5ZqRQ", emptyList())
        assertEquals("tatsuroyamashita", ArtistPages.artistByNameIn(listOf(tatsuro), "Tatsuro Yamashita (山下達郎)")?.key)
        assertEquals("tatsuroyamashita", ArtistPages.artistByNameIn(listOf(tatsuro), "Tatsuro Yamashita")?.key)
        assertEquals(null, ArtistPages.artistByNameIn(listOf(tatsuro), "Other Artist"))
    }
}
