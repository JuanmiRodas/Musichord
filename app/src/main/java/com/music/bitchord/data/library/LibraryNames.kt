package com.music.bitchord.data.library

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.FileName
import com.music.bitchord.data.webdav.WebDavConfig

/**
 * BitChord Audio: what a library file is called by its path alone, read the one way the library
 * writes it: "[series - ][NN - |OP01 - ]Title - Artist[ - Album][ - Year]". For a file whose tags
 * or song links aren't at hand; and to tell when a name kept for it is no artist but a folder
 * ("Anime", "Otros artistas", "Naruto"), a number or its album.
 */
object LibraryNames {

    data class Names(val title: String, val artist: String?, val album: String?)

    /** Folders that sort the library and name nobody. */
    private val SORTING = setOf(
        "anime", "otrosartistas", "openings", "endings", "variousartists", "varios", "variosartistas",
        "soundtrack", "soundtracks", "ost", "singles", "recopilatories", "peliculas", "videojuegos", "albums",
        "citypop", "jpop", "ingles", "espanol", "frances", "fandubs", "charactersongs", "other", "lives",
        "sinidentificar", "unknownartist", "bandassonoras", "80senespana", "clasicaybandassonoras",
    )

    private val YEAR = Regex("^(19|20)[0-9]{2}$")
    private val NUMBER = Regex("^[0-9]{1,3}([-.][0-9]{1,3})?$")
    private val LEADING_NUMBER = Regex("""^\s*[0-9]{1,3}([-.][0-9]{1,3})?(\s*[.\-_)]\s+|\s+-\s+)""")
    private val LEADING_YEAR = Regex("""^\s*(19|20)[0-9]{2} - (?=[0-9]{1,3} - )""")
    /** What a song is in its series: "OP01", "ED 2", "Insert", "Movie 12 OP", "OP01 (TV size)". */
    private val ROLE = Regex(
        """(?i)^(op|ed|sp|opening|ending|in|insert|insert song|movie|ost|tv|ova|cover|b-side|character song|image song|theme|main theme)""" +
            """(\s*[0-9]+)?(\s*(op|ed|&)\s*[0-9]*)*(\s*\([^)]*\))?$""",
    )

