package com.music.bitchord

import com.music.bitchord.data.covers.CoverSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a cover is searched by, and how the image searches' answers are read. */
class CoverSearchTest {

    private val album = "Yume wa Owaranai (夢は終わらない ～こぼれ落ちる時の雫～)"

    @Test
    fun eachScriptIsASearchOfItsOwn() {
        val texts = CoverSearch.queries(CoverSearch.Names(listOf(album), listOf("yomi (よーみ)"))).map(CoverSearch::textOf)
        assertEquals("Yume wa Owaranai yomi", texts[0])
        assertEquals("夢は終わらない こぼれ落ちる時の雫 よーみ", texts[1])
        // An artist the catalogue spells otherwise: the titles alone too.
        assertEquals(listOf("Yume wa Owaranai", "夢は終わらない こぼれ落ちる時の雫"), texts.subList(2, 4))
        // The two best are never a mix.
        assertTrue(texts.take(2).none { t -> t.any { it in 'a'..'z' } && t.any { it in '\u3040'..'\u9fff' } })
    }

    @Test
    fun bothScriptsAreAmongTheFirstHoweverManyNames() {
        val names = CoverSearch.Names(listOf("One", "Two", "Three", "Four", "夢"), listOf("Someone"))
        val two = CoverSearch.queries(names, 2).map { it.title }
        assertEquals(listOf("One", "夢"), two)
    }

    @Test
    fun namesApartOnlyInTheirMarksAreOne() {
        assertEquals(
            listOf("Yume wa Owaranai", "夢は終わらない ～こぼれ落ちる時の雫～"),
            CoverSearch.distinctNames(listOf(album, "Yume wa Owaranai (夢は終わらない 〜こぼれ落ちる時の雫〜)")),
        )
    }

    @Test
    fun hyphensInsideAWordStay() {
        assertEquals("Yo-Mi", CoverSearch.plain("Yo-Mi"))
        assertEquals("STARS you don't have to worry", CoverSearch.plain("STARS -you don't have to worry-"))
    }

    @Test
    fun bingCards() {
        fun card(n: Int, size: String) =
            """<li data-idx="$n"><div class="iuscp"><a class="iusc" style="height:1px" m="{&quot;purl&quot;:&quot;https://www.shop$n.jp/item?a=1&amp;amp;b=2&quot;,&quot;murl&quot;:&quot;https://img.shop$n.jp/$n.jpg?x=1&amp;y=2&quot;,&quot;turl&quot;:&quot;https://ts1.mm.bing.net/th?id=OIP.$n&amp;pid=15.1&quot;,&quot;t&quot;:&quot;夢は終わらない &#39;CD&#39; $n&quot;}" href="#"></a><span class="nowrap">$size · jpeg</span></div></li>"""
        val found = CoverSearch.bing("<ul>" + card(1, "1200 × 1080") + card(2, "90 x 90") + card(3, "") + "</ul>")!!
        assertEquals(listOf("https://img.shop1.jp/1.jpg?x=1&y=2", "https://img.shop3.jp/3.jpg?x=1&y=2"), found.map { it.url })
        assertEquals("shop1.jp", found[0].source)
        assertEquals("夢は終わらない 'CD' 1", found[0].detail)
        assertEquals("https://ts1.mm.bing.net/th?id=OIP.1&pid=15.1", found[0].thumb)
        assertEquals(1200 to 1080, found[0].width to found[0].height)
        assertNull(found[1].width)
        assertTrue(found.all { it.web })
    }

    @Test
    fun aPageWithNoPicturesIsNoAnswer() {
        assertNull(CoverSearch.bing("<html><body>Un último paso</body></html>"))
        assertNull(CoverSearch.duck("<html>"))
        assertEquals(emptyList<Any>(), CoverSearch.duck("""{"results":[]}"""))
    }

    @Test
    fun duckPictures() {
        assertEquals("4-123456789", CoverSearch.duckKey("""...&vqd="4-123456789"&..."""))
        val found = CoverSearch.duck("""{"results":[{"image":"https://a.b/c.jpg","thumbnail":"https://t.b/c","title":"T","url":"https://www.a.b/p","width":600,"height":500}]}""")!!
        assertEquals("a.b", found.single().source)
        assertEquals(600, found.single().width)
    }

    @Test
    fun answersTakeTurns() {
        assertEquals(listOf(1, 4, 2, 5, 3), CoverSearch.interleave(listOf(listOf(1, 2, 3), listOf(4, 5))))
    }
}
