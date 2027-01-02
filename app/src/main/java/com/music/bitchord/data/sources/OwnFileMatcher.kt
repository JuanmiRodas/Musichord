package com.music.bitchord.data.sources

import com.music.bitchord.data.lyrics.LyricAliases
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.remote.FileName
import com.music.bitchord.data.text.NameText
import com.music.bitchord.data.webdav.WebDavRepository
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * BitChord Audio: which of your files is the song YouTube is about to play.
 *
 * Looser about names than [TrackMatcher] and stricter about length, because
 * the two sides name songs differently in predictable ways:
 *
 *  - YouTube joins two scripts in one title — "流れ星 - Nagare-Boshi",
 *    "遥か彼方 - Haruka Kanata" — where a file has one of them. Each side of
 *    the separator is tried on its own.
 *  - A video title quotes the song: "宇多田ヒカル『One Last Kiss』".
 *  - Notes in brackets and guest credits ("(con Bleachers)", "feat. …")
 *    describe the release, not the song's name.
 *  - Japanese names in either order: "Hikaru Utada" / "Utada Hikaru".
 *  - Your files' other names — the romaji or original title in the file
 *    name, the tags' alternatives, your own aliases ([LyricAliases]).
 *
 * A name and an artist agreeing is not enough on its own: the lengths have
 * to agree within [MAX_DRIFT_SEC] when both are known, so a live take or a
 * remix under the same name is not played for the album cut.
 */
object OwnFileMatcher {

