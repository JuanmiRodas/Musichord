package com.music.bitchord.data.library

import com.music.bitchord.data.remote.FileName
import com.music.bitchord.data.sources.OwnFileMatcher
import java.text.Normalizer

/**
 * BitChord Audio: where a new song goes in the library (Biblioteca), worked out from its folders
 * alone: the artist's folder, the release's in it, and the name its file gets
 * ([StarredToLibrary]). Paths are relative to the library, NFC. Whatever isn't clear is said to
 * be so ([Found.Several], [Found.None]); nothing here guesses.
 */
object LibraryFiling {

    sealed interface Found {
        data class One(val path: String) : Found
        data class Several(val paths: List<String>) : Found
        data object None : Found
    }

    /** The folder an artist keeps their side projects in ("L'Arc~en~Ciel/Proyectos paralelos/HYDE"). */
    fun isProjects(name: String): Boolean = FileName.key(name) in setOf("proyectosparalelos", "sideprojects")

    private fun isSingles(name: String): Boolean = FileName.key(name) in setOf("singles", "sencillos")

    /** Folders at the top of the library that hold no artist's music. */
    private val NOBODY = setOf(
        "lyrics", "bitchordplaylists", "claudeoutputs", "geminioutputs", "playlists", "covers", "unknown", "unknownartist", "sinidentificar",
    )

    private fun nobody(name: String): Boolean = name.startsWith(".") || FileName.key(name) in NOBODY || LibraryNames.isSorting(name)

    // ── Who is credited ────────────────────────────────────────────────────

    private val CREDITS = Regex("""\s*(?:,|、|&|＆|;|/|×|(?<=])\s*:|\s(?:feat\.?|ft\.?|featuring|with|con|x)\s)\s*""", RegexOption.IGNORE_CASE)

    /** The artists of a credit, the main one first: [refs] when YouTube names each, else the credit taken apart. */
    fun credited(credit: String, refs: List<String> = emptyList()): List<String> {
        val named = refs.map { it.trim() }.filter { it.isNotEmpty() }
        return (if (named.size > 1) named else credit.split(CREDITS).map { it.trim(' ', '(', ')') }.filter { it.isNotEmpty() }).distinct()
    }

    // ── The artist's folder ────────────────────────────────────────────────

    /** The artists' folders among [folders] (and the ones above them): the library's own, "Otros artistas/<kind>/<artist>" and side projects. */
    fun artistFolders(folders: Collection<String>, isSeries: (String) -> Boolean = { false }): List<String> {
        val out = LinkedHashSet<String>()
        for (f in folders) {
            val p = f.split('/').filter { it.isNotEmpty() }
            val top = p.firstOrNull() ?: continue
            if (ArtistFolders.isOtherArtists(top)) {
                val at = if (p.size > 1 && LibraryNames.isSorting(p[1])) 2 else 1
                if (p.size > at && !nobody(p[at])) out += p.take(at + 1).joinToString("/")
                continue
            }
            if (nobody(top) || isSeries(top)) continue
            out += top
            val projects = p.indexOfFirst(::isProjects)
            if (projects in 1 until p.lastIndex) out += p.take(projects + 2).joinToString("/")
        }
        return out.toList()
    }

    /** "SawanoHiroyuki[nZk]" is Hiroyuki Sawano: the same Latin words, run together in either order. */
    internal fun runTogether(a: String, b: String): Boolean {
        fun plain(s: String) = s.replace(Regex("""[(\[（【][^)\]）】]*[)\]）】]?"""), " ").trim()
        fun one(whole: String, apart: String): Boolean {
            val k = FileName.key(plain(whole))
            val w = plain(apart).split(Regex("""[\s\-]+""")).map(FileName::key).filter { it.isNotEmpty() }
            if (k.length < 8 || w.size !in 2..3 || w.sumOf { it.length } != k.length) return false
            return orders(w).any { it.joinToString("") == k }
        }
        return one(a, b) || one(b, a)
    }

