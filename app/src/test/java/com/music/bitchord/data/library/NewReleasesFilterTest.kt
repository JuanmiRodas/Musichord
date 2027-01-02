package com.music.bitchord.data.library

import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.model.TopPickKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewReleasesFilterTest {

    private fun album(id: String, title: String, subtitle: String) =
        ShelfItem(title = title, subtitle = subtitle, thumbnailUrl = null, videoId = null, browseId = id)

    @Test
    fun `recognizes new releases shelf titles in English and Spanish`() {
        assertTrue(NewReleasesFilter.isNewReleasesShelf("New albums & singles"))
        assertTrue(NewReleasesFilter.isNewReleasesShelf("Albums & singles"))
        assertTrue(NewReleasesFilter.isNewReleasesShelf("New releases"))
        assertTrue(NewReleasesFilter.isNewReleasesShelf("Nuevos álbumes y sencillos"))
        assertTrue(NewReleasesFilter.isNewReleasesShelf("Álbumes y singles nuevos"))
        assertTrue(NewReleasesFilter.isNewReleasesShelf("Lanzamientos recientes"))
        assertFalse(NewReleasesFilter.isNewReleasesShelf("Quick picks"))
    }

    @Test
    fun `detects likely AI releases including Album dot Artist format`() {
        assertTrue(NewReleasesFilter.isLikelyAi("Summer Beats", "Suno AI • 2026", emptySet()))
        assertTrue(NewReleasesFilter.isLikelyAi("Neon Rain (AI Cover)", "LoFi Bot • 2026", emptySet()))
        assertTrue(NewReleasesFilter.isLikelyAi("Álbum hecho con IA", "Studio X • 2026", emptySet()))
        assertTrue(NewReleasesFilter.isLikelyAi("Random Title", "Album • BotBand • 2026", setOf("botband")))
        assertTrue(NewReleasesFilter.isLikelyAi("AI Slop Vol 2", "Various • 2026", emptySet()))
        assertFalse(NewReleasesFilter.isLikelyAi("Aire", "La Oreja de Van Gogh • 2006", emptySet()))
        assertFalse(NewReleasesFilter.isLikelyAi("Cometas por el Cielo", "La Oreja de Van Gogh • 2011", emptySet()))
    }

    @Test
    fun `default config hides AI releases`() {
        assertTrue(NewReleasesFilter.Config().hideAi)
    }

    @Test
    fun `filters unfollowed artists, AI releases, and dismissed items with accurate stats and LARGE_CARDS`() {
        val shelf = HomeShelf(
            title = "New albums & singles",
            items = listOf(
                album("MPREb_1", "20 años buscando los zapatos", "Album • Nena Daconte • 2026"),
                album("MPREb_2", "Random Hit", "Single • Stranger Artist • 2026"),
                album("MPREb_3", "Midnight AI Beats", "Album • Suno Lab • 2026"),
                album("MPREb_4", "Dismissed Album", "Album • Nena Daconte • 2026"),
            ),
        )
        val cfg = NewReleasesFilter.Config(
            onlyFollowed = true,
            hideAi = true,
            dismissedAlbums = setOf("MPREb_4"),
        )
        val result = NewReleasesFilter.filter(listOf(shelf), knownArtists = listOf("Nena Daconte"), cfg = cfg)
        assertEquals(ShelfLayout.LARGE_CARDS, result.single().layout)
        assertEquals(listOf("MPREb_1"), result.single().items.map { it.browseId })
        val st = NewReleasesFilter.stats.value
        assertEquals(4, st.fromYtm)
        assertEquals(1, st.kept)
        assertEquals(1, st.hiddenUnfollowed)
        assertEquals(1, st.hiddenAi)
        assertEquals(1, st.hiddenDismissed)
    }

    @Test
    fun `global filter removes dismissed and AI items from unrelated home shelves too`() {
        val other = HomeShelf(
            title = "Quick picks",
            items = listOf(
                album("ok", "Good Album", "Album • Real Artist • 2026"),
                album("bad_album", "Bad Album", "Album • Real Artist • 2026"),
                album("bad_artist", "Any Album", "Album • Blocked Artist • 2026"),
                album("ai_album", "Neon Dreams (AI Music)", "Album • SynthBot • 2026"),
            ),
        )
        val cfg = NewReleasesFilter.Config(
            dismissedAlbums = setOf("bad_album"),
            dismissedArtists = setOf("blockedartist"),
            hideAi = true,
        )
        val result = NewReleasesFilter.filter(listOf(other), knownArtists = listOf("Nena Daconte"), cfg = cfg)
        assertEquals(ShelfLayout.CARDS, result.single().layout)
        assertEquals(listOf("ok"), result.single().items.map { it.browseId })
    }

    @Test
    fun `filterTopPicks drops dismissed albums, artists, and AI picks`() {
        val picks = listOf(
            TopPick(kind = TopPickKind.LATEST_RELEASE, title = "Good", artistName = "Nena Daconte", browseId = "MPREb_good"),
            TopPick(kind = TopPickKind.LATEST_RELEASE, title = "Dismissed", artistName = "Nena Daconte", browseId = "MPREb_bad"),
            TopPick(kind = TopPickKind.LATEST_RELEASE, title = "Other", artistName = "Bad Artist", browseId = "MPREb_other"),
            TopPick(kind = TopPickKind.LATEST_RELEASE, title = "AI Beats", artistName = "Suno Studio", browseId = "MPREb_ai"),
        )
        val cfg = NewReleasesFilter.Config(
            dismissedAlbums = setOf("MPREb_bad"),
            dismissedArtists = setOf("badartist"),
            hideAi = true,
        )
        val filtered = NewReleasesFilter.filterTopPicks(picks, cfg)
        assertEquals(listOf("MPREb_good"), filtered?.map { it.browseId })
        assertNull(NewReleasesFilter.filterTopPicks(null, cfg))
    }

    @Test
    fun `hides strangers when onlyFollowed is true even while known artists are still empty`() {
        val shelf = HomeShelf(
            title = "New albums & singles",
            items = listOf(album("MPREb_x", "Random Album", "Album • Stranger • 2026")),
        )
        val result = NewReleasesFilter.filter(
            listOf(shelf),
            ctx = NewReleasesFilter.Context(),
            cfg = NewReleasesFilter.Config(onlyFollowed = true, hideAi = true),
        )
        assertTrue(result.single().items.isEmpty())
        assertEquals(1, NewReleasesFilter.stats.value.hiddenUnfollowed)
    }

    @Test
    fun `recommendation reasons follow likedSong then subscribed then library then listened then ytm`() {
        val ctx = NewReleasesFilter.Context(
            followedArtists = setOf("Nena Daconte", "Amaral"),
            subscribedArtists = setOf("La Oreja de Van Gogh", "Amaral"),
            likedSongByArtist = mapOf("amaral" to "Sin Ti No Soy Nada"),
            listenedArtists = setOf("Vetusta Morla"),
        )
        val shelf = HomeShelf(
            title = "Álbumes y singles nuevos",
            items = listOf(
                album("1", "A", "Album • Amaral • 2026"),
                album("2", "B", "Album • La Oreja de Van Gogh • 2026"),
                album("3", "C", "Album • Nena Daconte • 2026"),
                album("4", "D", "Album • Vetusta Morla • 2026"),
                album("5", "E", "Album • Unknown • 2026"),
            ),
        )
        val out = NewReleasesFilter.filter(
            listOf(shelf),
            ctx = ctx,
            cfg = NewReleasesFilter.Config(onlyFollowed = false, hideAi = true),
        ).single().items
        assertEquals("Porque te gusta «Sin Ti No Soy Nada»", out[0].reason)
        assertEquals("Porque sigues a La Oreja de Van Gogh", out[1].reason)
        assertEquals("Porque tienes música de Nena Daconte en Biblioteca", out[2].reason)
        assertEquals("Porque escuchas a Vetusta Morla", out[3].reason)
        assertEquals("Novedad en YouTube Music", out[4].reason)
    }

    @Test
    fun `matches bilingual artists in O(1) without samePerson scan`() {
        val ctx = NewReleasesFilter.Context(
            followedArtists = setOf("Tatsuro Yamashita (山下達郎)"),
            likedSongByArtist = mapOf("Aki Okui (奥井亜紀)" to "Rinbu -revolution-"),
        )
        val shelf = HomeShelf(
            title = "New albums & singles",
            items = listOf(
                album("1", "Softly", "Album • Tatsuro Yamashita • 2022"),
                album("2", "For You", "Album • 山下達郎 • 1982"),
                album("3", "Time", "Single • Aki Okui • 2026"),
                album("4", "Other", "Single • Stranger • 2026"),
            ),
        )
        val out = NewReleasesFilter.filter(
            listOf(shelf),
            ctx = ctx,
            cfg = NewReleasesFilter.Config(onlyFollowed = true, hideAi = true),
        ).single().items
        assertEquals(listOf("1", "2", "3"), out.map { it.browseId })
        assertEquals("Porque tienes música de Tatsuro Yamashita en Biblioteca", out[0].reason)
        assertEquals("Porque tienes música de 山下達郎 en Biblioteca", out[1].reason)
        assertEquals("Porque te gusta «Rinbu -revolution-»", out[2].reason)
    }

    @Test
    fun `filters 100 releases against 3000 known artists quickly without ANR`() {
        val known = (1..3000).map { "Known Artist $it (アーティスト$it)" }.toSet()
        val ctx = NewReleasesFilter.Context(followedArtists = known)
        val items = (1..100).map { album("MPREb_$it", "Release $it", "Album • Unfollowed Artist $it • 2026") }
        val shelf = HomeShelf(title = "New albums & singles", items = items)
        val startMs = System.nanoTime() / 1_000_000L
        val out = NewReleasesFilter.filter(
            listOf(shelf),
            ctx = ctx,
            cfg = NewReleasesFilter.Config(onlyFollowed = true, hideAi = true),
        )
        val elapsedMs = System.nanoTime() / 1_000_000L - startMs
        assertTrue(out.single().items.isEmpty())
        assertTrue("Expected fast O(1) filter (<1000ms), took ${elapsedMs}ms", elapsedMs < 1000L)
    }
}
