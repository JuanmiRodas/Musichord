package com.music.bitchord

import com.music.bitchord.data.HomeSections
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import org.junit.Assert.assertEquals
import org.junit.Test

/** BitChord Audio: Liked Music is always the first of Home's recent plays, once. */
class HomeFavoritesTest {
    private fun item(name: String) = ShelfItem(title = name, subtitle = "", thumbnailUrl = null, videoId = name, browseId = null)
    private val liked = ShelfItem(title = "Liked Music", subtitle = "", thumbnailUrl = null, videoId = null, browseId = "VLLM")
    private val recents = HomeShelf(YtMusicRepository.RECENT_TITLE, listOf(item("a"), item("b")))
    private val other = HomeShelf("Quick picks", listOf(item("c")))

    private fun shown(vararg shelves: HomeShelf) =
        HomeSections.withFavorites(shelves.toList(), liked, "Favorites").map { s -> s.title to s.items.map { it.title } }

    @Test fun `it leads the recent plays`() =
        assertEquals(listOf("Favorites" to listOf("Liked Music", "a", "b"), "Quick picks" to listOf("c")), shown(recents, other))

    @Test fun `the row keeps the place chosen for it`() =
        assertEquals(listOf("Quick picks" to listOf("c"), "Favorites" to listOf("Liked Music", "a", "b")), shown(other, recents))

    @Test fun `it is there without recent plays`() =
        assertEquals(listOf("Favorites" to listOf("Liked Music"), "Quick picks" to listOf("c")), shown(other))
}
