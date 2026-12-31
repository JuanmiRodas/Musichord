package com.music.bitchord.data.names

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UploadCredits

/**
 * BitChord Audio: names in a non-Latin script shown one way, "Jukai no Ito (樹海の糸)",
 * whoever wrote them: your files say it so, YouTube Music says "樹海の糸 - Jukai no Ito",
 * and a name with no Latin form gets it from the app's own names database (official
 * names first, else a romanization).
 *
 * Display only: a song's title, artist and album stay exactly as they are
 * everywhere else (lookups, matching, tags). The app sets [latin].
 */
object DisplayNames {

    enum class Kind { TITLE, ARTIST, ALBUM }

    /** The Latin name and whether it is a guess, or null when there is none (yet). */
    class Latin(val text: String, val guessed: Boolean)

    /** Set by the app: the Latin name for [original] (of [kind], by [artist] where it matters). */
    var latin: ((kind: Kind, original: String, artist: String?) -> Latin?)? = null

    /** Set by the app: the Latin name you gave [original] yourself; it goes before any other. */
    var yours: ((kind: Kind, original: String, artist: String?) -> String?)? = null

    /** Set by the app: whether [latin] says how [original] is read (not what it means), or null when not known (yet). */
    var reads: ((original: String, latin: String, artist: String?) -> Boolean?)? = null

    /** Set by the app, in its language: "Unknown artist", and "Channel: X" for the channel an upload is on. */
    var nobody: (() -> String)? = null
    var channel: ((name: String) -> String)? = null

    /** The line under [song]'s title: its artist, else the channel that put it up, said to be one. */
    fun credit(song: Song): String =
        song.upload?.channel?.takeIf { UploadCredits.isNobody(song.artist) }?.let { channel?.invoke(it) } ?: artist(song.artist)

    /** Whether [text] has letters in a script other than Latin. */
    fun needsLatin(text: String): Boolean = text.any { c ->
        // "ー" alone is a dash; in a word it goes with kana.
        c.isLetter() && c.code > 0x024F && c != 'ー' && c !in 'Ḁ'..'ỿ' && c !in 'Ａ'..'ｚ'
    }

    /** The parts a name is often given in: "炎 - homura", "曲名 (Song Name)", "曲名／Title". */
    private val PARTS = Regex("""\s+-\s+|\s*[/／|｜~～〜「」『』【】()（）\[\]]\s*|\s+–\s+|\s+—\s+""")

    /** What a bracket says about a version, not a name ("TV size", "Live", "Remix"…). */
    private val VERSION_WORDS = Regex(
        """(?i)^(?:tv\s*size|tv\s*ver(?:sion|\.)?|ver(?:sion|\.)?|live|remix|mix|edit|radio edit|instrumental|inst\.?|off\s*vocal|acoustic|demo|remaster(?:ed)?|feat\.?.*|ft\.?.*|short|full|movie\s*ver.*|anime\s*ver.*|original|bonus\s*track|explicit|clean|op|ed|theme|single|album|ep|cover|karaoke|piano|orchestra|english\s*ver.*|.*\bver\.?)$""",
    )

    /**
     * Whether [name] already carries a Latin form of itself — "炎 - homura",
     * "ロストロマンス - lost romance", "曲名 (Song Name)" — so nothing is added.
     */
    fun hasLatinPart(name: String): Boolean = PARTS.split(name).any { part ->
        val p = part.trim()
        p.count { it.isLetter() } >= 2 && !needsLatin(p) && !VERSION_WORDS.matches(p) && p.any { it.isLetter() }
    }

    /** A name given twice: in its own script and in Latin letters. */
    private class Pair(val own: String, val latin: String)

    private val DASH = Regex("""\s+[-–—]\s+""")
    private val SLASH = Regex("""\s*[/／|｜]\s*""")

    /** Words that say which version it is, in what follows a dash ("From THE FIRST TAKE", "2026 Remastered"). */
    private val VERSION_IN = Regex(
        """(?i)\b(?:ver|version|remix|mix|edit|live|take|remaster(?:ed)?|instrumental|inst|karaoke|acoustic|demo|cover|size|session|single|album|ep|ost|soundtrack)\b""",
    )
    private val FEAT = Regex("""(?i)^(?:feat|ft|with)\b.*""")

    /** Whether [text] has at least two Latin letters. */
    private fun hasLatin(text: String): Boolean = text.count { it.isLetter() && !needsLatin(it.toString()) } >= 2

    /** The matches of [separator] in [text] that aren't inside brackets. */
    private fun splits(text: String, separator: Regex): List<IntRange> {
        val depth = IntArray(text.length + 1)
        text.forEachIndexed { i, c ->
            depth[i + 1] = when (c) {
                in "([（【［" -> depth[i] + 1
                in ")]）】］" -> maxOf(0, depth[i] - 1)
                else -> depth[i]
            }
        }
        return separator.findAll(text).map { it.range }.filter { depth[it.first] == 0 }.toList()
    }

