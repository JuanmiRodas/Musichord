package com.music.bitchord

import com.music.bitchord.data.AlbumAppearances.Album
import com.music.bitchord.data.covers.SongCovers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SongCoversTest {

    private fun release(name: String, type: String?, date: String?, cover: String? = "https://x.test/$name.jpg") =
        Album(name, "MPREb_$name", "YouTube Music", cover, type, date)

    private val single = release("single", "single", "2001")
    private val album = release("album", "album", "2002")
    private val best = release("best", "compilation", "2010")

    @Test
    fun `each play shows the next cover, round to the first`() {
        val all = listOf(single, album, best)
        var shown = single
        val seen = (1..4).map { SongCovers.following(all, shown.browseId, shown.name, shown.cover).first().also { shown = it }.name }
        assertEquals(listOf("album", "best", "single", "album"), seen)
    }

    @Test
    fun `a song on one release has no other cover to show`() {
        assertEquals(emptyList<Album>(), SongCovers.following(listOf(single), single.browseId, single.name, single.cover))
    }

    @Test
    fun `the same cover at another size is the one shown already`() {
        val a = release("a", "album", "2001", "https://lh3.googleusercontent.com/abc=w544-h544")
        assertEquals(listOf("best"), SongCovers.following(listOf(a, best), null, null, "https://lh3.googleusercontent.com/abc=w60-h60").map { it.name })
    }

    @Test
    fun `one of each cover, and no frame of a video nor picture of a file`() {
        val again = release("deluxe", "album", "2003", album.cover)
        val frame = release("frame", "album", "2004", "https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg")
        val file = release("file", "album", "2005", "bc-embedded:webdav:https://x.test/a.m4a")
        assertEquals(listOf("album", "best"), SongCovers.withCovers(listOf(album, again, frame, file, release("none", "album", "2006", null), best)).map { it.name })
    }

    @Test
    fun `a cover carries the song's own picture for when it can't be had`() {
        val own = "bc-embedded:webdav:https://x.test/a.m4a#https://x.test/folder.jpg"
        assertEquals("https://x.test/c.jpg" to own, SongCovers.split(SongCovers.withOwn("https://x.test/c.jpg", own)))
        // What it falls back on at another address of its own stays with it.
        assertEquals("https://x.test/c.jpg#https://y.test/d.jpg" to own, SongCovers.split(SongCovers.withOwn("https://x.test/c.jpg#https://y.test/d.jpg", own)))
        assertEquals("https://x.test/c.jpg" to null, SongCovers.split(SongCovers.withOwn("https://x.test/c.jpg", null)))
    }

    @Test
    fun `liked music keeps the single's cover, else the first release's`() {
        // The single even when it came out of the album afterwards.
        assertEquals("late", SongCovers.first(listOf(album, release("late", "single", "2005"), best))?.name)
        assertEquals("album", SongCovers.first(listOf(best, album, release("undated", "album", null)))?.name)
        assertNull(SongCovers.first(emptyList()))
    }
}
