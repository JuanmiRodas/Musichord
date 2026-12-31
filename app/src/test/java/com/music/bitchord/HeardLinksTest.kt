package com.music.bitchord

import com.music.bitchord.data.sources.HeardLinks
import com.music.bitchord.data.sources.HeardLinks.Answer
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.smart.AudioCheck
import com.music.bitchord.playback.smart.AudioCheck.Verdict
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Random

/** A new take of a song has its title, its artist and its length: only you, or the ear, tell them apart. */
class HeardLinksTest {
    private val newTake = "umZHz06ndO4"
    private val firstTake = "q1x_z_CUFm4"
    private val dav = "webdav:https://ewebdav.pcloud.com/"
    private val oldFile = dav + "Music/BitChord/Nena%20Daconte%20-%20En%20Que%20Estrella%20Estara.flac"
    private val file = dav + "Biblioteca/Nena%20Daconte/2006/07%20-%20En%20Que%20Estrella%20Estara.m4a"
    private val saavn = "src:config::EeAp669K"
    private val recording = setOf(firstTake, file, saavn)

    private fun links(id: String): NotSame.Kin? =
        if (id in recording) NotSame.Kin("first", recording, isFile = id != firstTake) else null

    @Before fun setUp() = NotSame.clearForTest()
    @After fun tearDown() = NotSame.clearForTest()

    @Test fun `set apart from one copy, it is apart from every copy of that recording`() {
        NotSame.kinOf = ::links
        NotSame.add(newTake, firstTake)
        for (copy in recording) assertTrue(copy, NotSame.blocked(newTake, copy) && NotSame.blocked(copy, newTake))
        // However the address is written.
        assertTrue(NotSame.blocked(newTake, file.replace("%20-%20", " - ")))
        // The recording's own copies stay together.
        assertFalse(NotSame.blocked(firstTake, file))
        assertFalse(NotSame.blocked(file, saavn))
        assertFalse(NotSame.blocked(newTake, "AAAAAAAAAAA"))
    }

    @Test fun `a copy the links learn later is apart too`() {
        NotSame.add(newTake, firstTake)
        assertFalse(NotSame.blocked(newTake, file))
        NotSame.kinOf = ::links
        NotSame.widenAgain()
        assertTrue(NotSame.blocked(newTake, file))
    }

    @Test fun `an upload the links tie to the wrong file leaves alone`() {
        val all = recording + newTake
        NotSame.kinOf = { id -> if (id in all) NotSame.Kin("first", all, isFile = id == file || id == saavn) else null }
        NotSame.add(newTake, file)
        assertTrue(NotSame.blocked(newTake, saavn))
        assertTrue(NotSame.blocked(newTake, firstTake))
        assertFalse(NotSame.blocked(firstTake, file))
        assertFalse(NotSame.blocked(firstTake, saavn))
    }

    @Test fun `the mapping is told what was set apart`() {
        NotSame.add(newTake, firstTake)
        val pair = org.json.JSONObject(NotSame.export()).getJSONArray("pairs").getJSONObject(0)
        assertEquals(setOf(newTake, firstTake), setOf(pair.getString("a"), pair.getString("b")))
        assertEquals("hand", pair.getString("by"))
    }

    @Test fun `names and length alone never link`() {
        assertEquals(Answer.ASK, HeardLinks.weigh(null, false, 140, 141, sameRelease = false))
        assertEquals(Answer.NO, HeardLinks.weigh(null, false, 140, 144, sameRelease = false))
        assertEquals(Answer.NO, HeardLinks.weigh(null, false, 140, 144, sameRelease = true))
        assertEquals(Answer.YES, HeardLinks.weigh(null, false, 140, 143, sameRelease = true))
        assertEquals(Answer.YES, HeardLinks.weigh(Verdict.SAME, false, 140, 141, sameRelease = false))
        assertEquals(Answer.NO, HeardLinks.weigh(Verdict.DIFFERENT, true, 140, 140, sameRelease = true))
        assertEquals(Answer.NO, HeardLinks.weigh(Verdict.UNKNOWN, false, 140, 140, sameRelease = false))
        assertEquals(Answer.YES, HeardLinks.weigh(null, true, 140, 150, sameRelease = false))
    }

    @Test fun `the song looked for elsewhere says which one it is`() {
        assertEquals(newTake, TrackMatcher.targetOf(Song(newTake, "En qué estrella estará", "Nena Daconte", null)).songId)
    }

    private fun sound(seed: Long, seconds: Int): FloatArray {
        val r = Random(seed)
        return FloatArray((seconds * AudioCheck.PRINT_RATE).toInt()) { (r.nextGaussian() * 0.1).toFloat() }
    }
    private fun print(s: FloatArray) = AudioCheck.fingerprint(s, AudioCheck.PRINT_RATE)

    @Test fun `one recording is the same with other noise and a later start`() {
        val a = sound(1, 60)
        val hiss = sound(2, 60)
        val b = FloatArray(a.size - 9000) { a[it + 9000] * 0.7f + hiss[it] * 0.02f }
        assertEquals(Verdict.SAME, AudioCheck.compare(print(a), print(b))!!.what)
    }

    @Test fun `another recording is another`() {
        assertEquals(Verdict.DIFFERENT, AudioCheck.compare(print(sound(1, 60)), print(sound(3, 60)))!!.what)
    }

    @Test fun `alike as a whole but not for twenty seconds is not the same`() {
        val a = sound(1, 75)
        val sung = sound(4, 75)
        val from = (30 * AudioCheck.PRINT_RATE).toInt()
        val to = (52 * AudioCheck.PRINT_RATE).toInt()
        val b = FloatArray(a.size) { if (it in from until to) sung[it] else a[it] }
        val told = AudioCheck.compare(print(a), print(b))!!
        assertTrue(told.ber < 0.2)
        assertEquals(Verdict.UNKNOWN, told.what)
    }
}