    /** [text] without what it has in brackets. */
    private fun outside(text: String): String {
        var depth = 0
        return buildString {
            text.forEach { c ->
                if (c in "([（【［") depth++
                if (depth == 0) append(c)
                if (c in ")]）】］" && depth > 0) depth--
            }
        }
    }

    /** The bracket [text] ends with, "(Live)", or null; never the whole of it. */
    private fun lastBracket(text: String): String? {
        val t = text.trimEnd()
        if (t.isEmpty() || t.last() !in ")]）】］") return null
        var depth = 0
        for (i in t.indices.reversed()) {
            if (t[i] in ")]）】］") depth++
            if (t[i] in "([（【［") depth--
            if (depth == 0) return t.substring(i).takeIf { t.substring(0, i).isNotBlank() }
        }
        return null
    }

    private fun inner(bracket: String) = bracket.trim().drop(1).dropLast(1).trim()

    /** What a bracket or a dashed end says, to see that the two halves of a title end alike. */
    private fun plain(note: String) = note.lowercase().filter { it.isLetterOrDigit() }

    /** [name] as "Latin (原文)" with its Latin letters first and its own in brackets, as your files have it. */
    private fun isFormatted(name: String): Boolean = outside(name).let { !needsLatin(it) && hasLatin(it) }

    /** Letters of a script that is read (kanji, hiragana…), not only katakana, which spells foreign words. */
    private fun isRead(text: String): Boolean = outside(text).any { c -> needsLatin(c.toString()) && c !in '\u30A0'..'\u30FF' && c !in '\uFF66'..'\uFF9F' }

    private val SYLLABLES = Regex("""(?i)(?:(?:[kgsztdnhbpmyrwfj]|[kgnhbpmr]y|sh|ch|ts|kk|pp|tt|ss|tch|ssh)?[aiueoāīūēō]|n)+""")

    /** Whether [text] is spelled as romaji is: most of its words are Japanese syllables. */
    private fun looksRomaji(text: String): Boolean {
        val words = outside(text).split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        return words.isNotEmpty() && words.count { SYLLABLES.matches(it) } >= words.size * 0.6
    }

    /**
     * The two halves of [name], when it is given in both scripts: "炎 - homura", "homura - 炎",
     * "炎 / Homura". An upload ([upload]) is as often "歌手 - Song", so there, and where there
     * is only a slash or the Latin goes first, one half must be known to be read like the other.
     */
    private fun halves(name: String, artist: String?, upload: Boolean): Pair? {
        val dashes = splits(name, DASH)
        // "原文 - x - Romaji - x": the middle one; "原文 - Romaji": the last.
        val order = if (dashes.size % 2 == 1) listOf(dashes[dashes.size / 2]) + dashes.reversed() else dashes.reversed()
        for (at in order) {
            val a = name.substring(0, at.first).trim()
            val b = name.substring(at.last + 1).trim()
            if (!needsLatin(a) || needsLatin(b) || !hasLatin(b)) continue
            val read = reads?.invoke(a, b, artist)
            // "曲名 - From THE FIRST TAKE": which version it is, not its name.
            val version = VERSION_IN.containsMatchIn(outside(b)) && !VERSION_IN.containsMatchIn(outside(a)) && !looksRomaji(b)
            if (read == true || !upload && !version) return Pair(a, b)
        }
        // "Romaji (原文)" already, whatever dashes it has.
        if (isFormatted(name)) return null
        for (at in dashes) {
            val a = name.substring(0, at.first).trim()
            val b = name.substring(at.last + 1).trim()
            if (!needsLatin(a) && hasLatin(a) && needsLatin(b) && reads?.invoke(b, a, artist) == true) return Pair(b, a)
        }
        for (at in splits(name, SLASH)) {
            val a = name.substring(0, at.first).trim()
            val b = name.substring(at.last + 1).trim()
            if (needsLatin(a) && !needsLatin(b) && hasLatin(b) && reads?.invoke(a, b, artist) == true) return Pair(a, b)
            if (!needsLatin(a) && hasLatin(a) && needsLatin(b) && reads?.invoke(b, a, artist) == true) return Pair(b, a)
        }
        // "炎 (Homura)"
        val bracket = lastBracket(name) ?: return null
        val own = name.trimEnd().removeSuffix(bracket).trim()
        val latin = inner(bracket)
        if (needsLatin(own) && !needsLatin(latin) && hasLatin(latin) && !VERSION_WORDS.matches(latin) && reads?.invoke(own, latin, artist) == true) return Pair(own, latin)
        return null
    }

