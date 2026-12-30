package com.music.bitchord

import com.music.bitchord.data.library.LikeLedger
import com.music.bitchord.data.library.LikeLedger.Entry
import com.music.bitchord.data.library.LikeLedger.Info
import com.music.bitchord.data.library.LikeLedger.Seed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

/** BitChord Audio: the one list of likes — nothing un-liked comes back and nothing liked is lost. */
class LikeLedgerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sep(a: Entry, b: Entry) = a.info.title.isNotEmpty() && b.info.title.isNotEmpty() && ("live" in a.info.title) != ("live" in b.info.title)
    private fun same(e: Entry, i: Info) = e.info.title == i.title && e.info.seconds != null && e.info.seconds == i.seconds
    private fun ledger(f: File? = null) = LikeLedger(f, ::sep, ::same)
    private fun yt(id: String) = id.startsWith("y")

    @Test fun `the latest change wins in any order`() {
        val ops = listOf(Triple(true, 10L, "phone"), Triple(false, 20L, "mac"), Triple(true, 30L, "phone"), Triple(false, 25L, "mac"))
        repeat(24) { seed ->
            val l = ledger()
            ops.shuffled(Random(seed)).forEach { (like, at, by) -> l.change(like, at, by, listOf("f1", "y1")) }
            assertTrue(l.isLiked("y1")); assertEquals(30L, l.entryOf("f1")!!.at)
        }
    }

    private val min = 60_000L

    @Test fun `a song gone from YouTube's first page was un-liked there, never many at once`() {
        val l = ledger()
        val all = (1..30).map { "y$it" to Info("t$it") }
        l.youtubeListed(all, whole = true, since = min)
        // Not asked about, not missing: a page only shows the newest.
        assertTrue(l.youtubeListed(all.take(10), whole = false, since = 100 * min).unlikes.isEmpty())
        val r = l.youtubeListed(all.take(10) - all[3], whole = false, since = 101 * min, missing = listOf("y4"))
        assertEquals(listOf("y4"), r.unlikes.map { it.key }); assertFalse(l.isLiked("y4"))
        assertTrue("nothing to tell YouTube", l.forYouTube(::yt).isEmpty())
        val many = l.youtubeListed(emptyList(), whole = false, since = 102 * min, missing = all.take(10).map { it.first })
        assertTrue(many.unlikes.isEmpty()); assertTrue(l.isLiked("y1"))
    }

    @Test fun `a song gone from the list stays liked until YouTube is asked`() {
        val l = ledger()
        val all = (1..30).map { "y$it" to Info("t$it") }
        l.youtubeListed(all, whole = true, since = min)
        val r = l.youtubeListed(all.drop(2), whole = true, since = 100 * min, ask = true)
        assertTrue(r.unlikes.isEmpty()); assertEquals(listOf("y1", "y2"), r.doubted.map { it.key })
        assertTrue(l.isLiked("y1")); assertTrue("not liked again there meanwhile", l.forYouTube(::yt).isEmpty())
        assertEquals(null, l.youtubeSays(r.doubted[0], true, 100 * min))
        assertEquals("y2", l.youtubeSays(r.doubted[1], false, 100 * min)!!.key)
        assertTrue(l.isLiked("y1")); assertFalse(l.isLiked("y2")); assertTrue(l.forYouTube(::yt).isEmpty())
        assertTrue("answered: not asked every night", l.youtubeListed(all.drop(2), whole = true, since = 200 * min, ask = true).doubted.isEmpty())
        val x = l.youtubeListed(all.drop(2) - all[20], whole = true, since = 250 * min, ask = true).doubted.single()
        l.lostThere(x); assertEquals(mapOf("y21" to true), l.forYouTube(::yt)); l.youtubeTold("y21", true)
        // Something done to it while YouTube was asked wins.
        val d = l.youtubeListed(all.drop(3), whole = true, since = 300 * min, ask = true).doubted.single()
        l.change(true, 301 * min, "phone", listOf("y3"))
        assertEquals(null, l.youtubeSays(d, false, 300 * min)); assertTrue(l.isLiked("y3"))
    }

    @Test fun `another version of a song liked already is not a new like`() {
        val l = ledger()
        l.youtubeListed(listOf("y1" to Info("a")), whole = false, since = 100 * min)
        assertTrue(l.likedThere("y1", 0L, "youtube"))
        l.listedAgain("y1")
        assertFalse(l.likedThere("y1", 0L, "youtube")); assertTrue(l.isLiked("y1"))
    }

    @Test fun `only a like given on YouTube is a new one from there`() {
        val l = ledger()
        l.change(true, 10 * min, "phone", listOf("f1"))
        l.move("f1", "y1") // liked on YouTube by the app, at night
        l.begin(listOf(Seed(listOf("y2"), 0L, Info("old"))), emptyList())
        l.youtubeListed(listOf("y1" to Info("a"), "y2" to Info("old"), "y3" to Info("new")), whole = false, since = 100 * min)
        assertFalse(l.likedThere("y1", 0L, "youtube"))
        assertFalse(l.likedThere("y2", 0L, "youtube"))
        assertTrue(l.likedThere("y3", 50 * min, "youtube"))
        assertFalse("seen there long ago", l.likedThere("y3", 200 * min, "youtube"))
        assertTrue("not in the list yet", l.likedThere("y4", 0L, "youtube"))
    }

    @Test fun `a like just made or never listed isn't taken as un-liked when the page lacks it`() {
        val l = ledger()
        l.change(true, 100 * min, "phone", listOf("y1"))
        l.youtubeTold("y1", true)
        assertTrue(l.youtubeListed(listOf("y9" to Info("z")), whole = false, since = 200 * min, missing = listOf("y1")).unlikes.isEmpty())
        l.youtubeListed(listOf("y1" to Info("a")), whole = false, since = 201 * min)
        l.change(true, 210 * min, "phone", listOf("y1"))
        assertTrue(l.youtubeListed(listOf("y9" to Info("z")), whole = false, since = 211 * min, missing = listOf("y1")).unlikes.isEmpty())
        assertTrue(l.isLiked("y1"))
    }

    @Test fun `liked again on YouTube comes back, still listed there doesn't`() {
        val f = File(tmp.root, "again")
        var l = ledger(f)
        val rest = (1..60).map { "y$it" to Info("t$it") }
        l.youtubeListed(listOf("y0" to Info("a")) + rest, whole = true, since = min)
        l.change(false, 100 * min, "phone", listOf("y0"))
        l.youtubeTold("y0", false)
        // Slow to leave the list: told again, not liked again.
        assertTrue(l.youtubeListed(listOf("y0" to Info("a")) + rest, whole = false, since = 120 * min).likes.isEmpty())
        assertEquals(mapOf("y0" to false), l.forYouTube(::yt))
        l.youtubeTold("y0", false)
        l.youtubeListed(rest, whole = false, since = 130 * min)
        l = ledger(f)
        // Deep in the list it is the old like, not a new one.
        assertTrue(l.youtubeListed(rest + ("y0" to Info("a")), whole = false, since = 140 * min).likes.isEmpty())
        l.youtubeTold("y0", false)
        val r = l.youtubeListed(listOf("y0" to Info("a")) + rest, whole = false, since = 150 * min)
        assertEquals("y0", r.likes.single().key); assertTrue(l.isLiked("y0"))
        assertTrue(l.forYouTube(::yt).isEmpty())
    }

    @Test fun `two recordings made one entry are put apart with the like of each`() {
        val f = File(tmp.root, "apart")
        val l = ledger(f)
        l.youtubeListed(listOf("y1" to Info("theme")), whole = true, since = 5)
        l.link("y1", "f2"); l.link("y1", "y2")
        l.change(true, 50, "phone", listOf("f2"))
        val other = l.split("f2", setOf("f2", "y2"))!!
        assertTrue(other.liked); assertEquals(setOf("f2"), other.on); assertEquals(50L, other.at)
        for (x in listOf(l, ledger(f))) {
            assertEquals(setOf("y1"), x.entryOf("y1")!!.ids); assertTrue(x.isLiked("y1"))
            assertEquals(mapOf("y2" to true), x.forYouTube(::yt))
        }
        l.change(false, 60, "phone", listOf("f2"))
        assertTrue(l.isLiked("y1")); assertFalse(l.isLiked("y2"))
        assertNull(l.split("y1", setOf("y1")))
    }

    @Test fun `an id moved to another recording takes along only the likes it held`() {
        val l = ledger()
        l.youtubeListed(listOf("y1" to Info("theme")), whole = true, since = 5)
        l.link("y1", "f1"); l.link("y1", "f2"); l.link("y1", "yMoved")
        l.change(true, 50, "phone", listOf("f2"))
        // The file liked, tied by mistake; the moved id never held a like and isn't sent to YouTube.
        l.split("f2", setOf("f2"), Info("theme 2009"))
        assertTrue(l.isLiked("f2")); assertTrue(l.isLiked("y1")); assertTrue(l.forYouTube(::yt).isEmpty())
        // Out of a liked entry with no like of its own: unknown, not un-liked.
        assertNull(l.split("y1", setOf("f1")))
        assertNull(l.entryOf("f1")); assertTrue(l.isLiked("y1"))
    }

    @Test fun `an old un-like that arrives late doesn't undo a later like`() {
        val l = ledger()
        l.change(true, 100, "phone", listOf("f1"))
        assertNull(l.change(false, 50, "mac", listOf("f1")))
        assertTrue(l.isLiked("f1"))
        // And a like from another device keeps its own date.
        l.change(true, 40, "mac", listOf("f2"))
        assertEquals(40L, l.entryOf("f2")!!.at)
    }

    @Test fun `a like without connection waits for YouTube, and so does an un-like`() {
        val l = ledger()
        l.youtubeListed(listOf("y1" to Info("a")), whole = true, since = 5)
        l.change(true, 10, "phone", listOf("y2"))
        l.change(false, 11, "phone", listOf("y1"))
        assertEquals(mapOf("y1" to false, "y2" to true), l.forYouTube(::yt))
        l.youtubeTold("y2", true); l.youtubeTold("y1", false)
        assertTrue(l.forYouTube(::yt).isEmpty())
    }

    @Test fun `a like YouTube takes and never lists stays, and is told once`() {
        val f = File(tmp.root, "told.jsonl")
        val l = ledger(f)
        l.youtubeListed(listOf("y1" to Info("a")), whole = true, since = 5)
        l.change(true, 10, "phone", listOf("y2"))
        l.youtubeTold("y2", true)
        val r = ledger(f).youtubeListed(listOf("y1" to Info("a")), whole = true, since = 99)
        assertTrue(r.unlikes.isEmpty())
        val again = ledger(f)
        assertTrue(again.isLiked("y2")); assertTrue(again.forYouTube(::yt).isEmpty())
        // Listed once and then gone: un-liked there.
        again.youtubeListed(listOf("y1" to Info("a"), "y2" to Info("b")), whole = true, since = 100)
        assertEquals(1, again.youtubeListed(listOf("y1" to Info("a")), whole = true, since = 101).unlikes.size)
        assertFalse(again.isLiked("y2"))
    }

    @Test fun `a file that counted told as listed un-likes nothing the first time`() {
        val f = File(tmp.root, "old.jsonl")
        f.writeText("""{"put":[{"k":"y1","ids":["y1"],"on":["y1"],"yt":["y1"],"like":true,"at":3,"by":"phone","t":"a"},{"k":"y2","ids":["y2"],"on":["y2"],"yt":["y2"],"like":true,"at":4,"by":"phone","t":"b"}]}""" + "\n" + """{"walked":5}""" + "\n")
        assertTrue(ledger(f).youtubeListed(listOf("y1" to Info("a")), whole = true, since = 99).unlikes.isEmpty())
        val l = ledger(f)
        assertTrue(l.isLiked("y2")); assertTrue(l.forYouTube(::yt).isEmpty())
        assertEquals("y1", l.youtubeListed(emptyList(), whole = true, since = 200).unlikes.single().key)
    }

    @Test fun `YouTube listing an un-liked song doesn't bring it back, and it is told again`() {
        val l = ledger()
        l.change(false, 10, "phone", listOf("y1"))
        l.youtubeListed(listOf("y1" to Info("a")), whole = true, since = 99)
        assertFalse(l.isLiked("y1"))
        assertEquals(mapOf("y1" to false), l.forYouTube(::yt))
    }

    @Test fun `un-liked on YouTube counts only from its whole list, once it had it`() {
        val l = ledger()
        val all = (1..60).map { "y$it" to Info("s$it") }
        l.change(true, 1, "phone", listOf("f0"))
        l.change(true, 1, "phone", listOf("y100"))
        l.youtubeListed(all, whole = true, since = 10)
        l.youtubeListed(all.take(5), whole = false, since = 20)
        assertTrue(l.isLiked("y60"))
        l.change(true, 31, "phone", listOf("y200")) // Liked while the list was being read.
        val r = l.youtubeListed(all.drop(1), whole = true, since = 30)
        assertEquals(listOf("y1"), r.unlikes.map { it.key })
        assertTrue(l.isLiked("f0") && l.isLiked("y100") && l.isLiked("y200") && l.isLiked("y2"))
    }

    @Test fun `half the list missing is YouTube failing, not you`() {
        val l = ledger()
        val all = (1..200).map { "y$it" to Info("s$it") }
        l.youtubeListed(all, whole = true, since = 10)
        val r = l.youtubeListed(all.take(100), whole = true, since = 20)
        assertEquals(100, r.held.size)
        assertEquals(200, l.all().count { it.liked })
        // Read whole again, nothing had happened.
        assertTrue(l.youtubeListed(all, whole = true, since = 30).let { it.unlikes.isEmpty() && it.held.isEmpty() && it.likes.isEmpty() })
        assertTrue(l.forYouTube(::yt).isEmpty())
    }

    @Test fun `a YouTube id that changed is the same song, liked or not`() {
        val l = ledger()
        l.change(true, 10, "phone", listOf("y1"), Info("a", seconds = 100))
        l.change(false, 10, "phone", listOf("y2"), Info("b", seconds = 200))
        val r = l.youtubeListed(listOf("y1new" to Info("a", seconds = 100), "y2new" to Info("b", seconds = 200)), whole = true, since = 50)
        assertTrue(r.likes.isEmpty() && r.unlikes.isEmpty())
        assertEquals(2, l.all().size)
        assertTrue(l.isLiked("y1new")); assertFalse(l.isLiked("y2new"))
        assertEquals(mapOf("y2new" to false), l.forYouTube(::yt))
    }

    @Test fun `your file liked after YouTube's new id of it is the same song`() {
        val l = ledger()
        l.youtubeListed(listOf("y1new" to Info("a", seconds = 100)), whole = true, since = 5)
        l.change(false, 10, "phone", listOf("f1", "y1"), Info("a", seconds = 100))
        assertEquals(1, l.all().size)
        assertEquals(mapOf("y1new" to false), l.forYouTube(::yt))
    }

    @Test fun `a live one stays apart from the studio song, whatever ties them`() {
        val l = ledger()
        l.change(true, 10, "phone", listOf("y1", "f1"), Info("a"))
        l.change(true, 11, "phone", listOf("y2", "f1"), Info("a live"))
        l.link("y1", "y2")
        l.change(false, 12, "phone", listOf("y2"))
        assertTrue(l.isLiked("y1") && l.isLiked("f1")); assertFalse(l.isLiked("y2"))
    }

    @Test fun `a version replaced by your file is taken off YouTube, the song stays liked`() {
        val l = ledger()
        l.youtubeListed(listOf("y1" to Info("a")), whole = true, since = 5)
        l.link("y1", "f1")
        l.change(true, 10, "import", listOf("f1"))
        l.drop("y1", 11, "import")
        assertTrue(l.isLiked("f1"))
        assertEquals(mapOf("y1" to false), l.forYouTube(::yt))
        // The only copy of its song: the like goes.
        l.change(true, 10, "phone", listOf("y9")); l.drop("y9", 12, "phone")
        assertFalse(l.isLiked("y9"))
    }

    @Test fun `a video changed for its song, and put back`() {
        val l = ledger()
        l.youtubeListed(listOf("yv" to Info("a")), whole = true, since = 5)
        l.move("yv", "ys", refused = true)
        assertEquals(mapOf("yv" to false, "ys" to true), l.forYouTube(::yt))
        l.youtubeTold("yv", false); l.youtubeTold("ys", true)
        l.allow("yv"); l.move("ys", "yv", refused = true)
        assertEquals(mapOf("ys" to false, "yv" to true), l.forYouTube(::yt))
    }

    @Test fun `a file that moved keeps its like, its date and its un-like`() {
        val l = ledger()
        l.change(true, 10, "phone", listOf("f1")); l.move("f1", "f2")
        assertEquals(setOf("f2"), l.entryOf("f2")!!.on); assertEquals(10L, l.entryOf("f2")!!.at)
        l.change(false, 20, "phone", listOf("f2")); l.move("f2", "f3")
        assertFalse(l.isLiked("f3"))
    }

    @Test fun `the likes there were are taken as they were`() {
        val f = File(tmp.root, "likes.jsonl")
        ledger(f).begin(
            liked = listOf(Seed(listOf("y1", "f1"), 0, Info("a")), Seed(listOf("f1", "y1"), 7, Info("a")), Seed(listOf("f2", "y2"), 5, Info("b"))),
            // y2 un-liked later than f2 was liked: replaced by it, not the song un-liked.
            unliked = listOf(Seed(listOf("y2", "f2"), 900, Info("b")), Seed(listOf("y3"), 800, Info())),
        )
        val l = ledger(f)
        assertEquals(3, l.all().size)
        assertTrue(l.isLiked("y1") && l.isLiked("f2")); assertFalse(l.isLiked("y3"))
        assertEquals(setOf("y2"), l.entryOf("f2")!!.off)
        assertEquals(setOf("y1", "f1"), l.entryOf("y1")!!.on)
    }

    @Test fun `killed at any point of a write, only that change is missing`() {
        val f = File(tmp.root, "likes.jsonl")
        val rnd = Random(4)
        val l = ledger(f)
        val at = ArrayList<Long>(); val states = ArrayList<Set<Entry>>()
        at += 0L; states += emptySet<Entry>()
        for (i in 1..120) {
            val n = rnd.nextInt(12)
            when (rnd.nextInt(4)) {
                0 -> l.link("f$n", "y$n")
                1 -> l.move("f$n", "g$n")
                else -> l.change(rnd.nextBoolean(), i.toLong(), "phone", listOf(if (rnd.nextBoolean()) "f$n" else "y$n"), Info("ñ日本 $n"))
            }
            if (f.length() == at.last()) continue
            at += f.length(); states += l.all().toSet()
        }
        val bytes = f.readBytes()
        for (k in 0 until at.size - 1) for (cut in listOf(at[k], at[k] + 1, (at[k] + at[k + 1]) / 2, at[k + 1] - 1)) {
            val broken = File(tmp.root, "broken.jsonl").apply { writeBytes(bytes.copyOf(cut.toInt())) }
            val back = ledger(broken)
            assertEquals(states[k], back.all().toSet())
            // And what is done next is kept, not glued to the broken line.
            back.change(true, 9_999, "phone", listOf("new"))
            assertEquals(back.all().toSet(), ledger(broken).all().toSet())
        }
        // Killed while rewriting: the copy aside is ignored.
        File(tmp.root, "likes.jsonl.tmp").writeText("{\"put\":[{\"k\"")
        assertEquals(states.last(), ledger(f).all().toSet())
    }

    @Test fun `the file is rewritten before it grows for ever`() {
        val f = File(tmp.root, "likes.jsonl")
        val l = ledger(f)
        for (i in 1..2_500) l.change(i % 2 == 0, i.toLong(), "phone", listOf("y1"))
        assertTrue(f.readLines().size < 2_100)
        assertEquals(l.all(), ledger(f).all())
    }

    /** The server's document as CloudDocs keeps it with a dated store. */
    private class Doc { val values = LinkedHashMap<String, Pair<Int, String>>(); var seq = 0 }
    private class End(val ledger: LikeLedger) {
        val agreed = HashMap<String, String>(); var cursor = 0
        fun sync(doc: Doc): Int {
            val remote = doc.values.filterValues { it.first > cursor }.mapValues { it.value.second }
            cursor = doc.seq
            val here = ledger.document()
            agreed += remote
            ledger.takeDocument(remote.filter { (k, v) -> here[k] != v }.values)
            val out = ledger.document().filter { (k, v) -> agreed[k] != v }
            for ((k, v) in out) { doc.values[k] = ++doc.seq to v; agreed[k] = v }
            return out.size
        }
    }

    @Test fun `through the server's document, two devices and a new one end the same`() {
        for (seed in 1..60) {
            val rnd = Random(seed)
            val doc = Doc()
            val ends = List(2) { End(ledger()) }
            val truth = HashMap<Int, Pair<Long, Boolean>>()
            for (at in 1L..120L) {
                val i = rnd.nextInt(12)
                val like = rnd.nextBoolean()
                val end = ends[rnd.nextInt(2)]
                val ids = listOf("f$i", "y$i").shuffled(rnd)
                end.ledger.change(like, at, "d", ids, Info(if (rnd.nextBoolean()) "s$i" else "S$i", seconds = 100 * i))
                truth[i] = at to like
                if (rnd.nextInt(8) == 0) end.sync(doc)
            }
            repeat(4) { ends.forEach { it.sync(doc) } }
            // Nothing left to say: they don't send each other the same for ever.
            assertEquals("seed $seed", 0, ends.sumOf { it.sync(doc) })
            val fresh = End(ledger()).also { it.sync(doc) }
            for (e in ends + fresh) for ((i, t) in truth) {
                assertEquals("seed $seed: $i", t.second, e.ledger.isLiked("f$i"))
                assertEquals("seed $seed: $i", t.first, e.ledger.entryOf("y$i")!!.at)
            }
        }
    }

    @Test fun `a reinstall's undated likes give way to the server's dates`() {
        val old = ledger().apply { change(false, 50, "phone", listOf("y1")); change(true, 60, "phone", listOf("f2")) }
        val new = ledger().apply { begin(listOf(Seed(listOf("y1"), 0, Info("a"), listed = true)), emptyList()) }
        new.takeDocument(old.document().values)
        assertFalse(new.isLiked("y1")); assertTrue(new.isLiked("f2"))
        assertEquals(mapOf("y1" to false), new.forYouTube(::yt))
    }

    @Test fun `likes of before are told to YouTube only once its list was read`() {
        val l = ledger()
        l.begin(listOf(Seed(listOf("f1", "y1"), 5, Info("a")), Seed(listOf("y2"), 0, Info("b"), listed = true)), emptyList())
        assertTrue(l.forYouTube(::yt).isEmpty())
        // y2 was un-liked on YouTube since its list was last read: it isn't liked there again.
        l.youtubeListed(emptyList(), whole = true, since = 100)
        assertFalse(l.isLiked("y2"))
        assertEquals(mapOf("y1" to true), l.forYouTube(::yt))
    }

    @Test fun `YouTube's new id of a song is known by the links, whatever it is called there`() {
        val kin = mapOf("y1b" to listOf("f1", "y1"), "y2b" to listOf("y2"), "y3b" to listOf("y3"))
        val l = LikeLedger(null, ::sep, ::same) { id, _ -> kin[id].orEmpty() }
        l.change(true, 10, "phone", listOf("f1", "y1"), Info("One", "x", seconds = 100))
        l.change(false, 20, "phone", listOf("y2"), Info("Two", "x", seconds = 90))
        l.change(true, 30, "phone", listOf("y3"), Info("Three", "x", seconds = 80))
        val r = l.youtubeListed(
            listOf("y1b" to Info("\u4e00", "z", seconds = 104), "y2b" to Info("\u4e8c"), "y3b" to Info("Three (live)")), whole = true, since = 40,
        )
        // Not new likes: one stays liked, the other stays un-liked. A live tied by mistake is its own.
        assertEquals(listOf("Three (live)"), r.likes.map { it.info.title })
        assertEquals(l.entryOf("f1"), l.entryOf("y1b")); assertTrue(l.isLiked("y1b"))
        assertFalse(l.isLiked("y2b")); assertEquals(l.entryOf("y2"), l.entryOf("y2b"))
    }

    @Test fun `a like is kept under its recording's own id, and two are never made one by it`() {
        val f = File(tmp.root, "own")
        val l = ledger(f)
        l.change(true, 10, "phone", listOf("f1", "y1"), Info("One"))
        l.change(true, 20, "phone", listOf("f2"), Info("Two"))
        assertTrue(l.called("f1", "own-1")); assertFalse(l.called("y1", "own-1")); assertFalse(l.called("f2", "own-1"))
        l.move("f1", "f1-renamed")
        for (b in listOf(l, ledger(f))) {
            assertEquals("own-1", b.entryOf("f1-renamed")!!.key); assertEquals(10L, b.entryOf("y1")!!.at)
            assertEquals(2, b.all().count { it.liked })
        }
        // A device that has it under its old name still knows it as the same one.
        val other = ledger().apply { change(true, 5, "mac", listOf("f1"), Info("One")); takeDocument(l.document().values) }
        assertEquals(2, other.all().count { it.liked }); assertEquals(10L, other.entryOf("f1")!!.at)
    }

    // ── Phone, Mac, server and YouTube, each on and off as it likes ─────────

    private class Op(val like: Boolean, val at: Long, val by: String, val ids: List<String>, val info: Info)

    private inner class Device(val name: String, val file: File, val links: (String) -> List<String>) {
        /** Files renamed that it wasn't told of yet. */
        val renamed = ArrayList<Pair<String, String>>()
        fun follow() { renamed.forEach { (old, new) -> ledger.move(old, new) }; renamed.clear() }
        var ledger = open()
        fun open() = LikeLedger(file, ::sep, ::same) { id, _ -> links(id) }
        val pending = ArrayList<Op>()
        var cursor = 0
        fun note(e: Entry, by: String = name) { pending += Op(e.liked, e.at, by, (e.on + e.ids).toList(), e.info) }
        fun sync(server: ArrayList<Op>) {
            server += pending; pending.clear()
            // Now and then the same page twice, or a page out of order.
            server.subList(cursor, server.size).toList().shuffled(Random(server.size)).forEach { ledger.change(it.like, it.at, it.by, it.ids, it.info) }
            cursor = maxOf(0, server.size - 3)
        }
    }

    @Test fun `phone and Mac on and off, crossed changes and new YouTube ids`() {
        for (seed in 1..150) run(seed)
    }

    private fun run(seed: Int) {
        val rnd = Random(seed)
        val dir = tmp.newFolder("run$seed")
        val songs = 25
        // Each recording: a file of yours, a YouTube song, or both.
        val fileOf = HashMap<Int, String?>().apply { for (i in 0 until songs) put(i, if (i % 3 != 0) "f$i" else null) }
        val ytOf = HashMap<Int, String?>().apply { for (i in 0 until songs) put(i, if (i % 3 != 1) "y$i" else null) }
        fun links(i: Int) = listOfNotNull(fileOf[i], if (i % 3 != 1) "y$i" else null)
        fun info(i: Int) = Info("song$i", "x", seconds = 100 + i)
        val idsOf = HashMap<Int, ArrayList<String>>().apply { for (i in 0 until songs) put(i, ArrayList(links(i))) }
        fun recOf(id: String) = id.drop(1).takeWhile(Char::isDigit).toInt()
        val phone = Device("phone", File(dir, "phone")) { idsOf[recOf(it)]!! - it }
        val mac = Device("mac", File(dir, "mac")) { idsOf[recOf(it)]!! - it }
        val server = ArrayList<Op>()
        val youtube = LinkedHashSet<String>() // What YouTube lists as liked.
        val truth = HashMap<Int, Pair<Long, Boolean>>()
        var clock = 1_000L
        // Half the songs with a new id are called something else there: only the links know them.
        fun there(id: String) = info(recOf(id)).let { if ('v' in id && recOf(id) % 2 == 0) it.copy(title = "other ${it.title}") else it }

        fun readYouTube() {
            val r = phone.ledger.youtubeListed(youtube.map { it to there(it) }, whole = true, since = ++clock)
            r.likes.forEach { truth[recOf(it.key)] = it.at to true; phone.note(it, "youtube") }
            r.unlikes.forEach { truth[recOf(it.ids.first())] = it.at to false; phone.note(it, "youtube") }
        }
        fun tellYouTube() = phone.ledger.forYouTube(::yt).forEach { (id, like) ->
            // An id YouTube no longer uses goes to the one it has now.
            val now = ytOf[recOf(id)]!!
            if (like) youtube += now else youtube -= now
            phone.ledger.youtubeTold(id, like)
        }
        fun allInStep() { phone.follow(); mac.follow(); repeat(3) { phone.sync(server); mac.sync(server); readYouTube(); tellYouTube() }; phone.sync(server); mac.sync(server) }

        repeat(160) {
            clock += rnd.nextLong(1, 50)
            val i = rnd.nextInt(songs)
            when (rnd.nextInt(14)) {
                in 0..5 -> { // A tap on either, connected or not.
                    val d = if (rnd.nextInt(3) == 0) mac else phone
                    val like = rnd.nextBoolean()
                    d.ledger.change(like, clock, d.name, (if (i % 2 == 0) idsOf[i]!! else links(i)).shuffled(rnd), info(i))?.let(d::note)
                    if ((truth[i]?.first ?: 0) < clock) truth[i] = clock to like
                }
                6 -> phone.sync(server)
                7 -> mac.sync(server)
                8 -> { readYouTube(); tellYouTube() }
                9 -> { // Killed: whatever was written is all there is.
                    val d = if (rnd.nextBoolean()) mac else phone
                    if (rnd.nextBoolean()) d.file.appendText("{\"put\":[{\"k\":\"y1\",\"ids")
                    val before = d.ledger.all().toSet()
                    d.ledger = d.open()
                    assertEquals("seed $seed", before, d.ledger.all().toSet())
                }
                10 -> ytOf[i]?.let { old -> // YouTube gives the song another id.
                    val new = "y${i}v$clock"
                    ytOf[i] = new
                    idsOf[i]!! += new
                    if (youtube.remove(old)) youtube += new
                }
                12 -> fileOf[i]?.let { old -> // A file renamed: each device knows of it when its library is read.
                    val new = "f${i}r$clock"
                    fileOf[i] = new
                    idsOf[i]!! += new
                    phone.renamed += old to new; mac.renamed += old to new
                }
                13 -> (if (rnd.nextBoolean()) phone else mac).follow()
                11 -> { // Done in the YouTube Music app, with all in step.
                    allInStep()
                    clock++
                    val id = ytOf[i]
                    if (id != null) { if (id in youtube) youtube -= id else youtube += id }
                    readYouTube()
                }
            }
        }
        allInStep()
        val want = truth.filterValues { it.second }.keys
        for (d in listOf(phone, mac)) {
            val liked = d.ledger.all().filter { it.liked }
            val recs = liked.map { recOf(it.ids.first()) }
            assertEquals("seed $seed: ${d.name}", want, recs.toSet())
            assertEquals("seed $seed: twice on ${d.name}", recs.size, recs.toSet().size)
            d.ledger.all().forEach { e -> assertEquals("seed $seed: mixed", 1, e.ids.map(::recOf).toSet().size) }
        }
        assertEquals("seed $seed: YouTube", want.filter { ytOf[it] != null }.toSet(), youtube.map(::recOf).toSet())
    }
}
