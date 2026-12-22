package com.music.bitchord

import com.music.bitchord.data.LikedByArtist
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: whose songs an artist page's "Liked songs" row counts. */
class LikedByArtistTest {
    private fun by(credit: String, page: String) =
        LikedByArtist.isBy(Song(videoId = "x", title = "T", artist = credit, thumbnailUrl = null), page, null)

    @Test
    fun `a name counts in either order and either script`() {
        assertTrue(by("Some Singer (歌手名)", "Singer Some"))
        assertTrue(by("歌手名", "Some Singer (歌手名)"))
        assertTrue(by("Someone Else & Some Singer feat. Third", "Some Singer"))
        assertTrue(by("A Character (CV: Some Singer)", "Some Singer"))
    }

    @Test
    fun `a longer name that holds it is another artist`() {
        assertFalse(by("Secret Garden", "Garden"))
        assertFalse(by("Some Singer Band", "Some Singer"))
    }
}