    /**
     * [name] written "Latin (原文) (note)", the note (Live, feat. …) said once at the end.
     * What can't be told apart (an upload's "歌手「曲名」Official Video") stays as it is.
     */
    private fun one(kind: Kind, name: String, artist: String?, upload: Boolean = false): String {
        if (name.isBlank() || !needsLatin(name)) return name
        val whole = name.trim()
        val mine = yours?.invoke(kind, whole, artist)?.trim()?.takeIf { it.isNotEmpty() }
        halves(whole, artist, upload)?.let { return paired(kind, it, mine, artist) }
        if (mine == null) {
            if (isFormatted(whole)) return name
            // Who else sings it, in their own letters, is no part of the name.
            lastBracket(whole)?.takeIf { FEAT.matches(inner(it)) }?.let { feat ->
                val core = whole.removeSuffix(feat).trim()
                val named = one(kind, core, artist, upload)
                return if (named == core) name else "$named $feat"
            }
            splits(whole, DASH).lastOrNull()?.let { at ->
                val note = whole.substring(at.last + 1)
                if (!needsLatin(note) && VERSION_IN.containsMatchIn(note)) {
                    val named = one(kind, whole.substring(0, at.first), artist, upload)
                    return if (named == whole.substring(0, at.first)) name else "$named - $note"
                }
            }
            if (hasLatinPart(whole) && (upload || kind == Kind.ARTIST || kind == Kind.TITLE && LISTED.containsMatchIn(outside(whole)))) return name
        }
        // Yours in the place of the Latin name your file has: "Romaji (原文)".
        val own = lastBracket(whole)?.let(::inner)?.takeIf { isFormatted(whole) && needsLatin(it) }
        return romanized(kind, own ?: whole, mine, artist) ?: name
    }

    /** What an upload puts between a singer, a song and the rest. */
    private val LISTED = Regex("""[/／|｜「」『』]|\s[-–—]\s""")

    private fun paired(kind: Kind, pair: Pair, mine: String?, artist: String?): String {
        var own = pair.own
        var latin = pair.latin
        val notes = ArrayDeque<String>()
        while (true) {
            val a = lastBracket(own)
            val b = lastBracket(latin)
            when {
                a != null && b != null && plain(a) == plain(b) -> {
                    own = own.removeSuffix(a).trim(); latin = latin.removeSuffix(b).trim(); notes.addFirst(" $b")
                }
                a != null && b != null -> break
                b != null -> { latin = latin.removeSuffix(b).trim(); notes.addFirst(" $b") }
                a != null && !needsLatin(a) && hasLatin(a) -> { own = own.removeSuffix(a).trim(); notes.addFirst(" $a") }
                else -> {
                    val x = splits(own, DASH).lastOrNull() ?: break
                    val y = splits(latin, DASH).lastOrNull() ?: break
                    if (plain(own.substring(x.first)) != plain(latin.substring(y.first))) break
                    notes.addFirst(latin.substring(y.first))
                    own = own.substring(0, x.first); latin = latin.substring(0, y.first)
                }
            }
        }
        // A translation ("曇天 - A Cloudy Sky") gives way to how it is read ("Donten").
        val said = mine ?: if (isRead(own) && !looksRomaji(latin) && reads?.invoke(own, latin, artist) == false) {
            this.latin?.invoke(kind, own, artist)?.text?.trim()?.takeIf { it.isNotEmpty() } ?: latin
        } else {
            latin
        }
        return "$said ($own)" + notes.joinToString("")
    }

    private fun romanized(kind: Kind, original: String, mine: String?, artist: String?): String? {
        // A version note ("Live", "TV size", "feat. …") said once, at the end.
        var core = original
        val notes = ArrayDeque<String>()
        while (true) {
            val b = lastBracket(core) ?: break
            if (needsLatin(b) || !needsLatin(core.removeSuffix(b))) break
            core = core.removeSuffix(b).trim()
            notes.addFirst(b.trim())
        }
        var said = mine
            ?: latin?.invoke(kind, original, artist)?.takeIf { notes.isEmpty() || !it.guessed }?.text
            ?: latin?.invoke(kind, core, artist)?.text
            ?: return null
        if (said.isBlank() || said.equals(original, ignoreCase = true)) return null
        notes.forEach { n ->
            said = said.replace(Regex("\\s*[(\\[（【]?\\s*" + Regex.escape(inner(n)) + "\\s*[)\\]）】]?", RegexOption.IGNORE_CASE), " ")
        }
        said = said.replace(WS, " ").trim().ifBlank { return null }
        return "$said (${core.replace(WS, " ")})" + notes.joinToString("") { " $it" }
    }

    private val WS = Regex("\\s+")

    /** [upload]: the title is what somebody typed for a video, not a catalogue's. */
    fun title(title: String, artist: String?, upload: Boolean = false): String = one(Kind.TITLE, title, artist, upload)

    fun title(song: Song): String = title(song.title, song.artist, song.isVideo || song.upload?.title == song.title)

    fun album(album: String, artist: String?): String = one(Kind.ALBUM, album, artist)

    /** An artist credit, each name in it on its own ("A, B & C"). */
    fun artist(credit: String): String {
        if (credit == UploadCredits.NO_ARTIST) return nobody?.invoke() ?: credit
        if (!needsLatin(credit)) return credit
        val parts = SEPARATORS.split(credit)
        val seps = SEPARATORS.findAll(credit).map { it.value }.toList()
        return buildString {
            parts.forEachIndexed { i, p ->
                append(one(Kind.ARTIST, p, null))
                if (i < seps.size) append(seps[i])
            }
        }
    }

    private val SEPARATORS = Regex("""\s*(?:,|、|&|＆| feat\. | ft\. | x | × |/|・)\s*""")
}
