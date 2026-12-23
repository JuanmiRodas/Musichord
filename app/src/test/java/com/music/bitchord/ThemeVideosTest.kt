package com.music.bitchord

import com.music.bitchord.data.catalog.ThemeVideos
import com.music.bitchord.data.video.AnimeThemes
import com.music.bitchord.data.video.VideoRef
import org.junit.Assert.assertEquals
import org.junit.Test

/** BitChord Audio: a linked opening is the same reference as one found or chosen by hand. */
class ThemeVideosTest {
    @Test fun `a file's name is its reference, kept and read back`() {
        val ref = ThemeVideos.refOf("Pokemon-OP1.webm")
        assertEquals("https://v.animethemes.moe/Pokemon-OP1.webm", AnimeThemes.videoOf(ref.id))
        assertEquals("https://a.animethemes.moe/Pokemon-OP1.ogg", AnimeThemes.audioOf(ref.id))
        assertEquals("at:Pokemon-OP1.webm", ref.key)
        assertEquals(ref, VideoRef.decode(ref.encode()))
    }

    @Test
    fun aSongWithoutAFileGoesByItsYouTubeId() {
        assertEquals("abc-1", ThemeVideos.keyOf("bc:ABC-1"))
        assertEquals("ytm:aB3_dE6-hI9", ThemeVideos.keyOf("ytm:aB3_dE6-hI9"))
    }
}
