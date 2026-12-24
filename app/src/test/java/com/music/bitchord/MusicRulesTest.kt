package com.music.bitchord

import com.music.bitchord.data.catalog.MusicRules
import com.music.bitchord.data.dna.DnaJapan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What `catalog/music-rules.json` says of series and artists, and what is made of it. */
class MusicRulesTest {

    private val rules = MusicRules.Rules(
        sites = listOf(
            MusicRules.Site("canta-per-me.net", null, null, listOf("composer", "作曲家"), credits = true),
            MusicRules.Site("Some Wiki", "https://some.example/api.php", "https://some.example/wiki/", listOf("some series", "ある作品"), credits = false),
        ),
        scoreArtists = listOf("some composer", "作曲家"),
        read = true,
    )

    private fun sites(context: String, vararg credits: String) = DnaJapan.sitesFor(rules, context, credits.toList()).map { it.name }

    @Test fun `a site is asked for the songs its words name, in any script`() {
        assertEquals(listOf("Some Wiki"), sites("opening \n some series best"))
        assertEquals(listOf("Some Wiki"), sites("ある作品 主題歌"))
        assertEquals(emptyList<String>(), sites("another thing"))
    }

    @Test fun `credits only tell where the file says so`() {
        assertEquals(listOf("canta-per-me.net"), sites("a song", "Some Composer"))
        assertEquals(emptyList<String>(), sites("a song", "Some Series"))
    }

    @Test fun `a score artist, however it is written`() {
        assertTrue(rules.isScoreArtist("SOME COMPOSER"))
        assertTrue(rules.isScoreArtist("作曲家"))
        assertFalse(rules.isScoreArtist("Someone"))
    }

    @Test fun `with nothing read nothing is left out and nobody is asked`() {
        val none = MusicRules.Rules(emptyList(), emptyList(), read = false)
        assertEquals(0, DnaJapan.sitesFor(none, "some series", listOf("Some Composer")).size)
        assertFalse(none.isScoreArtist("Some Composer"))
    }
}