    private fun orders(w: List<String>): List<List<String>> =
        if (w.size < 2) listOf(w) else w.indices.flatMap { i -> orders(w.filterIndexed { j, _ -> j != i }).map { listOf(w[i]) + it } }

    /**
     * The folder of [artist] among [folders], by its name. Two of the same artist: the one with
     * most of their files ([filesIn]), when there is no doubt about it.
     */
    fun folderOf(artist: String, folders: List<String>, same: (String, String) -> Boolean, filesIn: (String) -> Int): Found {
        if (FileName.key(artist).isEmpty()) return Found.None
        val hits = folders.filter { f -> f.substringAfterLast('/').let { same(artist, it) || runTogether(artist, it) } }
        if (hits.isEmpty()) return Found.None
        if (hits.size == 1) return Found.One(hits[0])
        val by = hits.map { it to filesIn(it) }.sortedByDescending { it.second }
        return if (by[0].second >= 3 && by[0].second >= 3 * by[1].second) Found.One(by[0].first) else Found.Several(by.map { it.first })
    }

    /** The one of [folders] the file or folder [path] is under: the nearest above it. */
    fun under(path: String, folders: Collection<String>): String? =
        folders.filter { path == it || path.startsWith("$it/") }.maxByOrNull { it.length }

    // ── The release's folder ───────────────────────────────────────────────

    /** What a song came out on. */
    data class Release(val title: String, val year: Int?, val single: Boolean)

    private val DATED = Regex("""^((?:19|20)\d{2})(?:[-.]\d{2}){0,2}\s+-\s+(.+)$""")

    /** The folders under [root] with music right in them (a disc's counts as its album's), from [files], the paths under it. */
    fun releaseFolders(root: String, files: Collection<String>): List<String> = files
        .filter { it.startsWith("$root/") }
        .map { ArtistFolders.release(it.substringBeforeLast('/')) }
        .filter { f ->
            f.startsWith("$root/") && f.removePrefix("$root/").split('/').let { p ->
                // Not another artist's, kept inside this one's.
                p.none(::isProjects) && !LibraryNames.isSorting(p.last())
            }
        }.distinct()

    /** The folder of [release] among [folders] ([releaseFolders]). */
    fun releaseFolder(folders: List<String>, release: Release, sameAlbum: (String, String) -> Boolean = OwnFileMatcher::sameAlbum): Found {
        class Hit(val path: String, val exact: Boolean, val year: Int?, val single: Boolean)
        val hits = folders.mapNotNull { f ->
            val name = f.substringAfterLast('/')
            val dated = DATED.matchEntire(name)
            val title = dated?.groupValues?.get(2) ?: name
            val year = dated?.groupValues?.get(1)?.toInt()
            val exact = OwnFileMatcher.key(title).let { it.isNotEmpty() && it == OwnFileMatcher.key(release.title) }
            if (!exact && !sameAlbum(title, release.title)) return@mapNotNull null
            // A single and the album named after it, years apart, are two releases.
            if (year != null && release.year != null && kotlin.math.abs(year - release.year) > 1) return@mapNotNull null
            Hit(f, exact, year, f.split('/').dropLast(1).any(::isSingles))
        }
        var left = hits
        for (rule in listOf<(Hit) -> Boolean>({ it.exact }, { it.year == release.year }, { it.single == release.single })) {
            if (left.size > 1) left = left.filter(rule).ifEmpty { left }
        }
        return when (left.size) {
            0 -> Found.None
            1 -> Found.One(left[0].path)
            else -> Found.Several(left.map { it.path })
        }
    }

    /** The folder [release] would get under [root]: with the artist's singles when it is one and they keep them apart ([folders]: every folder there). */
    fun newReleaseFolder(root: String, folders: Collection<String>, release: Release): String {
        val name = clean((release.year?.let { "$it - " } ?: "") + release.title, 200)
        val singles = if (release.single) folders.firstOrNull { it.substringBeforeLast('/', "") == root && isSingles(it.substringAfterLast('/')) } else null
        return "${singles ?: root}/$name"
    }