    /** Letters and digits of [s], accents gone. */
    private fun plain(s: String): String = FileName.key(
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).filter { it !in '\u0300'..'\u036f' },
    )

    fun isSorting(name: String): Boolean = plain(name) in SORTING

    /** The names in [path], a file's path in the library ("Anime/K-On!/K-On! - OP01 - …mp3"). */
    fun of(path: String): Names {
        val folders = path.split('/').dropLast(1)
        var base = path.substringAfterLast('/').let { it.substringBeforeLast('.').ifBlank { it } }.trim()
        val whole = base
        base = base.replaceFirst(LEADING_YEAR, "").replaceFirst(LEADING_NUMBER, "")
        // The series first ("ef - a tale of memories - ED09 - …"), when what the song is in it follows.
        folders.lastOrNull { base.startsWith("$it - ") && ROLE.matches(split(base.removePrefix("$it - ")).firstOrNull().orEmpty()) }
            ?.let { base = base.removePrefix("$it - ") }
        val parts = split(base).toMutableList()
        if (parts.size > 1 && YEAR.matches(parts.last())) parts.removeAt(parts.lastIndex)
        // "Dragon Ball Daima - ED 01 - …": a series that isn't quite its folder's name.
        if (parts.size > 3 && ROLE.matches(parts[1]) && !ROLE.matches(parts[0])) repeat(2) { parts.removeAt(0) }
        else if (parts.size > 1 && ROLE.matches(parts[0])) parts.removeAt(0)
        if (parts.isEmpty()) return Names(whole, null, null)
        // The part after the title, or a later one its artist's folder names: a title with a " - ",
        // or in two scripts. (The last part named by a folder is as often the album: "… - K-on".)
        val named = folders.map(::plain).filterTo(HashSet()) { it.isNotEmpty() && it !in SORTING }
        val at = (1 until parts.size).firstOrNull { plain(parts[it]) in named }
            ?.takeIf { it < parts.lastIndex || japanese(parts[0]) != japanese(parts[1]) } ?: 1
        return Names(parts.take(at).joinToString(" - "), parts.getOrNull(at), parts.getOrNull(at + 1))
    }

    private fun japanese(s: String) = s.any { it.code in 0x3040..0x30FF || it.code in 0x3400..0x9FFF }

    /** [name] at its " - ", but not inside a bracket. */
    private fun split(name: String): List<String> {
        val out = ArrayList<String>()
        for (p in FileName.parts(name)) {
            val open = out.lastOrNull()?.let { l -> l.count { it in "([" } > l.count { it in ")]" } } == true
            if (open) out[out.lastIndex] = out.last() + " - " + p else out += p
        }
        return out.map { it.trim() }.filter { it.isNotEmpty() }
    }

    // ── BitChord Audio: "<series> Openings" is no album ──

    private const val ROLE_WORD = "(?:op|ed|end|openings?|endings?)"
    /** Also "One Piece OP/END Single", which names no song. */
    private val ROLE_ALBUM = Regex("""(?i)^(.+?)\s+(openings|endings|pel[ií]culas|$ROLE_WORD(\s*[/&]\s*$ROLE_WORD)*\s+singles?)$""")
    private val DISC_FOLDER = Regex("""(?i)^\s*(disc|disk|cd|dvd|bd)\s*[-_.]?\s*\d+\b.*$""")
    /** A folder's part that says what the release is, not its name: "Inuyasha OP1 Single", "Single", "ED 2". */
    private val RELEASE_MARK = Regex("""(?i)\bsingle\b|\b(op|ed)\s*\d+\b""")
    private val SERIES_FOLDER = Regex("""/([^/]+)/(?:Openings|Endings|Pel[^/]*culas)/""")

    /** The library's series, as [plain] writes them: the folders with an "Openings" or "Endings" of their own. */
    @Volatile private var series: Set<String> = emptySet()

    /** Learns the library's series from its files' ids. */
    internal fun learnSeries(ids: Sequence<String>) {
        val raw = HashSet<String>()
        for (id in ids) SERIES_FOLDER.find(id)?.let { raw += it.groupValues[1] }
        series = raw.mapTo(HashSet()) { plain(runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it)) }
            .filterTo(HashSet()) { it.isNotEmpty() && it !in SORTING }
    }

    /** Whether [name] is one of the library's series. */
    fun isSeries(name: String): Boolean = plain(name) in series

    /** Whether [album] is worth asking [isRoleAlbum] about, before working out a file's path. */
    fun looksRole(album: String?): Boolean = album != null && ROLE_ALBUM.matches(album.trim())

    /**
     * Whether [album] only says what the song is in its series ("Inuyasha Openings"): the folder
     * openings are kept in, left in many files' tags, and nothing anybody released. The name before
     * it has to be a series of the library or a folder of [path]: "Happy Endings" is an album.
     */
    fun isRoleAlbum(album: String?, path: String?): Boolean {
        val name = album?.trim()?.let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFC) } ?: return false
        val of = plain(ROLE_ALBUM.matchEntire(name)?.groupValues?.get(1) ?: return false)
        if (of.isEmpty()) return false
        return of in series || path?.split('/')?.dropLast(1)?.any { plain(it) == of || plain(it.substringBefore(" (")) == of } == true
    }

    /**
     * The release the file at [path] is on, by its folder, else by its own name; null when neither
     * says. [tagged] is the "<series> Openings" its tags have: that series is no release either.
     */
    fun releaseOf(path: String, tagged: String? = null): String? {
        val names = of(path)
        val folders = path.split('/').dropLast(1)
        val at = folders.indexOfLast { !DISC_FOLDER.matches(it) }
        val artist = plain(names.artist.orEmpty())
        val show = tagged?.let { ROLE_ALBUM.matchEntire(it.trim()) }?.let { plain(it.groupValues[1]) }
        fun real(s: String?) = s?.trim()?.takeIf {
            plain(it).isNotEmpty() && !isSorting(it) && plain(it) !in series && plain(it) != show && !isRoleAlbum(it, path) && plain(it) != artist
        }
        // The top folder is a series' or an artist's, never a release.
        val folder = folders.getOrNull(at)?.takeIf { at > 0 && real(it) != null }
        return real(folder?.let { releaseName(it, artist) }) ?: real(names.album?.let { releaseName(it, artist) })
    }

    /** "Inuyasha OP1 Single - Change the World", "2005 - TAO - <artist>": the release's own name. */
    private fun releaseName(folder: String, artist: String): String {
        var parts = split(folder)
        val mark = parts.dropLast(1).indexOfLast { RELEASE_MARK.containsMatchIn(it) || ROLE.matches(it) }
        parts = parts.drop(mark + 1)
        if (parts.size > 1 && YEAR.matches(parts.first())) parts = parts.drop(1)
        if (parts.size > 1 && plain(parts.last()) == artist) parts = parts.dropLast(1)
        return parts.joinToString(" - ")
    }

    /** Whether the file at [path] is straight in its artist's (or series') folder, in no release's. */
    fun isLoose(path: String): Boolean = path.count { it == '/' } == 1

    /** Whether the file at [path] is filed as a single's. */
    fun inSingles(path: String): Boolean = path.split('/').dropLast(1).any { plain(it) == "singles" || com.music.bitchord.data.ArtistReleases.namedSingle(it) }

    /**
     * The songs among [listed] whose album isn't what it should be, each with the right one (null
     * for none). Id → album. First what [official] says ([LibraryLinks.fileNames]). Then those
     * tagged with a series' openings or endings: what the rest of its folder says, else
     * [releaseOf].
     */
    internal fun realAlbums(listed: List<Song>, official: Map<String, Pair<String, String?>> = emptyMap()): Map<String, String?> {
        learnSeries(listed.asSequence().map { it.videoId })
        val out = HashMap<String, String?>()
        val songs = if (official.isEmpty()) listed else listed.map { s ->
            val album = official[WebDavConfig.pathKey(s.videoId)]?.second ?: return@map s
            val real = album.takeIf { it.isNotEmpty() }
            if (real == s.albumName) s else s.copy(albumName = real).also { out[s.videoId] = real }
        }
        out += roleAlbums(songs)
        return out
    }

    private fun roleAlbums(songs: List<Song>): Map<String, String?> {
        val wrong = songs.filter { looksRole(it.albumName) }
            .mapNotNull { s -> pathOf(s.videoId)?.takeIf { isRoleAlbum(s.albumName, it) }?.let { s to it } }
        if (wrong.isEmpty()) return emptyMap()
        val ids = wrong.mapTo(HashSet()) { it.first.videoId }
        fun folder(id: String) = id.substringBeforeLast('/')
        val folders = wrong.mapTo(HashSet()) { folder(it.first.videoId) }
        val beside = songs.filter { it.videoId !in ids && !it.albumName.isNullOrBlank() && folder(it.videoId) in folders }.groupBy { folder(it.videoId) }
        return wrong.associate { (s, path) ->
            val name = releaseOf(path, s.albumName)
            // The folder's other files only where it is one release's, not a folder of loose songs.
            val others = beside[folder(s.videoId)].orEmpty().mapNotNull { it.albumName }.groupingBy { it }.eachCount()
            val agreed = others.entries.maxByOrNull { it.value }?.key?.takeIf { others.size == 1 || name != null && plain(it) == plain(name) }
            s.videoId to if (path.count { it == '/' } > 1 && name != null) agreed ?: name else name
        }
    }

    /** Whether [artist] is no artist of the file at [path]: a folder it is in, a number, what it is in its series, its album. */
    fun isNoArtist(artist: String, path: String): Boolean {
        val a = plain(artist)
        if (a.isEmpty() || a in SORTING || NUMBER.matches(artist.trim()) || ROLE.matches(artist.trim())) return true
        val names = of(path)
        val own = plain(names.artist ?: return false)
        if (own.isEmpty() || a in own || own in a) return false
        return a == plain(names.album.orEmpty()) || path.split('/').dropLast(1).any { plain(it) == a }
    }

    /** The path in the library of the file [id], or null when it isn't a file of the library. */
    fun pathOf(id: String): String? {
        val url = WebDavConfig.fileUrlOf(id) ?: return null
        val decoded = runCatching { java.net.URLDecoder.decode(url.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: return null
        return LibraryRoot.relative(decoded)?.let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFC) }
    }

    /**
     * [song], a file of the library, by the artist and on the album the song links give it; for a
     * file they don't have, an artist that is none ([isNoArtist]) becomes the one its tags give,
     * else its name. Any other song as it is.
     */
    fun named(song: Song): Song {
        if (!WebDavConfig.isWebDavId(song.videoId)) return song
        val path = pathOf(song.videoId) ?: return song
        fun real(s: Song?) = s?.artist?.takeUnless { it.isBlank() || isSorting(it) || NUMBER.matches(it.trim()) || ROLE.matches(it.trim()) }
        val linked = runCatching { LibraryLinks.recFor(song.videoId) }.getOrNull()
        val official = linked?.let { r -> r.artist.takeUnless { it.isBlank() || isSorting(it) } }
        // An album only for the file itself: the recording's other places are on theirs.
        val album = linked?.album?.takeIf { LibraryLinks.fileIdOf(linked.file)?.let(WebDavConfig::pathKey) == WebDavConfig.pathKey(song.videoId) }
        val artist = official ?: if (!isNoArtist(song.artist, path)) song.artist else
            runCatching { real(com.music.bitchord.data.webdav.WebDavRepository.song(song.videoId)) }.getOrNull() ?: of(path).artist ?: song.artist
        val named = if (album == null) song.albumName else album.takeIf { it.isNotEmpty() }
        return if (artist == song.artist && named == song.albumName) song else song.copy(artist = artist, albumName = named)
    }
}