    /** BitChord Audio: two songs are only the same when they last the same (to 2 seconds). */
    private const val MAX_DRIFT_SEC = 2
    private const val UPLOADER_DRIFT_SEC = 2
    private val UPLOADER = Regex(
        """(\bchannel\b|vevo|\brecords?\b|\btopic\b|\bofficial\b|unknown artist|\bmusic\s+(japan|channel|entertainment)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val QUOTED = Regex("""[『「](.+?)[』」]""")
    private val SEPARATOR = Regex("""\s+[-–—/／|｜]\s+|\s*／\s*|\s*｜\s*""")
    private val NOTE = Regex("""\s*[(\[（【][^)\]）】]*[)\]）】]\s*""")
    private val GUEST_ONLY = Regex("""^(feat\.?|ft\.?|featuring|con|with)\s.*""", RegexOption.IGNORE_CASE)
    private val GUEST = Regex("""\s+(feat\.?|ft\.?|featuring|con|with)\s.*$""", RegexOption.IGNORE_CASE)
    private val ARTIST_SPLIT = Regex("""\s*(?:,|&|/|;|\bfeat\.?|\bft\.?|、|\band\b|\by\b|\bx\b|×)\s*""", RegexOption.IGNORE_CASE)

    /** What follows a name in brackets; the end may be missing, cut off with a list of members. */
    private val ARTIST_NOTE = Regex("""[(\[（【][^)\]）】]*[)\]）】]?""")

    /** Every name [title] could be the song under, as keys. */
    /** "~小さな羽根ひろげて~": a subtitle, often in another script than the file's. */
    private val TILDE = Regex("""\s*[~〜～][^~〜～]*[~〜～]\s*|\s*[~〜～].*$""")

    /** "11.LOVE 'n' HATE", "09.identity": a track number left in the tag. */
    private val TRACK_NO = Regex("""^\s*\d{1,3}\s*[.\-_)]\s*(?=\S)""")
    /** "Don´t You Want Me.Mp3": the file's extension left in the tag. */
    private val EXTENSION = Regex("""\.(mp3|flac|m4a|ogg|opus|wav|aac)$""", RegexOption.IGNORE_CASE)
    /** "Heaven's What I Feel (Corazon": a bracket the tag was cut off inside. */
    private val UNCLOSED = Regex("""\s*[(\[（【][^)\]）】]*$""")

    /**
     * Letters and digits, accents taken off Latin letters only — "Así" and
     * "Asi", "Llévame" and "Llevame" agree, while kana keep their dakuten.
     */
    fun key(s: String): String = NameText.key(s)

    private fun cleaned(title: String): String = title.replace(TRACK_NO, "").replace(EXTENSION, "").trim()

    fun titleKeys(title: String): Set<String> {
        val t = cleaned(title)
        val bare = t.replace(TILDE, " ").trim()
        val cut = t.replace(UNCLOSED, "").trim()
        return keysOf(t) +
            (if (bare != t && bare.isNotBlank()) keysOf(bare) else emptySet()) +
            (if (cut != t && cut.isNotBlank()) keysOf(cut) else emptySet())
    }

    /** A tag cut off at ID3v1's 30 characters, or inside a bracket: matched by how it starts. */
    private fun truncatedKey(title: String): String? {
        if (title.length != 30 && !UNCLOSED.containsMatchIn(title)) return null
        if (UNCLOSED.containsMatchIn(title) && title.trimEnd().endsWith(")")) return null
        return key(cleaned(title).replace(UNCLOSED, "")).takeIf { it.length >= 10 }
    }

    /**
     * How the title sounds, as romaji keys ("~" + [JapaneseReading.soundKey]):
     * "暁の車" and "Akatsuki no Kuruma" give the same one. Empty while the
     * kanji dictionary is loading.
     */
    fun soundKeys(title: String): Set<String> {
        val bare = title.replace(TILDE, " ").replace(NOTE, " ").replace(GUEST, "").trim()
        val names = (listOf(bare) + bare.split(SEPARATOR) +
            NOTE.findAll(title).map { it.value.trim().trim('(', ')', '[', ']', '（', '）', '【', '】') }
                .filter { inner -> versionNotes("($inner)").isEmpty() && statedKinds(inner).isEmpty() })
            .map { it.trim() }.filter { it.isNotEmpty() }
        return names.mapNotNull { n -> JapaneseReading.romaji(n)?.let(JapaneseReading::soundKey) }
            .filter { it.length >= 4 }
            .map { "~$it" }
            .toSet()
    }

    private fun computeKeys(title: String): Set<String> = titleKeys(title) + soundKeys(title)

    internal fun allKeys(title: String): Set<String> {
        allKeysCache[title]?.let { return it }
        val (out, whole) = JapaneseReading.reading { computeKeys(title) }
        // Kept once the reading dictionary is loaded (before, the readings are missing).
        if (whole) {
            if (allKeysCache.size > 4_000) allKeysCache.clear()
            allKeysCache[title] = out
        }
        return out
    }

    /** A title's keys, worked out once: reading every word of it in the dictionary is slow. */
    private val allKeysCache = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    /** BitChord Audio: every key a song goes by — its title's, and its other names' (romaji tables). */
    fun wantedKeys(title: String, artist: String): Set<String> =
        (listOf(title) + LyricAliases.queries("", title, artist).map { it.title }).flatMap(::allKeys).toSet()

    private fun keysOf(title: String): Set<String> {
        val base = title.replace(NOTE, " ").replace(GUEST, "").trim()
        val names = buildList {
            add(base)
            QUOTED.findAll(title).forEach { add(it.groupValues[1]) }
            addAll(base.split(SEPARATOR))
            // "Uta Choufugetsu (歌鳥風月)": the original title kept in brackets,
            // unless the bracket only says which version it is.
            NOTE.findAll(title).map { it.value.trim().trim('(', ')', '[', ']', '（', '）', '【', '】').trim() }
                .filter { inner ->
                    // BitChord Audio: "(without vocal)" is no name: every single's was "the same song".
                    inner.isNotEmpty() && versionNotes("($inner)").isEmpty() && statedKinds(inner).isEmpty() &&
                        !REMASTER_NOTE.containsMatchIn(inner) && !GUEST_ONLY.matches(inner)
                }
                .forEach { add(it) }
        }
        return names.map { key(it) }.filter { it.length >= 2 }.toSet()
    }

    private fun words(s: String): Set<String> =
        Normalizer.normalize(s.replace('$', 's'), Normalizer.Form.NFKD)
            .replace(NameText.MARKS, "")
            .lowercase(Locale.ROOT)
            .split(NameText.NOT_WORD)
            .filter { it.isNotEmpty() }
            .toSet()

    /** The same person or group, in any order of names or with a member list around it. */
    private class ArtistParsed(val names: List<Set<String>>, val fileKey: String)
    private val artistNamesMemo = java.util.concurrent.ConcurrentHashMap<String, ArtistParsed>()

    /**
     * BitChord Audio: an artist credit's names as word sets (a kanji name read as romaji too) and
     * its normalized [FileName.key], worked out once per credit — avoiding repeated Normalizer and
     * regex allocations during bulk artist comparisons.
     */
    private fun artistParsed(s: String): ArtistParsed {
        artistNamesMemo[s]?.let { return it }
        if (artistNamesMemo.size > 4_000) artistNamesMemo.clear()
        val names = s.split(ARTIST_SPLIT).flatMap { part ->
            // BitChord Audio: the name without its bracket is a name of its own: "AiM (前田愛)" is AiM,
            // which as part of a longer name is too short to tell anybody by.
            listOfNotNull(words(part), words(part.replace(ARTIST_NOTE, " ")), JapaneseReading.romajiWords(part))
        }.filter { it.isNotEmpty() }
        val out = ArtistParsed(names, FileName.key(s.replace('$', 's')))
        artistNamesMemo[s] = out
        return out
    }

    /** BitChord Audio: whether two songs share a name (either script, "Name - Its other script") and an artist. */
    fun sameName(a: Song, b: Song): Boolean {
        if (!sameArtist(a.artist, b.artist)) return false
        val names = titleKeys(b.title)
        return titleKeys(a.title).any { it in names }
    }

    fun sameArtist(a: String, b: String): Boolean {
        if (a == b || a.equals(b, ignoreCase = true)) return true
        // A name in kanji read as romaji words too: 森川美穂 = Miho Morikawa.
        val left = artistParsed(a)
        val right = artistParsed(b)
        for (x in left.names) for (y in right.names) {
            if (x == y) return true
            val shorter = if (x.size <= y.size) x else y
            val longer = if (shorter === x) y else x
            if (longer.containsAll(shorter) && shorter.joinToString("").length >= 4) return true
        }
        val ka = left.fileKey
        val kb = right.fileKey
        return ka.length >= 4 && kb.length >= 4 && (ka in kb || kb in ka)
    }

    // BitChord Audio: the index holds ids, not songs: every name of every file → the files'
    // ids; the few files a lookup finds are read from the library's database. Built once per
    // library ([WebDavRepository.version]), not again every time the list is read.
    @Volatile private var indexed: Map<String, List<String>>? = null
    @Volatile private var indexedOf: String? = null

    /**
     * BitChord Audio: the index let go of (it is built again at the next lookup) — when the
     * night's work is over, so the day doesn't start with the night's memory.
     */
    fun releaseIndex() {
        indexed = null
        indexedOf = null
        truncated = emptyList()
    }

    /** BitChord Audio: names in the index and files under them (for the memory census). */
    fun indexSize(): Pair<Int, Int>? = indexed?.let { m -> m.size to m.values.sumOf { it.size } }

    /** BitChord Audio: cached title key entries (for the memory census). */
    fun keyCacheSize(): Int = allKeysCache.size

    /** BitChord Audio: drops cached title keys and string memos under memory pressure. */
    fun clearKeyCache() {
        allKeysCache.clear()
        artistNamesMemo.clear()
        cjkMemo.clear()
        liveMemo.clear()
    }

    /** The alias tables' version the index was built with: new names, new index. */
    @Volatile
    private var indexedNames = -1

    /** Titles cut short ("…"), by the start they keep → the file's id. */
    @Volatile
    private var truncated: List<Pair<String, String>> = emptyList()

    /** The library by every name its songs go by; rebuilt when the library changes. */
    private fun index(): Map<String, List<String>> {
        current()?.let { return it }
        // BitChord Audio: one at a time: several songs asked for at once each built their own.
        return synchronized(indexLock) { current() ?: build() }
    }

    private val indexLock = Any()

    private fun namesVersion() = LyricAliases.version.value * 2 + if (JapaneseReading.ready) 1 else 0

    private fun current(): Map<String, List<String>>? =
        indexed?.takeIf { indexedOf == WebDavRepository.version() && indexedNames == namesVersion() }

    private fun build(): Map<String, List<String>> {
        // The kanji readings first: without them it was built, and built again as soon as they came.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) JapaneseReading.prepare()
        val names = namesVersion()
        val version = WebDavRepository.version()
        val map = HashMap<String, MutableList<String>>()
        val cut = ArrayList<Pair<String, String>>()
        WebDavRepository.forEachLight { song ->
            truncatedKey(song.title)?.let { cut += it to song.videoId }
            val titles = LyricAliases.queries(song.videoId, song.title, song.artist).map { it.title } + song.title
            // BitChord Audio: compute keys directly without filling allKeysCache with all 22k library titles.
            titles.flatMap(::computeKeys).toSet().forEach { k -> map.getOrPut(k) { ArrayList(2) } += song.videoId }
        }
        truncated = cut
        indexed = map
        indexedOf = version
        indexedNames = names
        return map
    }

    /**
     * Your files that are the song [title] by [artist] of [durationSec],
     * best first: lossless, then by bitrate.
     */
    /**
     * Your files that are the song [title] by [artist] of [durationSec] on
     * [album], best first: the same length, then lossless, then by bitrate.
     *
     * In stages: files with the song's name (in any of its names); of those,
     * the ones whose length agrees; then confirmed by any of —
     *  1. the artist (in either name order, a member list, a near spelling:
     *     "Porno Graffitti" / "Porno Graffiti");
     *  2. the album, with the length to [CONFIRM_DRIFT_SEC] seconds — which is
     *     how "浜崎あゆみ" turns out to be "Ayumi Hamasaki", and the pair is
     *     remembered ([ArtistLinks]) for every other song of hers;
     *  3. an artist pair remembered that way;
     *  4. an upload credited to its channel, by the length to 2 seconds.
     */
    fun matches(title: String, artist: String, durationSec: Int?, album: String? = null): List<Song> {
        val map = index()
        if (map.isEmpty()) return emptyList()
        // The song's other names too: your romaji tables pair "星屑" with "Hoshikuzu".
        val wanted = (listOf(title) + LyricAliases.queries("", title, artist).map { it.title })
            .flatMap(::allKeys).toSet()
        val full = key(cleaned(title))
        val cutOff = truncated.filter { (k, _) -> full.startsWith(k) }.map { it.second }
        val found = (wanted.flatMap { map[it].orEmpty() } + cutOff).distinct().mapNotNull { WebDavRepository.song(it) }
        return recordings(found, title, artist, durationSec, album)
            // BitChord Audio: the best copy of the recording wins, whichever
            // release it is filed under (a "Complete Best" at 320 kbps over the
            // original album at 160) — the versions that are other recordings
            // are already out above. The length agreeing to the second or so
            // comes first (it is that recording), then quality; the same album
            // only breaks a tie; audio files ahead of video files.
            .sortedWith(
                compareByDescending<Song> { file ->
                    val got = file.durationMillis().takeIf { it > 0 }?.let { (it / 1000).toInt() }
                    if (durationSec == null || got == null || abs(durationSec - got) <= CONFIRM_DRIFT_SEC) 1 else 0
                }
                    .thenByDescending { qualityRank(it, durationSec) }
                    .thenByDescending { if (sameAlbum(album, it.albumName)) 1 else 0 }
                    .thenBy { if (isVideoFile(it)) 1 else 0 },
            )
    }

    /**
     * BitChord Audio: whether [file], found some other way than by [matches] (a word search of
     * the library), is the song [title] by [artist]: they share a name, and the rest agrees as
     * [matches] asks. One rule for a file of yours, however it was found.
     */
    fun isSong(file: Song, title: String, artist: String, durationSec: Int?, album: String? = null): Boolean {
        val wanted = wantedKeys(title, artist)
        val names = LyricAliases.queries(file.videoId, file.title, file.artist).map { it.title } + file.title
        val named = names.any { name -> allKeys(name).any { it in wanted } } ||
            truncatedKey(file.title)?.let { key(cleaned(title)).startsWith(it) } == true
        return named && recordings(listOf(file), title, artist, durationSec, album).isNotEmpty()
    }

    /** Of [found], files with the song's name, the ones that are that recording: its length, its artist, its version. */
    private fun recordings(found: List<Song>, title: String, artist: String, durationSec: Int?, album: String?): List<Song> {
        // An official video runs longer than the song (intro, outro, a skit):
        // a file up to a quarter shorter (at least a minute) is still it.
        val videoUpload = VIDEO_UPLOAD.containsMatchIn(title)
        return found
            .filter { file ->
                val got = file.durationMillis().takeIf { it > 0 }?.let { (it / 1000).toInt() }
                // A length not known on one side: only the same artist under
                // the same name counts (checked below), off the same release; no guessing past that.
                if (durationSec == null || got == null) {
                    // BitChord Audio: a compilation's track is the song of its own album: the
                    // compilation's name says nothing about which file it is.
                    return@filter sameArtist(artist, file.artist) &&
                        !AlbumVersionContext.areIncompatibleAlbums(artist, album, file.albumName) &&
                        (album.isNullOrBlank() || sameAlbum(album, file.albumName) || com.music.bitchord.data.OwnLibrary.isCompilationName(album))
                }
                val limit = if (videoUpload && got < durationSec && got >= durationSec * 6 / 10) {
                    maxOf(60, durationSec / 4)
                } else {
                    MAX_DRIFT_SEC
                }
                abs(durationSec - got) <= limit
            }
            .filter { file ->
                // The tags' artist, its aliases, and the artist folder you
                // filed it in (a stage name over a real name in the tags).
                val artists = listOf(file.artist) +
                    LyricAliases.queries(file.videoId, file.title, file.artist).map { it.artist } +
                    listOfNotNull(WebDavRepository.artistFolderOf(file.videoId))
                val drift = durationSec?.let { want ->
                    file.durationMillis().takeIf { it > 0 }?.let { abs(want - (it / 1000).toInt()) }
                }
                val close = drift != null && drift <= CONFIRM_DRIFT_SEC
                // BitChord Audio: an album with both artists on it, each
                // under their own name (a soundtrack, a split, a compilation),
                // says they are two artists — not one under two names. Two
                // songs there with the same title are two songs.
                val bothOnAlbum = !artists.any { sameArtist(artist, it) } && hasOwnTracksOn(artist, file.albumName)
                when {
                    artists.any { sameArtist(artist, it) } -> true
                    bothOnAlbum -> false
                    close && artists.any { nearSpelling(artist, it) } -> true
                    close && sameAlbum(album, file.albumName) -> {
                        // Not from a row that names nobody: "Unknown artist"
                        // linked to one real artist would match every song
                        // that lost its credit to that artist's files.
                        if (!TrackMatcher.isPlaceholderArtist(artist)) ArtistLinks.learn(artist, file.artist)
                        true
                    }
                    close && artists.any { ArtistLinks.linked(artist, it) } -> true
                    UPLOADER.containsMatchIn(artist) && drift != null && drift <= UPLOADER_DRIFT_SEC -> true
                    else -> false
                }
            }
            // A live take, a TV-size cut, a karaoke or remix isn't the song
            // asked for unless its title says so too.
            .filter { file -> VERSION_WORDS.none { it in versionNotes(file.title) && it !in versionNotes(title) } }
            // A live album, a tribute or covers album holds other recordings.
            .filter { file -> !otherRecording(title, album, file) }
            // BitChord Audio: and the other way round — a live (or acoustic, remix…) song asked
            // for is never the studio file, and one concert's take is not another's.
            .filter { file ->
                val wantedAlbum = album ?: if (VIDEO_UPLOAD.containsMatchIn(title)) null else album
                sameRecording(title, wantedAlbum, null, file.title, file.albumName, null, lengthsChecked = true, artist = artist) ||
                    // A row that names no album (a video upload) says nothing of a live release;
                    // its title still has to say the same kind.
                    (wantedAlbum.isNullOrBlank() && kindsOf(title, null) == kindsOf(file.title, null) &&
                        kindsOf(file.title, file.albumName).isEmpty() &&
                        !AlbumVersionContext.isAlternateVersionAlbum(file.artist, file.albumName))
            }
    }

    /** BitChord Audio: your files with the song's name, in any of its names, whoever sings them. */
    fun titled(title: String, artist: String): List<Song> {
        val map = index()
        if (map.isEmpty()) return emptyList()
        return wantedKeys(title, artist).flatMap { map[it].orEmpty() }.distinct().take(300).mapNotNull { WebDavRepository.song(it) }
    }

    private const val CONFIRM_DRIFT_SEC = 2

    // ── BitChord Audio: one rule for "the same recording", used everywhere ──────────
    // A title shared is not a song shared. What a release says it is — live (and which
    // live), acoustic, remix, karaoke, a TV-size cut, a cover — has to agree on both
    // sides, whichever side says it; and the lengths have to agree to 2 seconds.

    private val KINDS = listOf(
        "live" to Regex("""(?<!love )\blive\b|ライブ|ライヴ|\bin concert\b|\bconcert\b|コンサート|\ben vivo\b|\bdirecto\b|\bunplugged\b|\btour\b|ツアー|\bfes\.?\b|\bfestival\b|フェス|\bbudokan\b|武道館|\bsession\b"""),
        "tribute" to Regex("""\btribute\b|トリビュート"""),
        "cover" to Regex("""\bcovers?\b|カバー|カヴァー"""),
        "remix" to Regex("""\bremix(es)?\b|リミックス|\bre-?mix\b"""),
        "acoustic" to Regex("""\bacoustic\b|\bac[uú]stic[oa]\b|アコースティック"""),
        "karaoke" to Regex("""\bkaraoke\b|カラオケ|\binstrumental\b|\binst\.?\b|インスト(?!ール)|\b(?:off|less|without|no|minus) vocals?\b"""),
        "orchestra" to Regex("""\borchestra|\bsymphonic\b|\bclassical\b|オーケストラ|\bpiano (ver|collection)"""),
        "short" to Regex("""\btv\s*size\b|tvサイズ|ｔｖサイズ|テレビサイズ|\bshort ver|\bradio edit\b"""),
        "demo" to Regex("""\bdemo\b|\bmaqueta\b"""),
    )

    private fun statedKinds(text: String): Set<String> =
        text.lowercase(Locale.ROOT).let { t -> KINDS.filter { (_, re) -> re.containsMatchIn(t) }.mapTo(HashSet()) { it.first } }

    private val REMASTER_NOTE = Regex("""\bremaster(?:ed|s)?\b|リマスター""", RegexOption.IGNORE_CASE)
    private val ORIGINAL_OR_ALBUM_VER = Regex("""\b(?:original|album|explicit|clean|radio|standard)\s+(?:ver\.?|versi[oó]n|version|mix|edit)\b|\boriginal\s+mix\b""", RegexOption.IGNORE_CASE)
    private val TITLE_ANNIVERSARY = Regex("""\b(?:aniversario|anniversary)\b""", RegexOption.IGNORE_CASE)
    private val TITLE_RERECORD = Regex(
        """\b(?:re-?record(?:ed|ing)?|regrab(?:ad[oa]|aci[oó]n)|reimagined|reworked|redux|revisited|nueva\s+versi[oó]n|new\s+version|taylor['’]?s\s+version)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TITLE_EDITION_OR_MIX = Regex(
        """\b(?:edici[oó]n\s+(?:especial|\d+)|special\s+edition|\d{4}\s+(?:ver\.?|versi[oó]n|version|mix|edit)|(?:ver\.?|versi[oó]n|version|mix|edit)\s+\d{4})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TITLE_EXPLICIT_VER = Regex("""\b(?:ver\.?|versi[oó]n|version)\b|バージョン|ヴァージョン""", RegexOption.IGNORE_CASE)

    /** Subtitle / lyric-translation markers stripped before dub detection so subtitled uploads aren't treated as dubs. */
    internal val SUBTITLE_NOISE = Regex(
        """(?iu)\b(?:sub(?:s|titulad[oa]s?)?|con\s+subt[ií]tulos|traducid[oa]s?|letra)\s*(?:al\s+|en\s+)?(?:espa[ñn]ol|espanol|castellano|latino|spanish|ingl[eé]s|ingles|english|franc[eé]s|frances|fran[cç]ais|french|italiano|italian|alem[aá]n|aleman|german|deutsch|portugu[eê]s|portuguese|romaji|es|sp|en)\b|\b(?:espa[ñn]ol|espanol|castellano|latino|spanish|ingl[eé]s|ingles|english|franc[eé]s|french|italiano|alem[aá]n|german|portugu[eê]s)\s+sub(?:s|titulad[oa]s?)?\b""",
    )
    private val DUB_FANDUB = Regex("""(?iu)\bfandubs?\b""")
    private val DUB_GENERIC = Regex("""(?iu)\bdoblajes?\b|\bdoblad[oa]\b|\bdub(?:bed)?\b""")
    private val DUB_PATH_DIR = Regex("""(?iu)(?:^|/)canciones\s+en\s+([^/]+)(?:/|$)""")
    private val DUB_ALBUM_CANCIONES = Regex("""(?iu)\bcanciones\s+en\s+(espa[ñn]ol|espanol|castellano|latino|ingl[eé]s|ingles|english|franc[eé]s|frances|fran[cç]ais|french|italiano|italian|alem[aá]n|aleman|german|deutsch|portugu[eê]s|portuguese|catal[aà]n?|galego|gallego|euskera)\b""")
    private val DUB_ALBUM_EN_LANG = Regex("""(?iu)\b(?:doblaje|canciones|openings?|endings?|op\s*\d*|ed\s*\d*)\b.*\ben\s+(espa[ñn]ol|espanol|castellano|latino)\b|\ben\s+(espa[ñn]ol|espanol|castellano|latino)\b.*\b(?:doblaje|canciones|openings?|endings?|op\s*\d*|ed\s*\d*)\b""")

    private val DUB_PHRASES: List<Pair<String, Regex>> = listOf(
        "dub:es-es" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:castellan[ao]|espa[ñn]ol(?:a)?\s+(?:de\s+)?espa[ñn]a)\b|\bcastellano\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:es-la" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:espa[ñn]ol\s+)?latin[ao]\b|\b(?:espa[ñn]ol\s+)?latino\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:es" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:espa[ñn]ol[a]?|spanish)\b|\b(?:espa[ñn]ol|espanol|spanish)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:en" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:ingl[eé]s|inglesa|english)\b|\b(?:english|ingl[eé]s|ingles)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:fr" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:franc[eé]s|francesa|fran[cç]ais|french)\b|\b(?:french|franc[eé]s|frances|fran[cç]ais)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:de" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:alem[aá]n|alemana|german|deutsch)\b|\b(?:german|deutsch|alem[aá]n|aleman)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:it" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:italiano|italiana|italian)\b|\b(?:italian|italiano)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:pt" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:portugu[eê]s|portuguesa|portuguese)\b|\b(?:portuguese|portugu[eê]s|portugues)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:ca" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:catal[aà]n?|catalan)\b|\b(?:catal[aà]n?|catalan)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:gl" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?(?:galego|gallego)\b|\b(?:galego|gallego)\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
        "dub:eu" to Regex("""(?iu)\bversi[oó]n\s+(?:en\s+)?euskera\b|\beuskera\s+(?:ver\.?|versi[oó]n|version|dub|opening|ending|op\s*\d*|ed\s*\d*)\b"""),
    )

    private val DUB_NOTE_QUALIFIERS: List<Pair<String, Regex>> = listOf(
        "dub:es-es" to Regex("""(?iu)\b(?:castellano|espa[ñn]ol\s+(?:de\s+)?espa[ñn]a|spanish\s+spain|es-es|esp)\b"""),
        "dub:es-la" to Regex("""(?iu)\b(?:espa[ñn]ol\s+latino|latino|latam|es-la|es-419|lat)\b"""),
        "dub:es" to Regex("""(?iu)\b(?:espa[ñn]ol|espanol|spanish)\b"""),
        "dub:en" to Regex("""(?iu)\b(?:english|ingl[eé]s|ingles)\b"""),
        "dub:fr" to Regex("""(?iu)\b(?:french|franc[eé]s|frances|fran[cç]ais)\b"""),
        "dub:de" to Regex("""(?iu)\b(?:german|deutsch|alem[aá]n|aleman)\b"""),
        "dub:it" to Regex("""(?iu)\b(?:italian|italiano)\b"""),
        "dub:pt" to Regex("""(?iu)\b(?:portuguese|portugu[eê]s|portugues)\b"""),
        "dub:ca" to Regex("""(?iu)\b(?:catal[aà]n?|catalan)\b"""),
        "dub:gl" to Regex("""(?iu)\b(?:galego|gallego)\b"""),
        "dub:eu" to Regex("""(?iu)\beuskera\b"""),
    )

    private val DUB_SHORT_CODE_EXACT = Regex("""(?iu)^\s*(es-es|es-la|es-419|es|sp|en)\s*$""")
    private val DUB_SHORT_CODE_PAIRED = Regex("""(?iu)\b(es|sp|en)\b.*\b(?:op|ed|opening|ending|dub|ver\.?|versi[oó]n|version)\b|\b(?:op|ed|opening|ending|dub|ver\.?|versi[oó]n|version)\b.*\b(es|sp|en)\b""")
    private val DUB_NOTES_SPLIT = Regex("""[(\[（【<＜]([^)\]）】>＞]*)[)\]）】>＞]""")
    private val DUB_DIR_SPLIT = Regex("""(?iu)/(?:fandubs?|doblajes?)(?:/|$)""")

    private fun dubTagForLanguageName(raw: String): String {
        val l = raw.lowercase(Locale.ROOT).trim()
        return when {
            l.contains("castellan") || l.contains("es-es") -> "dub:es-es"
            l.contains("latino") || l.contains("latam") || l.contains("es-la") || l.contains("es-419") -> "dub:es-la"
            l.contains("español") || l.contains("espanol") || l.contains("spanish") -> "dub:es"
            l.contains("inglés") || l.contains("ingles") || l.contains("english") -> "dub:en"
            l.contains("francés") || l.contains("frances") || l.contains("français") || l.contains("french") -> "dub:fr"
            l.contains("alemán") || l.contains("aleman") || l.contains("german") || l.contains("deutsch") -> "dub:de"
            l.contains("italiano") || l.contains("italian") -> "dub:it"
            l.contains("portugu") -> "dub:pt"
            l.contains("catal") -> "dub:ca"
            l.contains("galeg") || l.contains("galleg") -> "dub:gl"
            l.contains("euskera") -> "dub:eu"
            else -> "dub"
        }
    }

    /**
     * Dub/language/fandub version tags for [title] and optional [albumOrPath], ignoring
     * subtitle/lyric-translation markers ("sub español", "subtitulado") and plain Spanish titles.
     */
    fun dubTags(title: String, albumOrPath: String? = null): Set<String> {
        val out = LinkedHashSet<String>()
        val cleanTitle = SUBTITLE_NOISE.replace(title, " ")
        val cleanCtx = albumOrPath?.let { SUBTITLE_NOISE.replace(it, " ") }.orEmpty()

        if (DUB_FANDUB.containsMatchIn(cleanTitle) || DUB_FANDUB.containsMatchIn(cleanCtx)) out += "dub:fandub"
        if (DUB_GENERIC.containsMatchIn(cleanTitle) || DUB_GENERIC.containsMatchIn(cleanCtx)) out += "dub"

        for ((tag, re) in DUB_PHRASES) {
            if (re.containsMatchIn(cleanTitle)) out += tag
        }

        val notes = ArrayList<String>()
        DUB_NOTES_SPLIT.findAll(cleanTitle).forEach { notes += it.groupValues[1] }
        UNCLOSED.find(cleanTitle)?.value?.trim()?.drop(1)?.let { if (it.isNotBlank()) notes += it }
        SEPARATOR.split(cleanTitle).drop(1).forEach { if (it.isNotBlank()) notes += it }
        for (rawNote in notes) {
            val note = rawNote.trim()
            if (note.isEmpty()) continue
            for ((tag, re) in DUB_NOTE_QUALIFIERS) {
                if (re.containsMatchIn(note)) out += tag
            }
            DUB_SHORT_CODE_EXACT.matchEntire(note)?.groupValues?.get(1)?.lowercase(Locale.ROOT)?.let { code ->
                out += when (code) {
                    "es-es" -> "dub:es-es"
                    "es-la", "es-419" -> "dub:es-la"
                    "en" -> "dub:en"
                    else -> "dub:es"
                }
            }
            DUB_SHORT_CODE_PAIRED.find(note)?.let { m ->
                val code = (m.groupValues[1].ifEmpty { m.groupValues[2] }).lowercase(Locale.ROOT)
                out += if (code == "en") "dub:en" else "dub:es"
            }
        }

        if (cleanCtx.isNotEmpty()) {
            DUB_PATH_DIR.find(cleanCtx)?.groupValues?.get(1)?.let { out += dubTagForLanguageName(it) }
            if (DUB_DIR_SPLIT.containsMatchIn(cleanCtx)) {
                out += if (DUB_FANDUB.containsMatchIn(cleanCtx)) "dub:fandub" else "dub"
            }
            DUB_ALBUM_CANCIONES.find(cleanCtx)?.groupValues?.get(1)?.let { out += dubTagForLanguageName(it) }
            DUB_ALBUM_EN_LANG.find(cleanCtx)?.let { m ->
                val lang = m.groupValues[1].ifEmpty { m.groupValues[2] }
                out += dubTagForLanguageName(lang)
            }
        }

        // Specific Spanish dialect supersedes generic "dub:es".
        if ("dub:es-es" in out || "dub:es-la" in out) out.remove("dub:es")
        return out
    }

    /**
     * Track-title-only version markers (re-recordings, anniversary editions, dated mixes/versions).
     * Never read off the album name, so Best-Of / Anniversary compilations holding the original
     * studio recording still match the original track.
     */
    private fun titleVersionKinds(notes: String, baseKinds: Set<String>): Set<String> {
        val clean = notes.trim()
        if (clean.isEmpty()) return emptySet()
        val isRemaster = REMASTER_NOTE.containsMatchIn(clean)
        val out = LinkedHashSet<String>()
        if (!isRemaster && TITLE_ANNIVERSARY.containsMatchIn(clean)) out += "anniversary"
        if (TITLE_RERECORD.containsMatchIn(clean)) out += "rerecord"
        if (!isRemaster && !ORIGINAL_OR_ALBUM_VER.containsMatchIn(clean) && TITLE_EDITION_OR_MIX.containsMatchIn(clean)) out += "edition"
        if (out.isEmpty() && baseKinds.isEmpty() && !isRemaster && !ORIGINAL_OR_ALBUM_VER.containsMatchIn(clean) && TITLE_EXPLICIT_VER.containsMatchIn(clean)) {
            out += "altver"
        }
        return out
    }

    /** What kind of recording [title] off [album] is: "live", "remix", "anniversary", "dub:es-es"… — empty for the studio cut. */
    fun kindsOf(title: String, album: String?): Set<String> {
        // The title's bracketed notes and anything after a dash ("Song - Live at X"); the album whole.
        val notes = versionNotesRaw(title) + " " + (SEPARATOR.split(title).drop(1).joinToString(" "))
        val base = statedKinds(notes + " " + album.orEmpty())
        // Which language it is in is the version it names: "-English ver.-" and "(English)" are one.
        val dubs = dubTags(title, album)
        return base + titleVersionKinds(notes, base).let { if (dubs.isEmpty()) it else it - "altver" } + dubs
    }

    /**
     * Whether two copies are the same recording: the same kinds (see [kindsOf]); a live one
     * off the same live release (two concerts are two recordings); and, when both lengths
     * are known, the same one ([sameLength]). A length unknown on a side needs the same release.
     * Titles and artists are the caller's to have matched.
     */
    fun sameRecording(
        titleA: String, albumA: String?, secondsA: Int?,
        titleB: String, albumB: String?, secondsB: Int?,
        lengthsChecked: Boolean = false,
        artist: String? = null,
    ): Boolean {
        val ka = kindsOf(titleA, albumA)
        val kb = kindsOf(titleB, albumB)
        if (ka != kb) return false
        if ("live" in ka && !sameAlbum(albumA, albumB)) return false
        // BitChord Audio: "keep on" and "keep on ~tri.Version~" are two songs, whatever they last.
        if ((versionLabel(titleA) == null) != (versionLabel(titleB) == null)) return false
        if (!artist.isNullOrBlank() && AlbumVersionContext.areIncompatibleAlbums(artist, albumA, albumB)) return false
        if (lengthsChecked) return true
        if (secondsA != null && secondsB != null) {
            return sameLength(secondsA, secondsB) &&
                // More apart than a measure, the names have to be the same, notes included.
                (abs(secondsA - secondsB) <= MAX_DRIFT_SEC || otherNotes(titleA) == otherNotes(titleB))
        }
        return sameAlbum(albumA, albumB) || (albumA.isNullOrBlank() && albumB.isNullOrBlank())
    }

    /**
     * BitChord Audio: whether two lengths can be one recording's: to 2 seconds, or 4 in a song they
     * are a small part of. A single often ends in a few more seconds of silence than the album's or
     * the best-of's cut (its instrumentals too), and is the same take to the ear; in a short cue
     * those seconds are music.
     */
    internal fun sameLength(a: Int, b: Int): Boolean {
        val drift = abs(a - b)
        return drift <= MAX_DRIFT_SEC || drift <= SILENCE_SEC && drift * 50 <= minOf(a, b)
    }
    private const val SILENCE_SEC = 4

    /** What [title]'s brackets say but for guests and the name in the other script: "(2)", "(Summer)". */
    private fun otherNotes(title: String): Set<String> {
        val cjk = hasCjk(title.replace(NOTE, " "))
        return DUB_NOTES_SPLIT.findAll(title).map { it.groupValues[1].trim() }
            .filter { hasCjk(it) == cjk && !GUEST_ONLY.matches(it) }.map(::key).toSet()
    }

    /** The version words of [title], as a key, for telling two titles apart ("Album version" too): "" when it has none. */
    internal fun statedVersion(title: String): String {
        val notes = otherNotes(title).sorted().joinToString("")
        return if (TITLE_EXPLICIT_VER.containsMatchIn(title)) notes + key(title) else notes
    }

    private val LABEL = Regex("""[~〜～]([^~〜～]+)[~〜～]?|\s[-–—](?=[^\s\-–—])([^\-–—]+)[-–—]?\s*$""")
    private val LABEL_WORD = Regex("""\b(ver|version|versi[oó]n|mix|remix|arrange|edit|edition|edici[oó]n|instrumental|inst|karaoke|(?:off|less) vocal)\b|バージョン|ヴァージョン|カラオケ""")

    /**
     * BitChord Audio: the version a title names outside brackets, as a key: "keep on ~tri.Version~"
     * and "keep on -tri. Version" → "triversion". Null when it names none, or only says it is the
     * original or the album's. (Bracketed notes are [kindsOf]'s.)
     */
    internal fun versionLabel(title: String): String? = LABEL.findAll(title)
        .map { Normalizer.normalize(it.groupValues[1].ifEmpty { it.groupValues[2] }, Normalizer.Form.NFKC).lowercase(Locale.ROOT) }
        .firstOrNull { LABEL_WORD.containsMatchIn(it) && !ORIGINAL_OR_ALBUM_VER.containsMatchIn(it) }
        ?.let(::key)?.takeIf { it.isNotEmpty() }

    /** The bracketed notes of [title], as written (lower-cased). */
    internal fun versionNotesRaw(title: String): String =
        DUB_NOTES_SPLIT.findAll(title).joinToString(" ") { it.groupValues[1] } +
            " " + (UNCLOSED.find(title)?.value?.trim()?.drop(1) ?: "")

    /** Whether your library has songs by [artist] (under that name) on [album]. */
    private fun hasOwnTracksOn(artist: String, album: String?): Boolean {
        if (album.isNullOrBlank()) return false
        return WebDavRepository.albumCredits().any { (name, artists) -> sameAlbum(album, name) && artists.any { sameArtist(artist, it) } }
    }

    private val VIDEO_UPLOAD = Regex(
        """(official|oficial|music|lyric)\s*(music\s*)?(video|vídeo|clip|mv)|music\s*clip|\bm/?v\b|vídeo\s+oficial|video\s+oficial""",
        RegexOption.IGNORE_CASE,
    )

    /** "The Soul Extreme EP" / "The Soul Extreme EP(初回限定盤)": the same release. */
    /** An album name's key, its notes dropped — worked out once per name. */
    private val albumKeyMemo = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun albumKey(name: String): String {
        albumKeyMemo[name]?.let { return it }
        if (albumKeyMemo.size > 30_000) albumKeyMemo.clear()
        return key(name.replace(NOTE, " ")).also { albumKeyMemo[name] = it }
    }

    fun sameAlbum(a: String?, b: String?): Boolean {
        val x = a?.let(::albumKey).orEmpty()
        val y = b?.let(::albumKey).orEmpty()
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        // BitChord Audio: a live release is never the studio one, however alike the names.
        if (isLiveRelease(a!!) != isLiveRelease(b!!)) return false
        if (minOf(x.length, y.length) < 5 || !(x in y || y in x)) return false
        // BitChord Audio: one name inside another is the same album only when what is left
        // is an edition ("… (Deluxe Edition)", "… Remastered 2019", "… Disc 2") — not
        // another album that starts the same ("Fiction" vs "FictionJunction 2010-2013 The BEST").
        val wa = albumWords(a!!)
        val wb = albumWords(b!!)
        if (hasCjk(a) || hasCjk(b)) {
            return minOf(x.length, y.length).toDouble() / maxOf(x.length, y.length) >= 0.6
        }
        val (short, long) = if (wa.size <= wb.size) wa to wb else wb to wa
        if (short.isEmpty()) return false
        val at = (0..long.size - short.size).firstOrNull { i -> long.subList(i, i + short.size) == short } ?: return false
        val rest = long.subList(0, at) + long.subList(at + short.size, long.size)
        return rest.all { it in EDITION || it.all(Char::isDigit) }
    }

    private fun albumWords(s: String) = s.replace(NOTE, " ").lowercase()
        .split(NameText.NOT_WORD).filter { it.isNotEmpty() }

    private val EDITION = setOf(
        "deluxe", "edition", "remaster", "remastered", "remasters", "version", "ver", "disc", "disk", "cd", "bonus",
        "track", "tracks", "special", "limited", "anniversary", "expanded", "edit", "original", "standard", "complete",
        "the", "a", "an", "de", "of", "ep", "single", "reissue", "mono", "stereo", "hi", "res", "explicit", "clean",
        "digital", "japan", "japanese", "international", "import", "type", "regular", "first", "press",
    )

    private val LIVE_RELEASE = Regex(
        """(?i)\blive\b|\bconcert\b|\bunplugged\b|\ben (vivo|directo)\b|\btour\b|ライブ|ライヴ|コンサート|公演|演唱会""",
    )

    /** BitChord Audio: whether an album (or a track) name says it is a live recording. */
    fun isLiveRelease(name: String): Boolean {
        liveMemo[name]?.let { return it }
        if (liveMemo.size > 4_000) liveMemo.clear()
        return LIVE_RELEASE.containsMatchIn(name).also { liveMemo[name] = it }
    }

    private val liveMemo = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private val CJK = Regex("""[\p{IsHan}\p{IsHiragana}\p{IsKatakana}\p{IsHangul}]""")
    private val cjkMemo = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * BitChord Audio: whether a name is written in kanji, kana or hangul — worked out once
     * per name: the Library tab weighs every album of yours against every album it shows.
     */
    fun hasCjk(name: String): Boolean {
        cjkMemo[name]?.let { return it }
        if (cjkMemo.size > 4_000) cjkMemo.clear()
        return CJK.containsMatchIn(name).also { cjkMemo[name] = it }
    }

    /** One letter apart, more or less: at least 85% alike as letters and digits. */
    fun nearSpelling(a: String, b: String): Boolean {
        val x = FileName.key(a.replace('$', 's'))
        val y = FileName.key(b.replace('$', 's'))
        if (x.length < 5 || y.length < 5) return false
        val d = levenshtein(x, y)
        return 1.0 - d.toDouble() / maxOf(x.length, y.length) >= 0.85
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }

    /**
     * Whether [file] is another recording than the song [title] from [album]:
     * its album is a live, tribute, cover, remix, acoustic or karaoke release
     * and the song's own title and album say nothing of the kind.
     */
    fun otherRecording(title: String, album: String?, file: Song): Boolean {
        val fileAlbum = file.albumName?.lowercase(Locale.ROOT) ?: return false
        val wanted = (title + " " + album.orEmpty()).lowercase(Locale.ROOT)
        return ALBUM_VERSION.any { it.containsMatchIn(fileAlbum) && !it.containsMatchIn(wanted) }
    }

    private val ALBUM_VERSION = listOf(
        """\blive\b|ライブ|ライヴ|\bin concert\b|\ben vivo\b|\bdirecto\b|\bunplugged\b""",
        """\btribute\b|トリビュート""",
        """\bcovers?\b|カバー|カヴァー""",
        """\bremix(es)?\b|リミックス""",
        """\bacoustic\b|\bac[uú]stic[oa]\b|アコースティック""",
        """\bkaraoke\b|カラオケ|\binstrumental\b|\boff vocal\b""",
        """\borchestra|\bsymphonic\b|オーケストラ|\bpiano (ver|collection)""",
    ).map { Regex(it) }

    private val VERSION_WORDS = listOf(
        "live", "tv", "size", "karaoke", "instrumental", "inst", "off vocal", "remix", "mix", "acoustic",
        "acústica", "acústico", "acustica", "acustico", "demo", "maqueta", "short", "ver", "version", "versión",
        "edit", "edición", "edicion", "edition", "aniversario", "anniversary", "cover", "directo", "en vivo",
        "regrabación", "regrabacion", "regrabada", "regrabado",
        "rerecorded", "rerecording", "re-recorded", "re-recording", "reimagined", "reworked", "redux", "revisited",
    )

    private val VERSION_WORD = Regex("""\b(${VERSION_WORDS.joinToString("|") { Regex.escape(it) }})\b""")

    /** The bracketed notes of a title, lower-cased: "(TV Live)" → "tv live". */
    /** Japanese version notes, read as the words above: （さくらバージョン） is a "version". */
    private val JAPANESE_VERSION = listOf(
        "バージョン" to "version", "ヴァージョン" to "version", "ライブ" to "live", "カラオケ" to "karaoke",
        "インスト" to "instrumental", "リミックス" to "remix", "テレビサイズ" to "tv size", "TVサイズ" to "tv size",
        "ＴＶサイズ" to "tv size", "アコースティック" to "acoustic",
    )

    private fun versionNotes(title: String): String =
        (DUB_NOTES_SPLIT.findAll(
            JAPANESE_VERSION.fold(title) { t, (jp, en) -> t.replace(jp, " $en ") },
        ).map { it.groupValues[1] } +
            // A bracket cut off by the tag still says what it is: "(Directo Pri".
            listOfNotNull(UNCLOSED.find(title)?.value?.trim()?.drop(1)))
            .joinToString(" ")
            .lowercase(Locale.ROOT)
            .let { notes -> VERSION_WORD.findAll(notes).joinToString(" ") { it.value } }

    private fun isVideoFile(song: Song): Boolean {
        val ext = com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(song.videoId)
            ?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        return ext in setOf("webm", "mp4", "mkv", "mov")
    }

    /**
     * Whether a file of yours should play for this song over YouTube's copy —
     * a downloaded one included — judged from what is known on the device:
     * the listener's pick, else the rule in Settings applied to the best
     * matching file's quality.
     */
    /** The file of yours to play for this song, or why there is none. */
    sealed interface Verdict
    data class Play(val file: Song) : Verdict
    /** [unheard]: the file it would be, once heard to be the same recording ([HeardLinks]). */
    data class Keep(val reason: String, val unheard: Song? = null) : Verdict

    fun decide(
        title: String,
        artist: String,
        durationSec: Int?,
        album: String? = null,
        videoId: String? = null,
        // BitChord Audio: YouTube won't play this song here — your file is the copy.
        youTubeRefused: Boolean = false,
    ): Verdict {
        // A copy picked by hand from another source holds without pCloud.
        (PreferredSource.get(title, artist, album, durationSec) as? PreferredSource.Chosen)
            ?.takeUnless { NotSame.blocked(videoId, it.song.videoId) }?.let { return Play(it.song) }
        if (!WebDavRepository.isConfigured()) return Keep("pCloud not connected")
        val librarySize = WebDavRepository.count()
        val hintSong = videoId?.let {
            Song(
                videoId = it,
                title = title,
                artist = artist,
                thumbnailUrl = null,
                durationText = durationSec?.takeIf { s -> s > 0 }?.let { s -> "%d:%02d".format(s / 60, s % 60) },
                albumName = album,
            )
        }
        // BitChord Audio: a song the song links place in the Mac's library needs no listing.
        if (librarySize == 0 && com.music.bitchord.data.library.LibraryLinks.libraryFileFor(videoId, hintSong) == null) return Keep("pCloud library not loaded yet")
        when (val choice = PreferredSource.get(title, artist, album, durationSec)) {
            PreferredSource.YouTube -> if (!youTubeRefused) return Keep("you chose YouTube for this song")
            is PreferredSource.Chosen -> if (!NotSame.blocked(videoId, choice.song.videoId) && !com.music.bitchord.data.library.LibraryRoot.outside(choice.song.videoId)) return Play(choice.song)
            is PreferredSource.File -> if (!NotSame.blocked(videoId, choice.id)) {
                WebDavRepository.song(choice.id)?.let { return Play(it) }
            }
            null -> Unit
        }
        val pref = com.music.bitchord.data.settings.AppSettings.sourcePreference.value
        if (!youTubeRefused && pref == com.music.bitchord.data.settings.AppSettings.SOURCE_YOUTUBE_FIRST) return Keep("Settings: YouTube first")
        val videoUpload = VIDEO_UPLOAD.containsMatchIn(title)
        // Worked out before for this song (see SourceMap): no matching again.
        val known = videoId?.let { SourceMap.lookup(it, hintSong) }
            ?.takeUnless { NotSame.blocked(videoId, it.file) }
            // A remembered "no file" is asked again when YouTube refuses the song.
            ?.takeUnless { youTubeRefused && it.file == null }
        val knownFile = known?.file?.let(SourceMap::fileSong)?.takeIf { f ->
            val fSec = f.durationMillis().takeIf { it > 0 }?.let { (it / 1000).toInt() }
            val sameKinds = kindsOf(title, album) == kindsOf(f.title, f.albumName.takeIf { !album.isNullOrBlank() })
            val sameLen = videoUpload || durationSec == null || fSec == null || abs(durationSec - fSec) <= 4
            sameKinds && sameLen && !AlbumVersionContext.areIncompatibleAlbums(artist, album, f.albumName)
        }
        val best = if (known != null && (known.file == null || knownFile != null)) {
            knownFile
                ?: videoId?.let(HeardLinks::sameFileFor)?.let(WebDavRepository::song)
                ?: return Keep("no file of yours matches ($librarySize songs in your library)")
        } else {
            // BitChord Audio: never one you said is another song.
            matches(title, artist, durationSec, album).firstOrNull { !NotSame.blocked(videoId, it.videoId) }
                .also { found -> videoId?.let { SourceMap.record(it, found) } }
                ?: videoId?.let(HeardLinks::sameFileFor)?.let(WebDavRepository::song)
                ?: return Keep("no file of yours matches ($librarySize songs in your library)")
        }
        // BitChord Audio: found by its name, it is only this song once both have been heard. A video
        // has its own length and often its own mix: its names go on deciding.
        if (!youTubeRefused && !videoUpload) when (HeardLinks.answer(videoId, durationSec, album, best)) {
            HeardLinks.Answer.YES -> Unit
            HeardLinks.Answer.NO -> return Keep("your file of that name is another recording")
            HeardLinks.Answer.ASK -> return Keep("your file of that name hasn't been compared with this song yet", unheard = best)
        }
        if (youTubeRefused || pref == com.music.bitchord.data.settings.AppSettings.SOURCE_OWN_FIRST) return Play(best)
        val rank = qualityRank(best, durationSec)
        // A better copy than your file, where one plays: JioSaavn's 320 kbps,
        // when it's on for playback and the map knows it has the song.
        val saavnPlays = SourceMap.saavnPlayable()
        val saavn = videoId?.let(SourceMap::entry)?.saavn
        if (rank < 9_000 && saavnPlays && saavn != null && SourceMap.SAAVN_KBPS > rank) {
            return Keep("JioSaavn has a better copy (${SourceMap.SAAVN_KBPS} kbps) than your file ($rank kbps)")
        }
        // Your file: lossless, at or above your threshold, or simply better than YouTube's.
        val youtube = RemoteLibrarySource.youTubeKbps(videoId)
        return if (rank >= RemoteLibrarySource.MIN_KBPS || rank > youtube) {
            Play(best)
        } else {
            Keep(
                "best file of yours is ${if (rank > 0) "$rank kbps" else "of unknown bitrate"}, " +
                    "not above YouTube's $youtube kbps",
            )
        }
    }

    fun beatsYouTube(title: String, artist: String, durationSec: Int?, album: String? = null, videoId: String? = null): Boolean =
        decide(title, artist, durationSec, album, videoId) is Play

    private val KBPS = Regex("""(\d{2,4})\s*kbps""", RegexOption.IGNORE_CASE)

    /**
     * Lossless as 9000+, else the bitrate — from the tags as last read
     * ([com.music.bitchord.data.remote.RemoteTagStore]), not the library row,
     * which can predate the bitrate being read; else the file's size over its
     * length; else whatever the row's label says.
     */
    fun qualityRank(song: Song, durationSec: Int? = null): Int {
        if (song.sourceHiRes) return 10_000
        val url = com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(song.videoId)
        val tags = url?.let { com.music.bitchord.data.remote.RemoteTagStore.get(it, com.music.bitchord.data.remote.RemoteTagStore.Stamp(null, null)) }
        if (tags?.lossless == true) return 9_000
        tags?.kbps?.takeIf { it > 0 }?.let { return it }
        val q = song.sourceQuality.orEmpty()
        if (listOf("FLAC", "ALAC", "WAV", "AIFF").any { it in q.uppercase(Locale.ROOT) }) return 9_000
        KBPS.find(q)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        // Before the tags are read: the file's size (from the folder listing)
        // over the song's length — the file's own, else the song asked for.
        val size = url?.let { com.music.bitchord.data.remote.RemoteTagStore.sizeOf(it) ?: WebDavRepository.sizeOf(it) }
        val ms = tags?.durationMs?.takeIf { it > 1000 }
            ?: song.durationMillis().takeIf { it > 1000 }
            ?: durationSec?.takeIf { it > 0 }?.let { it * 1000L }
        if (size != null && ms != null) return (size * 8 / ms).toInt()
        return 0
    }
}
