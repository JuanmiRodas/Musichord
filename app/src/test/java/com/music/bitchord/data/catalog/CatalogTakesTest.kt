package com.music.bitchord.data.catalog

import com.music.bitchord.data.catalog.CatalogTakes.Take
import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogTakesTest {
    private val key = "moonlight-densetsu||ja"
    private fun release(id: String, title: String = id) = CatalogAlbums.Release("series:anime/sailor-moon", id, title, null, null, null)
    private fun take(rec: String?, artist: String, seconds: Double?, release: String, title: String = "Moonlight Densetsu (ムーンライト伝説)", video: String? = null, key: String = this.key) =
        Take(key, rec, video, title, artist, seconds, release(release))

    private val all = listOf(
        take("dali", "DALI", 175.0, "single 1992"),
        take("dali", "DALI", 175.0, "best 1997"),
        take("ytm:x", "DALI", 176.0, "memorial 1998"),
        take("lips", "MOON LIPS (ムーンリップス)", 175.0, "single 1994"),
        take("lips", "MOON LIPS (ムーンリップス)", 175.0, "supers 1995"),
        take("momoiro", "Momoiro Clover Z (ももいろクローバーZ)", 174.0, "20th"),
        take("cast", "Sailor Moon (CV: Kotono Mitsuishi), Sailor Mercury (CV: Hisako Kanemoto)", 172.0, "25th"),
        take("cosmos", "Eternal Sailor Moon (CV: Kotono Mitsuishi), Eternal Sailor Mercury (CV: Hisako Kanemoto)", 185.0, "cosmos"),
        take("concert", "", 184.0, "classic concert"),
        take(null, "DALI", null, "unknown length"),
    )

    @Test fun `one song by other singers is not the same recording`() {
        assertEquals(listOf("25th"), CatalogTakes.releasesOf("cast", all).map { it.id })
        assertEquals(listOf("20th"), CatalogTakes.releasesOf("momoiro", all).map { it.id })
        assertEquals(listOf("single 1994", "supers 1995"), CatalogTakes.releasesOf("lips", all).map { it.id })
        assertEquals(listOf("classic concert"), CatalogTakes.releasesOf("concert", all).map { it.id })
    }

    @Test fun `one recording is on its single and its compilations, also with another id`() {
        assertEquals(listOf("single 1992", "best 1997", "memorial 1998"), CatalogTakes.releasesOf("dali", all).map { it.id })
    }

    @Test fun `one YouTube song is one recording, whatever is not known of it`() {
        val a = take("a", "DALI", null, "one", video = "abcdefghijk")
        assertEquals(listOf("one", "two"), CatalogTakes.releasesOf("a", listOf(a, take("b", "", null, "two", video = "abcdefghijk"))).map { it.id })
    }

    @Test fun `a title that names a version is another recording`() {
        val live = take("live", "DALI", 175.0, "x", title = "Moonlight Densetsu (Karaoke)")
        assertEquals(listOf("x"), CatalogTakes.releasesOf("live", all + live).map { it.id })
    }
}
