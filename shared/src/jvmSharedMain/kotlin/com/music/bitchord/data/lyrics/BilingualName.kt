package com.music.bitchord.data.lyrics

import java.text.Normalizer

/**
 * BitChord Audio: names written in both scripts at once — "Ashita wa Atashi no
 * Kaze ga Fuku (アシタハアタシノカゼガフク)", "AiM (前田愛)" — as the two names
 * they are.
 *
 * That is how the library's files are named and tagged, for songs, artists and
 * albums alike, but no lyrics service files anything under both: the whole
 * string matches nothing, while either half would.
 *
 * Only a bracket holding the name *in the other script* counts. One that says
 * which version it is — "(tri. Version)", "(TVサイズ)", "(初回限定盤)" — or who
 * is credited — "(CV: 水樹奈々)" — is not another spelling, and stays where it is.
 */
object BilingualName {

    private class Group(val start: Int, val end: Int, val inner: String)

    /**
     * The spellings in [name], as written first and the bracketed one second;
     * just [name] when it isn't written in two scripts.
     */
    fun split(name: String): List<String> {
        // Names off pCloud's files come decomposed (か + ゛): no service matches those,
        // and the same name in both forms would be searched twice.
        val composed = Normalizer.normalize(name, Normalizer.Form.NFC)
        return splitComposed(composed)
    }

    private fun splitComposed(name: String): List<String> {
        val segments = segments(name)
        val parts = segments.map { halves(it.first) }
        if (parts.all { it == null }) return listOf(name)
        // "Hikaru & Ken (光と健)", "Hello, World (ハロー・ワールド)": the one bracket,
        // at the very end, is the whole name's.
        if (parts.size > 1 && parts.count { it != null } == 1 && parts.last() != null) {
            val whole = halves(name) ?: return listOf(name)
            return listOf(whole.first, whole.second).distinct()
        }
        fun join(pick: (Pair<String, String>) -> String) = buildString {
            segments.forEachIndexed { i, (text, separator) ->
                append(parts[i]?.let(pick) ?: text.trim()).append(separator)
            }
        }.trim()
        return listOf(join { it.first }, join { it.second }).distinct()
    }

    /** Every name of [names] by itself, in order and once each. */
    fun splitAll(names: Iterable<String>): List<String> =
        names.flatMap(::split).map(String::trim).filter(String::isNotEmpty).distinct()

    /** The spelling of [name] in the script [like] is written in, for a field searched beside it. */
    fun matching(name: String, like: String): String {
        val both = split(name)
        val japanese = CrossScript.hasJapanese(like)
        return both.firstOrNull { CrossScript.hasJapanese(it) == japanese } ?: both.first()
    }

    /**
     * Each title with each artist, every name by itself. The pairs written in
     * one script come first, as catalogues file them; then the mixed ones
     * (a Japanese title under "AiM").
     */
    fun pairs(titles: Iterable<String>, artists: Iterable<String>): List<LyricsRepository.Spelling> {
        val ts = splitAll(titles)
        val all = splitAll(artists).ifEmpty { listOf("") }
            .flatMap { a -> ts.map { t -> LyricsRepository.Spelling(t, a) } }
        return sameScriptFirst(all)
    }

    /** [spellings] with every two-script name taken apart, in the same order of preference. */
    fun expand(spellings: Iterable<LyricsRepository.Spelling>): List<LyricsRepository.Spelling> {
        val each = spellings.map { pairs(listOf(it.title), listOf(it.artist)) }
        // Every spelling's best pairs before any spelling's leftovers.
        return (each.flatMap { it.take(2) } + each.flatMap { it.drop(2) }).distinct()
    }

    private fun sameScriptFirst(all: List<LyricsRepository.Spelling>): List<LyricsRepository.Spelling> {
        val (same, mixed) = all.partition {
            it.artist.isBlank() || CrossScript.hasJapanese(it.title) == CrossScript.hasJapanese(it.artist)
        }
        return same + mixed
    }

    /** One name's two spellings, any version note kept on both; null when it has only one. */
    private fun halves(name: String): Pair<String, String>? {
        val groups = groups(name)
        if (groups.isEmpty()) return null
        fun without(dropped: List<Group>): String {
            val sb = StringBuilder(name)
            dropped.sortedByDescending { it.start }.forEach { sb.replace(it.start, it.end, " ") }
            return sb.toString().replace(SPACES, " ").trim()
        }
        val outer = without(groups)
        if (outer.none { it.isLetterOrDigit() }) return null
        val other = groups.firstOrNull { isOtherSpelling(it.inner, outer) } ?: return null
        val notes = groups.filter { it !== other }.joinToString("") { " " + name.substring(it.start, it.end).trim() }
        return without(listOf(other)) to (other.inner.trim() + notes)
    }

