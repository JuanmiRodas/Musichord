package com.music.bitchord

import com.music.bitchord.data.LocalLikes
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: a like of your file goes to its artist's song on YouTube Music, never to another's of that name. */
class LikeCreditTest {
    @Test fun `another artist's song or cover is refused`() {
        assertFalse(LocalLikes.credits("B'z", "Blu-BiLLioN"))
        assertFalse(LocalLikes.credits("Cass Elliot", "The Hit Crew"))
        assertFalse(LocalLikes.credits("ribbon", "Bregoffen"))
        assertFalse(LocalLikes.credits("Mai Kuraki (倉木麻衣)", "Manami Nishida"))
    }

    @Test fun `the same artist is found in either script and among several`() {
        assertTrue(LocalLikes.credits("Masami Okui (奥井雅美)", "Masami Okui"))
        assertTrue(LocalLikes.credits("Ushio Hashimoto (橋本潮)", "橋本潮"))
        assertTrue(LocalLikes.credits("SawanoHiroyuki[nZk]:Tielle", "SawanoHiroyuki[nZk]"))
        assertTrue(LocalLikes.credits("HYDE, MY FIRST STORY", "MY FIRST STORY"))
        assertTrue(LocalLikes.credits("ribbon", "Ribbon"))
    }
}
