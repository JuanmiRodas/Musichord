package com.music.bitchord.data.library

import com.music.bitchord.data.AlbumReference
import com.music.bitchord.data.library.Releases.withAnyToPlay
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlbumRowsTest {
    private fun track(disc: Int, n: Int, title: String, video: String? = null, file: String? = null) =
        Releases.AlbumTrack(disc, n, title, video, 200, file)

    private fun album(vararg tracks: Releases.AlbumTrack) =
        Releases.Album("dir:A Band/2006 - An Album", "A Band", "An Album", "album", 2006, "cover", emptyList(), tracks.toList())

    private fun own(file: String) = Song(videoId = "webdav:$file", title = file, artist = "A Band", thumbnailUrl = null)

    @Test fun `every track of the album has its row, those with nothing to play greyed`() {
        val rows = Releases.songsOf(album(track(1, 1, "One", file = "one"), track(1, 2, "Two"), track(1, 3, "Three", video = "abcdefghijk"), track(2, 1, "Four"))) { own(it) }
        assertEquals(listOf(1, 2, 3, 1), rows.map { it.trackNumber })
        assertEquals(listOf(false, true, false, true), rows.map(AlbumReference::isMissing))
        assertEquals("Two", rows[1].title)
        assertEquals("3:20", rows[1].durationText)
        assertEquals("An Album", rows[1].albumName)
    }

    @Test fun `a file the phone does not have is greyed too, and no two rows share an id`() {
        val rows = Releases.songsOf(album(track(1, 1, "One", file = "gone"), track(1, 1, "Uno"), track(1, 2, "Two", video = "abcdefghijk"))) { null }
        assertEquals(3, rows.map { it.videoId }.toSet().size)
        assertTrue(AlbumReference.isMissing(rows[0]))
        // "missing:<album>:<track>": the album's own name has no colon in it.
        assertEquals("map|dirA Band/2006 - An Album", rows[0].videoId.removePrefix(AlbumReference.MISSING).substringBefore(':'))
    }

    @Test fun `an album with nothing to play is no page`() {
        assertNull(Releases.songsOf(album(track(1, 1, "One"))) { null }.withAnyToPlay())
    }
}
