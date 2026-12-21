package com.music.bitchord

import com.music.bitchord.data.library.DocMerge
import com.music.bitchord.data.library.PrefText
import com.music.bitchord.data.library.Waiting
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** BitChord Audio: settings by the key — what comes from the server waits for the next start. */
class PrefsDocsTest {
    @Test fun `a value and its type come back as they were`() {
        for (v in listOf<Any>("a:b", "", true, 7, 7L, 1.35f, setOf("b", "a"))) assertEquals(v, PrefText.value(PrefText.of(v)!!))
        assertEquals(PrefText.of(setOf("b", "a")), PrefText.of(linkedSetOf("a", "b")))
        assertEquals(null, PrefText.value("i:x"))
    }

    @Test fun `what waits counts as here already, so the old value isn't sent back`() {
        val here = mapOf("theme" to "s:dark", "size" to "i:1")
        val w = Waiting().apply { add(mapOf("theme" to "s:light", "new" to "b:true", "size" to null), here) }
        assertEquals(mapOf("theme" to "s:light", "new" to "b:true"), w.over(here))
        val agreed = mapOf("theme" to DocMerge.hash("s:light"), "new" to DocMerge.hash("b:true"))
        assertEquals(emptyMap<String, String?>(), DocMerge.outgoing(w.over(here), agreed))
    }

    @Test fun `changed here meanwhile, it keeps the change made here`() {
        val w = Waiting().apply { add(mapOf("theme" to "s:light", "size" to "i:3"), mapOf("theme" to "s:dark", "size" to "i:1")) }
        val now = mapOf("theme" to "s:black", "size" to "i:1")
        assertEquals(mapOf("size" to "i:3"), w.stillGood(now))
        assertEquals(mapOf("theme" to "s:black", "size" to "i:3"), w.over(now))
    }

    @Test fun `it is kept on disk until then`() {
        val f = File.createTempFile("waiting", ".next")
        try {
            val here = mapOf("a" to "s:1", "b" to "s:2")
            Waiting().apply { add(mapOf("a" to null, "c" to "s:3"), here) }.save(f)
            assertEquals(mapOf("a" to null, "c" to "s:3"), Waiting.load(f).stillGood(here))
            Waiting.load(f).apply { add(mapOf("a" to "s:1", "c" to null), here) }.save(f)
            assertEquals(false, f.exists())
        } finally { f.delete() }
    }
}