    /** The album [id] when YouTube Music has it; null for one of a series' page ("series:anime/hack#album/rel:…"). */
    fun youtubeAlbum(id: String?): String? = id?.takeUnless { it.startsWith("series:") }

    private val THEMES = setOf("openings", "endings", "movies", "inserts")

    /**
     * Where a song of a series goes in its folder [root], when it isn't there: a theme among the
     * singles, by its own name and artist as the others there; anything else by its release.
     */
    fun seriesFolder(root: String, folders: Collection<String>, section: String?, title: String, artist: String, release: Release): String =
        if (release.single || section in THEMES) newReleaseFolder(root, folders, Release("$title - $artist", release.year, single = true))
        else newReleaseFolder(root, folders, release)

    private val DUBS = mapOf("es" to "cancionesenespanol", "en" to "cancioneseningles")

    /** The folder of [root] for songs sung in the language of [tags] ("Canciones en español"), when it has one. */
    fun dubsFolder(root: String, folders: Collection<String>, tags: Set<String>): String? {
        val lang = tags.firstNotNullOfOrNull { t -> t.removePrefix("dub:").substringBefore('-').takeIf { t.startsWith("dub:") && it in DUBS } } ?: return null
        return folders.firstOrNull { f ->
            f.substringBeforeLast('/', "") == root &&
                FileName.key(Normalizer.normalize(f.substringAfterLast('/'), Normalizer.Form.NFD).filter { it !in '\u0300'..'\u036f' }) == DUBS[lang]
        }
    }

    /** "en español", of "One Piece/Canciones en español". */
    fun inLanguage(folder: String): String = Normalizer.normalize(folder.substringAfterLast('/').substringAfter(' '), Normalizer.Form.NFC)

    // ── The file ───────────────────────────────────────────────────────────

    /** "01 - Title - Artist - Album - 2026.m4a", or "Title - Artist.m4a" when [noAlbum] is true (e.g. dubs folders). */
    fun fileName(number: Int?, title: String, artist: String, release: Release, ext: String, noAlbum: Boolean = false): String {
        val year = release.year?.let { " - $it" }.orEmpty()
        val start = number?.takeIf { it > 0 }?.let { it.toString().padStart(2, '0') + " - " }.orEmpty()
        val song = clean(title, 90)
        val by = clean(artist, 60)
        if (noAlbum) return "$start$song - $by$year.$ext"
        val on = clean(release.title, 70)
        return "$start$song - $by - $on$year.$ext"
    }

    private val NOT_IN_A_NAME = Regex("""[\\/:*?"<>|\x00-\x1F]""")

    /** [s] as a name in the library, of at most [bytes] bytes, as [FileNameBytes] counts them. */
    internal fun clean(s: String, bytes: Int): String {
        val t = Normalizer.normalize(s, Normalizer.Form.NFC).replace(NOT_IN_A_NAME, "_").replace(Regex("""\s+"""), " ").trim()
        return com.music.bitchord.data.text.FileNameBytes.fit(t, bytes).trim(' ', '.').ifEmpty { "_" }
    }

    /** The file or alias of [files] that is [title] already, whatever its number and album. */
    fun sameSong(title: String, files: Collection<String>): String? {
        val key = OwnFileMatcher.key(title).takeIf { it.isNotEmpty() } ?: return null
        return files.firstOrNull { OwnFileMatcher.key(LibraryNames.of(it).title) == key }
    }

    // ── What the assistant says ────────────────────────────────────────────

    /** [answer] as one of [offered], and nothing else: a path it made up is no answer. */
    fun offered(answer: String?, offered: Collection<String>): String? {
        val a = answer?.let { Normalizer.normalize(it, Normalizer.Form.NFC).trim().trim('/') }?.takeIf { it.isNotEmpty() } ?: return null
        return offered.firstOrNull { it == a } ?: offered.singleOrNull { it.equals(a, ignoreCase = true) }
    }
}
