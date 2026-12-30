package com.music.bitchord

import com.music.bitchord.data.catalog.ThemeEdits
import com.music.bitchord.data.catalog.ThemeEdits.Key
import com.music.bitchord.data.catalog.ThemeEdits.Op
import com.music.bitchord.data.catalog.ThemeEdits.Step
import org.junit.Assert.assertEquals
import org.junit.Test

/** BitChord Audio: the openings and endings changed in the app, over what the catalog lists. */
class ThemeEditsTest {

    private val shows = listOf("s1", "s2", "s3")
    private val base = listOf(Key("s1", "OP1", "a"), Key("s1", "OP2", "b"), Key("s3", "OP1", "c"))

    private fun set(from: Key, to: Key) = Step(Op.SET, from, to)
    private fun add(e: Key) = Step(Op.ADD, e, e)
    private fun remove(e: Key) = Step<Key>(Op.REMOVE, e, null)
    private fun apply(vararg steps: Step<Key>, on: List<Key> = base) = ThemeEdits.apply(on, steps.toList(), shows) { it }

    @Test fun aSongReplacedKeepsItsPlace() =
        assertEquals(listOf(base[0], Key("s1", "OP2", "x"), base[2]), apply(set(base[1], Key("s1", "OP2", "x"))))

    @Test fun replacedAgainAfterTheCatalogChangedItsRecording() =
        assertEquals(Key("s1", "OP2", "x"), apply(set(Key("s1", "OP2", "old"), Key("s1", "OP2", "x")))[1])

    @Test fun addedInItsSeasonAndByNumber() {
        assertEquals(listOf(base[0], base[1], Key("s1", "OP3", "n"), base[2]), apply(add(Key("s1", "OP3", "n"))))
        // A season with no songs yet goes where the page has it.
        assertEquals(Key("s2", "OP1", "n"), apply(add(Key("s2", "OP1", "n")))[2])
        assertEquals(Key(null, "ED1", "n"), apply(add(Key(null, "ED1", "n")), on = emptyList()).single())
    }

    @Test fun removingLeavesTheOtherNumbersAlone() =
        assertEquals(listOf(base[1], base[2]), apply(remove(base[0])))

    @Test fun appliedTwiceChangesNothing() {
        val steps = arrayOf(set(base[1], Key("s1", "OP2", "x")), add(Key("s2", "OP1", "n")), remove(base[0]), set(base[2], Key("s3", "OP4", "c")))
        val once = apply(*steps)
        assertEquals(once, apply(*steps, on = once))
    }

    @Test fun whatTheAppFindsNeverTakesAPlace() {
        val found = Key("s1", "OP2", "theme:x")
        assertEquals(base, apply(Step(Op.ADD, found, found, auto = true)))
        // Its song, found later: only if it is still there as it was.
        assertEquals(base, apply(Step(Op.SET, found, Key("s1", "OP2", "y"), auto = true)))
        val op3 = Key("s1", "OP3", "theme:x")
        val song = Key("s1", "OP3", "y")
        assertEquals(song, apply(Step(Op.ADD, op3, op3, auto = true), Step(Op.SET, op3, song, auto = true))[2])
    }

    @Test fun undoneIsAsItWas() {
        val x = Key("s1", "OP2", "x")
        assertEquals(base, apply(set(base[1], x), set(x, base[1])))
        assertEquals(base, apply(remove(base[1]), add(base[1])))
        assertEquals(base, apply(remove(base[0]), add(base[0])))
    }

    @Test fun nextNumberCountsItsKindOnly() {
        assertEquals(3, ThemeEdits.nextNumber("OP", listOf("OP1", "OP2", "ED7", "Theme", null)))
        assertEquals(1, ThemeEdits.nextNumber("ED", listOf("OP1")))
    }

    @Test fun folderNames() {
        assertEquals("ufo-baby", ThemeEdits.slug("UFO Baby!", emptySet()))
        assertEquals("pokemon-2", ThemeEdits.slug("Pokémon", setOf("pokemon")))
        assertEquals("serie", ThemeEdits.slug("だぁ!だぁ!だぁ!", emptySet()))
    }

    /** Every song of a film is "Theme": without its recording there, nobody else's place is taken. */
    @Test fun aFilmsSongIsOnlyChangedByItsRecording() {
        val films = listOf(Key("f1", "Theme", "a"), Key("f1", "Theme", "b"))
        fun on(key: Key, op: Op, to: Key? = null, base: List<Key> = films) = ThemeEdits.apply(base, listOf(Step(op, key, to)), listOf("f1"), exact = true) { it }
        assertEquals(films, on(Key("f1", "Theme", "gone"), Op.SET, Key("f1", "Theme", "new")))
        assertEquals(listOf(films[0], Key("f1", "Theme", "new")), on(films[1], Op.SET, Key("f1", "Theme", "new")))
        assertEquals(listOf(films[0], films[0]), on(films[0], Op.REMOVE, base = listOf(films[0], films[0])))
        assertEquals(films + Key("f1", "Theme", "c"), on(Key("f1", "Theme", "c"), Op.ADD, Key("f1", "Theme", "c")))
    }
}
