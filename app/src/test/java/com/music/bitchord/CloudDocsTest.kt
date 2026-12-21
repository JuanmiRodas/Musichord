package com.music.bitchord

import com.music.bitchord.data.library.CloudDocs
import com.music.bitchord.data.library.DocMerge
import org.junit.Assert.assertEquals
import org.junit.Test

/** BitChord Audio: which side wins, key by key, between the phone and the sync server. */
class CloudDocsTest {
    private fun agreed(vararg p: Pair<String, String>) = p.associate { (k, v) -> k to DocMerge.hash(v) }

    @Test fun `first time, everything here goes up`() {
        assertEquals(mapOf("a" to "1"), DocMerge.outgoing(mapOf("a" to "1"), emptyMap()))
    }

    @Test fun `a reinstall takes everything from the server`() {
        assertEquals(mapOf("a" to "1"), DocMerge.incoming(emptyMap(), emptyMap(), mapOf("a" to "1")))
    }

    @Test fun `only what changed or went is sent`() {
        val out = DocMerge.outgoing(mapOf("a" to "1", "b" to "new"), agreed("a" to "1", "b" to "2", "c" to "3"))
        assertEquals(mapOf("b" to "new", "c" to null), out)
    }

    @Test fun `a change made here isn't undone by an older one from there`() {
        assertEquals(emptyMap<String, String?>(), DocMerge.incoming(mapOf("a" to "mine"), agreed("a" to "1"), mapOf("a" to "theirs")))
        assertEquals(emptyMap<String, String?>(), DocMerge.incoming(emptyMap(), agreed("a" to "1"), mapOf("a" to "theirs")))
    }

    @Test fun `a change or removal from there is taken when nothing changed here`() {
        val r = DocMerge.incoming(mapOf("a" to "1", "b" to "2"), agreed("a" to "1", "b" to "2"), mapOf("a" to "9", "b" to null))
        assertEquals(mapOf("a" to "9", "b" to null), r)
    }

    @Test fun `what was just sent comes back as nothing new`() {
        assertEquals(emptyMap<String, String?>(), DocMerge.incoming(mapOf("a" to "1"), agreed("a" to "1"), mapOf("a" to "1")))
    }

    @Test fun `batches keep every entry and stay small`() {
        val all = (1..1200).map { "k$it" to "v" as String? } + (1..3).map { "big$it" to "x".repeat(800_000) }
        val b = CloudDocs.batches(all)
        assertEquals(all, b.flatten())
        assert(b.all { it.size <= 500 })
    }
}
