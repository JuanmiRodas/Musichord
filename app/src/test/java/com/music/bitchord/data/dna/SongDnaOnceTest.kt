package com.music.bitchord.data.dna

import com.music.bitchord.data.dna.SongDna.Credit
import com.music.bitchord.data.dna.SongDna.Dna
import com.music.bitchord.data.dna.SongDna.Fact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: at night a song is looked up once; what is said about it is renewed apart. */
class SongDnaOnceTest {
    private val year = 365L * 24 * 60 * 60_000
    private val known = Dna(
        "k", "T", "A", fetchedAt = 1_000, label = "L", credits = listOf(Credit("Composer", "Yuki", "MusicBrainz")),
        facts = listOf(Fact("what Genius said of it", "Genius", null), Fact("what Wikipedia said of it", "Wikipedia", null)),
    )

    @Test fun foundOrNotItIsAskedOnce() {
        assertTrue(SongDna.nightUntil(known) > 50 * year)
        assertTrue(SongDna.nightUntil(Dna("k", "T", "A", 1_000)) > 50 * year)
    }

    @Test fun whoDidntAnswerIsAskedThreeTimesMore() {
        for (tries in 0..2) assertTrue(SongDna.nightUntil(known.copy(failed = listOf("Genius"), tries = tries)) < year)
        assertTrue(SongDna.nightUntil(known.copy(failed = listOf("Genius"), tries = 3)) > 50 * year)
    }

    @Test fun onlyWhatIsSaidChanges() {
        val now = SongDna.aboutAgain(known, Dna("k", "T", "A", 9_000, label = "Other", facts = listOf(Fact("what Genius says now", "Genius", null))))
        assertEquals(listOf("what Genius says now", "what Wikipedia said of it"), now.facts.map { it.text })
        assertEquals("L", now.label)
        assertEquals(known.credits, now.credits)
        assertEquals(9_000, now.fetchedAt)
        val nobody = Dna("k", "T", "A", 9_000, failed = listOf("YouTube Music", "Genius", "Last.fm", "Wikipedia"))
        assertSame(known, SongDna.aboutAgain(known, nobody))
    }

    @Test fun entriesOfTheEarlierRuleAreHeldToTodays() {
        assertFalse(due(until = 100, now = 500) { Long.MAX_VALUE })
        assertTrue(due(until = 100, now = 500) { 400 })
        assertFalse(due(until = 900, now = 500) { error("not opened while it stands") })
        assertTrue("never looked up", due(until = 0, now = 500) { Long.MAX_VALUE })
    }
}
