package com.music.bitchord

import com.music.bitchord.data.LocalGroups
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An album's name is not the album: files of one name by different artists are different releases. */
class AlbumReleasesTest {
    private fun song(id: String, artist: String) = Song(videoId = id, title = id, artist = artist, thumbnailUrl = null, albumName = "Four Seasons")

    private fun releases(vararg songs: Pair<Song, String?>): List<List<Song>> {
        val at = songs.toMap()
        return OwnLibrary.releasesOf(at.keys.toList()) { at[it] }
    }

    @Test
    fun `two artists' albums of one name are two`() {
        val all = releases(song("a", "Singer One") to "One", song("b", "The Other Band") to "Two", song("c", "The Other Band") to "Three")
        assertEquals(2, all.size)
        assertEquals(listOf("b", "c"), OwnLibrary.releaseBy(all, "The Other Band").map { it.videoId })
        assertEquals(listOf("a"), OwnLibrary.releaseBy(all, "Singer One").map { it.videoId })
        assertTrue(OwnLibrary.releaseBy(all, "Nobody Here").isEmpty())
    }

    @Test
    fun `several artists in one folder are one release, and a name in another order is the same artist`() {
        assertEquals(1, releases(song("a", "Singer One") to "Mix", song("b", "The Other Band") to "Mix").size)
        assertEquals(1, releases(song("a", "Suga Shikao") to "x", song("b", "Shikao Suga") to "y").size)
    }

    @Test
    fun `the page's id keeps who it is by apart from its name`() {
        val id = LocalGroups.albumPageId("local:webdav", "Live: 2019", "A Band")
        assertEquals("Live: 2019", LocalGroups.albumNameOf(id))
        assertEquals("local:webdav", LocalGroups.folderOf(id))
    }

    @Test
    fun `one artist written in several ways is one`() {
        listOf(
            "La 5ª Estación" to "La Quinta Estacion", "La 5a Estación" to "La Quinta Estación",
            "浜崎あゆみ" to "Ayumi Hamasaki (浜崎あゆみ)", "Hikaru Utada" to "Utada Hikaru (宇多田ヒカル)",
            "L'Arc-en-Ciel" to "L'Arc~en~Ciel (ラルク アン シエル)", "MAHO-DO" to "MAHO-Dou", "Loïc Nottet" to "Loic Nottet",
            "Haruhi Suzumiya (CV: Aya Hirano)" to "平野綾 (Aya Hirano)",
        ).forEach { (a, b) ->
            assertTrue("$a = $b", OwnLibrary.samePerson(a, b))
            assertEquals("$a = $b", 1, releases(song("a", a) to "x", song("b", b) to "y").size)
        }
    }

    @Test
    fun `alike names of different artists stay apart`() {
        listOf(
            "LiSA" to "ELISA", "Akira" to "Shakira", "Hitomi" to "Hitomi Shimatani (島谷ひとみ)", "Madonna" to "The Blessed Madonna",
            "Miho Komatsu (小松未歩)" to "Miho Fukuhara (福原美穂)", "THE YELLOW MONKEY" to "Namie Amuro (安室奈美恵)", "Kyoko (杏子)" to "Kyoko Koizumi (小泉今日子)",
        ).forEach { (a, b) ->
            assertEquals("$a / $b", 2, releases(song("a", a) to "x", song("b", b) to "y").size)
            assertTrue("$a / $b", OwnLibrary.releaseBy(releases(song("a", a) to "x"), b).isEmpty())
        }
    }
}
