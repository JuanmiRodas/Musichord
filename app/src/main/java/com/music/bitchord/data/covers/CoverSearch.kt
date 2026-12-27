package com.music.bitchord.data.covers

import com.music.bitchord.data.lyrics.BilingualName
import com.music.bitchord.data.lyrics.CrossScript
import com.music.bitchord.data.lyrics.LyricsRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * BitChord Audio: what a cover is searched by, and how the web's image searches are read.
 *
 * A name written in both scripts, "Romaji (日本語)", is two names: a catalogue files a
 * release under one of them, and asked for both at once it answers nothing. So, as the
 * lyrics search does ([com.music.bitchord.data.lyrics.LyricsSearchAll]), each spelling is a
 * search of its own.
 */
object CoverSearch {

    /** The names searched by, one spelling each. */
    data class Names(val titles: List<String>, val artists: List<String>)

    /** The searches for [names]: the pairs in one script first, then the mixed ones. */
    fun queries(names: Names, max: Int = MAX_QUERIES): List<LyricsRepository.Spelling> =
        BilingualName.pairs(names.titles, names.artists)
            .map { LyricsRepository.Spelling(plain(it.title), plain(it.artist)) }
            .filter { it.title.isNotEmpty() }
            .distinctBy { key(it.title) to key(it.artist) }
            .let(::bothScriptsFirst)
            .take(max)

    /** The best search in each script goes first: a cut-short list still has the two. */
    private fun bothScriptsFirst(all: List<LyricsRepository.Spelling>): List<LyricsRepository.Spelling> {
        val firsts = all.groupBy { CrossScript.hasJapanese(it.title) }.values.map { it.first() }
        return (firsts + all).distinct()
    }

    /** One spelling once: names differing only in marks ("～", "〜") are the same name. */
    fun distinctNames(names: Iterable<String>): List<String> =
        BilingualName.splitAll(names).filter { key(it).isNotEmpty() }.distinctBy(::key)

    fun textOf(s: LyricsRepository.Spelling): String = "${s.title} ${s.artist}".trim()

    /** Without the marks around subtitles and brackets, which catalogues take as part of a word. */
    internal fun plain(name: String): String = name.replace(MARKS, " ").replace(SPACES, " ").trim()

    private fun key(name: String): String = name.lowercase().filter { it.isLetterOrDigit() }

    private val MARKS = Regex("""[~～〜()（）\[\]［］【】「」『』"“”]|(?<=\s)[-‐–—−](?=\S)|(?<=\S)[-‐–—−](?=\s|$)""")
    private val SPACES = Regex("""\s+""")
    private const val MAX_QUERIES = 6

    /** Turns taken between the answers of several searches, each in its own order. */
    fun <T> interleave(lists: List<List<T>>): List<T> =
        (0 until (lists.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }

    /**
     * The pictures on a Bing Images page ([html], the whole page or its list alone), or null
     * when there are none to read: nothing found, a page asking for something else and a
     * layout this can't read look the same, so another search is worth asking.
     */
    fun bing(html: String): List<CoverSources.Cover>? {
        val cards = BING_CARD.findAll(html).toList()
        val out = cards.mapIndexedNotNull { i, m ->
            val o = parsed(unescape(m.groupValues[1])) ?: return@mapIndexedNotNull null
            val url = o.text("murl").takeIf { it.startsWith("http") } ?: return@mapIndexedNotNull null
            // The size is written beside the picture, before the next one's.
            val rest = html.substring(m.range.last + 1, cards.getOrNull(i + 1)?.range?.first ?: minOf(html.length, m.range.last + 4000))
            val size = SIZE.find(rest)
            val w = size?.groupValues?.get(1)?.toIntOrNull()
            val h = size?.groupValues?.get(2)?.toIntOrNull()
            if (w != null && h != null && maxOf(w, h) < MIN_SIDE) return@mapIndexedNotNull null
            CoverSources.Cover(
                url = url,
                source = hostOf(o.text("purl")).ifEmpty { "Web" },
                detail = o.text("t").trim(),
                thumb = o.text("turl").takeIf { it.startsWith("http") },
                width = w,
                height = h,
                web = true,
            )
        }.distinctBy { it.url }
        return out.takeIf { it.isNotEmpty() }
    }

    /** The key DuckDuckGo's picture list asks for, from its search page. */
    fun duckKey(html: String): String? = DUCK_KEY.find(html)?.groupValues?.get(1)

    /** DuckDuckGo's list of pictures, or null when it isn't one. */
    fun duck(json: String): List<CoverSources.Cover>? {
        val rows = parsed(json)?.get("results") as? JsonArray ?: return null
        return rows.mapNotNull { row ->
            val o = row as? JsonObject ?: return@mapNotNull null
            val url = o.text("image").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val w = o.text("width").toIntOrNull()?.takeIf { it > 0 }
            val h = o.text("height").toIntOrNull()?.takeIf { it > 0 }
            if (w != null && h != null && maxOf(w, h) < MIN_SIDE) return@mapNotNull null
            CoverSources.Cover(
                url = url,
                source = hostOf(o.text("url")).ifEmpty { "Web" },
                detail = o.text("title").trim(),
                thumb = o.text("thumbnail").takeIf { it.startsWith("http") },
                width = w,
                height = h,
                web = true,
            )
        }.distinctBy { it.url }
    }

    private fun parsed(json: String): JsonObject? = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull()

    private fun JsonObject.text(name: String): String = (get(name) as? JsonPrimitive)?.content.orEmpty()

    private fun hostOf(page: String): String =
        page.substringAfter("://", "").substringBefore('/').substringBefore(':').removePrefix("www.")

    /** The few entities an attribute can carry; "&amp;" last, so an escaped one stays as written. */
    private fun unescape(s: String): String =
        ENTITY.replace(s) { m ->
            val code = m.groupValues[2]
            val n = if (m.groupValues[1].isNotEmpty()) code.toIntOrNull(16) else code.toIntOrNull()
            n?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) } ?: m.value
        }.replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    private val BING_CARD = Regex("""\sm="(\{[^"]+\})"""")
    private val SIZE = Regex("""(\d{2,5})\s*[×x]\s*(\d{2,5})""")
    private val ENTITY = Regex("""&#(x?)([0-9A-Fa-f]{1,6});""")
    private val DUCK_KEY = Regex("""vqd=["']?([0-9-]+)""")
    private const val MIN_SIDE = 150
}
