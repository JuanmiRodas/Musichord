package com.music.bitchord.ui.screens

import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import kotlin.test.Test
import kotlin.test.assertEquals

class SearchSectionsTest {
    private val song = SearchResult.Track(Song(videoId = "a", title = "nostalgia", artist = "FictionJunction YUUKA", thumbnailUrl = null))
    private val video = SearchResult.Track(Song(videoId = "b", title = "nostalgia", artist = "FictionJunction YUUKA", thumbnailUrl = null, isVideo = true))
    private val series = BrowseItem("series:anime/x", "X", "", null, BrowseType.ARTIST)
    private val artist = BrowseItem("UC1", "FictionJunction", "", null, BrowseType.ARTIST)
    private val rows = listOf(SearchResult.Browse(series), SearchResult.Browse(artist), song, video)

    @Test
    fun songsAndVideosAreListedWithNoSeriesOnTop() {
        assertEquals(listOf("Songs", "Videos", "Artists"), searchSections(rows, SearchFilter.ALL).map { it.title })
        assertEquals(listOf(song, video), searchSections(listOf(song, video), SearchFilter.SONGS).single().rows)
    }

    @Test
    fun onlyTheSeriesOnTopIsLeftOut() {
        val sections = searchSections(rows, SearchFilter.ALL, series)
        assertEquals(listOf("Songs", "Videos", "Artists"), sections.map { it.title })
        assertEquals(listOf<SearchResult>(SearchResult.Browse(artist)), sections.last().rows)
    }
}