    private fun isOtherSpelling(inner: String, outer: String): Boolean {
        if (inner.count { it.isLetter() } < 1) return false
        if (CrossScript.hasJapanese(inner) == CrossScript.hasJapanese(outer)) return false
        return !isNote(inner, outer)
    }

    /** Whether a bracket's [text] says which version or whose credit it is, rather than naming the song again. */
    fun isNote(text: String, outer: String = ""): Boolean {
        val t = text.trim()
        if (CREDIT.containsMatchIn(t)) return true
        if (!CrossScript.hasJapanese(t)) return LATIN_NOTE.containsMatchIn(t) && !LATIN_NOTE.containsMatchIn(outer) && !VERSION.containsMatchIn(outer)
        if (!CrossScript.hasJapanese(t.replace(NOTE_WORDS, ""))) return true
        if (THEME.containsMatchIn(t)) return true
        // "Butterfly Version (バタフライ・バージョン)" is the name; "Butterfly (ヒカリ・バージョン)" isn't.
        return VERSION.containsMatchIn(t) && !LATIN_NOTE.containsMatchIn(outer)
    }

    /** The outermost brackets of [name]: "(日本語 (TV))" is one. */
    private fun groups(name: String): List<Group> {
        val out = ArrayList<Group>()
        var depth = 0
        var start = 0
        name.forEachIndexed { i, c ->
            if (c in OPEN) {
                if (depth++ == 0) start = i
            } else if (c in CLOSE && depth > 0 && --depth == 0) {
                out += Group(start, i + 1, name.substring(start + 1, i))
            }
        }
        return out
    }

    /** [name] cut at the separators outside brackets, each piece with the separator after it. */
    private fun segments(name: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var depth = 0
        var from = 0
        var i = 0
        while (i < name.length) {
            val c = name[i]
            if (c in OPEN) depth++ else if (c in CLOSE && depth > 0) depth--
            val cut = if (depth == 0) SEPARATOR.matchAt(name, i) else null
            if (cut != null) {
                out += name.substring(from, i) to cut.value
                i = cut.range.last + 1
                from = i
            } else {
                i++
            }
        }
        out += name.substring(from) to ""
        return out
    }

    private const val OPEN = "(（[［【"
    private const val CLOSE = ")）]］】"
    private val SPACES = Regex("""\s+""")
    private val SEPARATOR = Regex("""\s*[,、;；]\s*|\s+[&/×]\s+|\s*[＆／]\s*""")

    private val CREDIT = Regex(
        """^\s*(?:c\.?v\.?|vo\.?|vocals?|歌|唄|声|作詞|作曲|編曲|演奏)\s*[.:：/／]|^\s*(?:feat|ft|featuring|with|con|cover(?:ed)? by)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LATIN_NOTE = Regex(
        """\b(?:version|ver|size|(?:re)?mix(?:ed)?|remaster(?:ed)?|edit|live|instrumental|inst|karaoke|off vocal|""" +
            """acoustic|cover|demo|bonus|short|full|tv|movie|official|video|audio|lyrics?|m/?v|disc|cd|vol|ost|soundtrack|""" +
            """single|album|ep|op|ed|opening|ending|reprise)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NOTE_WORDS = Regex(
        """テレビ|アニメ|劇場版?|映画|オリジナル|フル|ショート|ロング|アコースティック|ピアノ|オーケストラ|ライブ|ライヴ|""" +
            """サイズ|バージョン|ヴァージョン|リミックス|ミックス|リマスター|アレンジ|インスト(?:ゥルメンタル|ルメンタル)?|カラオケ|""" +
            """カバー|カヴァー|デモ|ボーナス|トラック|シングル|アルバム|初回|限定|通常|生産|期間|完全|新|旧|盤|版|編|用|曲|""" +
            """オープニング|エンディング|テーマ|主題歌|挿入歌|第|期|話|の""",
    )
    private val THEME = Regex("""(?:主題歌|挿入歌|(?:OP|ED|オープニング|エンディング)\s*(?:テーマ|曲)?|より)\d*$""", RegexOption.IGNORE_CASE)
    private val VERSION = Regex("""(?:バージョン|ヴァージョン|\bver\.?|\bversion|ミックス|\bmix|盤|版)$""", RegexOption.IGNORE_CASE)
}
