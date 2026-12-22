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
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("[\\u0300-\\u036f]"), ""),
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
        for (p in name.split(" - ")) {
            val open = out.lastOrNull()?.let { l -> l.count { it in "([" } > l.count { it in ")]" } } == true
            if (open) out[out.lastIndex] = out.last() + " - " + p else out += p
        }
        return out.map { it.trim() }.filter { it.isNotEmpty() }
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
        return if (artist == song.artist && (album == null || album == song.albumName)) song else song.copy(artist = artist, albumName = album ?: song.albumName)
    }
}
