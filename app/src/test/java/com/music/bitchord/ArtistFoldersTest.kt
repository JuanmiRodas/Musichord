package com.music.bitchord

import com.music.bitchord.data.library.ArtistFolders
import com.music.bitchord.data.library.ArtistFolders.Recent
import com.music.bitchord.data.library.ArtistPages
import com.music.bitchord.data.library.ArtistPages.Artist
import com.music.bitchord.data.library.ArtistPages.Card
import com.music.bitchord.data.library.ArtistPages.Section
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.remote.RemoteTags
import com.music.bitchord.data.webdav.ChangedFiles
import com.music.bitchord.data.webdav.WebDavClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: what is new in an artist's folders of pCloud, before the Mac has mapped it. */
class ArtistFoldersTest {
    private val same = { a: String, b: String -> a.equals(b, true) }
    private fun day(d: String) = java.time.LocalDate.parse(d).toEpochDay() * 86_400_000L

    @Test
    fun `an artist's own folder is looked at, else where most of their songs are`() {
        val folders = listOf("Yuki Kajiura/Kalafina/Lives/2010 - x", "Yuki Kajiura/Lives/2011 - y", "Anime/Naruto/Openings", "Aimer/2016 - z")
        assertEquals(listOf("Yuki Kajiura"), ArtistFolders.rootsOf("Yuki Kajiura", folders, same))
        assertEquals("Yuki Kajiura", ArtistFolders.rootsOf("Kalafina", folders, same).first())
        assertEquals("Anime/Naruto", ArtistFolders.rootOf("Anime/Naruto/Openings"))
        assertEquals("Otros artistas/Someone", ArtistFolders.rootOf("Otros artistas/Someone/2020 - a"))
    }

    @Test
    fun `a release folder is as old as it is in pCloud, not as its files say`() {
        fun file(p: String, at: Long) = WebDavClient.Entry("h/$p", p.substringAfterLast('/'), false, created = at)
        fun dir(p: String, at: Long) = WebDavClient.Entry("h/$p/", p.substringAfterLast('/'), true, created = at)
        val tree = listOf(dir("A", 1), dir("A/New", 50), dir("A/New/CD 1", 50), file("A/New/CD 1/1.flac", 3), dir("A/Old", 2), file("A/Old/1.flac", 2), file("A/Old/2.flac", 60), dir("A/Scans", 70), file("A/Scans/1.jpg", 70))
        assertEquals(listOf(Recent("A/New", 50)), ArtistFolders.recentIn(tree, 10) { it.removePrefix("h/") })
    }

    @Test
    fun `the song takes the place of its preview, whatever its file is called`() {
        val y = "OnlineOnly/Yuki Kajiura/2027"
        val gone = listOf("$y/Yakusoku no Basho (Sample).mp3", "$y/Watashi ga Iru yo (Sample).mp3", "$y/Other (Sample).mp3")
        val now = listOf("$y/2027.01.06 - Yakusoku no Basho/01 Yakusoku no Basho.flac", "$y/2027.01.06 - Yakusoku no Basho/02 Yakusoku no Basho (Instrumental).flac", "$y/FictionJunction YUUKA - Watashi ga Iru yo.flac")
        assertEquals(mapOf(gone[0] to now[0], gone[1] to now[2], gone[2] to ""), ArtistFolders.successors(gone, now))
        assertEquals("$y/2027.01.06 - Yakusoku no Basho", ArtistPages.discOf(now[0]))
        assertEquals(null, ArtistPages.discOf(now[2]))
        assertEquals("Song (Live)", ArtistFolders.whole("Song (Live)"))
    }

    private val project = Artist("k", "Kalafina", null, listOf(Section("albums", items = listOf(Card("r9", "Nine", "2001", "own", cover = "c9")))))
    private val artist = Artist("a", "Yuki Kajiura", "UC1", listOf(Section("singles", items = listOf(Card("r1", "Known", "2020", "own"))), Section("projects", artists = listOf("k"))))
    private val pages = ArtistPages.Pages(emptySet(), emptySet(), mapOf("a" to artist, "k" to project), "2026-12-23")
    private val key = { s: String -> s.lowercase().filter { it.isLetterOrDigit() } }

    @Test
    fun `only folders newer than the layout and not in it are new, each on its artist's page`() {
        val new = day("2026-12-22")
        val recent = listOf(
            Recent("Yuki Kajiura/Lives/2026 - Brand new", new), Recent("Yuki Kajiura/Kalafina/Singles/2026 - Theirs", new),
            Recent("Yuki Kajiura/2019 - Left out long ago", day("2026-11-27")), Recent("Yuki Kajiura/2020 - Known", new),
            Recent("Yuki Kajiura/2021 - Laid out", new), Recent("Yuki Kajiura/Lives", new), Recent("Aimer/2026 - Hers", new),
        )
        fun of(a: Artist) = ArtistPages.newFolders(a, pages, recent, setOf("Yuki Kajiura/2021 - Laid out"), key).map { it.title to it.year }
        assertEquals(listOf("Brand new" to "2026"), of(artist))
        assertEquals(listOf("Theirs" to "2026"), of(project))
    }

    @Test
    fun `files loose in a year's folder are a release each, those in a disc's folder one`() {
        val files = listOf("O/Y/2027/A.mp3", "O/Y/2027/B.mp3", "O/Y/2027/Disc/CD 1/1.flac", "O/Y/2027/Disc/CD 2/1.flac").map { Recent(it, 5) }
        assertEquals(listOf("O/Y/2027/A.mp3", "O/Y/2027/B.mp3", "O/Y/2027/Disc"), ArtistPages.units(files) { false }.map { it.folder })
    }

    @Test
    fun `a project shows what its page has behind it, and a new folder its place by year`() {
        val labels = ArtistPages.Labels("Albums", "Singles", "S", "Projects", "Lives", "E", "C", "V") { "$it" }
        val yours = listOf(ArtistPages.New("singles", "2027", ShelfItem("Sample", "", null, null, "x")))
        fun out(portrait: String?) = ArtistPages.shelves(artist, pages, emptyList<HomeShelf>(), labels, { it }, key, { false }, yours) { portrait }
        assertEquals("photo", out("photo").last().items.single().thumbnailUrl)
        assertEquals("c9", out(null).last().items.single().thumbnailUrl)
        assertEquals(listOf("Sample", "Known"), out(null).first().items.map { it.title })
    }

    @Test
    fun `other audio is another length or format, not edited tags`() {
        val sample = RemoteTags.Tags(title = "A", durationMs = 58_000, codec = "MP3")
        assertTrue(ChangedFiles.otherAudio(sample, sample.copy(durationMs = 250_000)))
        assertTrue(ChangedFiles.otherAudio(sample, sample.copy(codec = "FLAC", lossless = true)))
        assertFalse(ChangedFiles.otherAudio(sample, sample.copy(title = "B", durationMs = 58_400)))
        assertFalse(ChangedFiles.otherAudio(null, sample))
    }

    @Test
    fun `pCloud's dates and WebDAV's are the same moment`() {
        val at = 1_798_014_066_000L
        assertEquals(at, WebDavClient.dateOf("Wed, 23 Dec 2026 08:21:06 +0000"))
        assertEquals(at, WebDavClient.dateOf("Wed, 23 Dec 2026 08:21:06 GMT"))
        assertEquals(at, WebDavClient.dateOf("2026-12-23T08:21:06Z"))
        assertEquals(null, WebDavClient.dateOf(""))
    }
}
