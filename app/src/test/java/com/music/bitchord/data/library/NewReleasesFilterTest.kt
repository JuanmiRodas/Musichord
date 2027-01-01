package com.music.bitchord.data.library

import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertFalse(NewReleasesFilter.isNewReleasesShelf("Quick picks"))
    }

    @Test
    fun `detects likely AI releases without flagging normal words`() {
        assertTrue(NewReleasesFilter.isLikelyAi("Summer Beats", "Suno AI • 2026", emptySet()))
        assertTrue(NewReleasesFilter.isLikelyAi("Neon Rain (AI Cover)", "LoFi Bot • 2026", emptySet()))
        assertTrue(NewReleasesFilter.isLikelyAi("Álbum hecho con IA", "Studio X • 2026", emptySet()))
        assertTrue(NewReleasesFilter.isLikelyAi("Random Title", "BotBand • 2026", setOf("botband")))
        assertFalse(NewReleasesFilter.isLikelyAi("Aire", "La Oreja de Van Gogh • 2006", emptySet()))
        assertFalse(NewReleasesFilter.isLikelyAi("Cometas por el Cielo", "La Oreja de Van Gogh • 2011", emptySet()))
    }

    @Test
    fun `filters unfollowed artists, AI releases, and dismissed items with accurate stats`() {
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
        assertEquals(listOf("MPREb_1"), result.single().items.map { it.browseId })
        val st = NewReleasesFilter.stats.value
        assertEquals(4, st.fromYtm)
        assertEquals(1, st.kept)
        assertEquals(1, st.hiddenUnfollowed)
        assertEquals(1, st.hiddenAi)
        assertEquals(1, st.hiddenDismissed)
    }

    @Test
    fun `leaves unrelated home shelves untouched`() {
        val other = HomeShelf("Quick picks", listOf(album("x", "Something", "Stranger • 2026")))
        val result = NewReleasesFilter.filter(listOf(other), knownArtists = listOf("Nena Daconte"), cfg = NewReleasesFilter.Config())
        assertEquals(1, result.single().items.size)
    }
}
