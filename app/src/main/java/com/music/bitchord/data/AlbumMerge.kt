package com.music.bitchord.data

import com.music.bitchord.data.AlbumAppearances.Album
import com.music.bitchord.data.library.Releases
import com.music.bitchord.data.sources.OwnFileMatcher

/**
 * BitChord Audio: one list of the albums a song is on, out of several that name them each their
 * way: each release once, with the page, cover, kind and date any of them knew; official releases
 * come first, then oldest first.
 *
 * A single and the album of the same name ("First Love") are two releases.
 */
internal object AlbumMerge {

    private val ORDER = listOf("single", "ep", "album", "soundtrack", "compilation")

    fun merge(songTitle: String, albums: List<Album>): List<Album> {
        val out = ArrayList<Album>()
        for (a in albums) {
            if (a.name.isBlank()) continue
            // The very page first: a name alone may fit two releases.
            val at = out.indexOfFirst { it.browseId != null && it.browseId == a.browseId }.takeIf { it >= 0 }
                ?: out.indexOfFirst { sameRelease(it, a, songTitle) }
            if (at < 0) out += a else out[at] = out[at].filledFrom(a)
        }
        return out.sortedWith(
            compareBy<Album> { Releases.officialRank(it.browseId, it.name, it.source) }
                .thenBy { it.date?.take(4) ?: "9999" }
                .thenBy { ORDER.indexOf(it.type).let { i -> if (i < 0) ORDER.size else i } }
                .thenBy { it.date.orEmpty() },
        )
    }

    private fun Album.filledFrom(o: Album): Album {
        val otherMoreOfficial = Releases.officialRank(o.browseId, o.name, o.source) < Releases.officialRank(browseId, name, source)
        return if (otherMoreOfficial) {
            copy(
                browseId = o.browseId ?: browseId,
                source = o.source.ifBlank { source },
                cover = o.cover ?: cover,
                type = o.type ?: type,
                date = o.date ?: date,
            )
        } else {
            copy(
                browseId = browseId ?: o.browseId,
                source = source.ifBlank { o.source },
                cover = cover ?: o.cover,
                type = type ?: o.type,
                date = date ?: o.date,
            )
        }
    }

    private fun small(type: String) = type == "single" || type == "ep"

    private fun sameRelease(a: Album, b: Album, songTitle: String): Boolean {
        val kinds = a.type != null && b.type != null
        if (kinds && small(a.type!!) != small(b.type!!)) return false
        if (OwnFileMatcher.isLiveRelease(a.name) != OwnFileMatcher.isLiveRelease(b.name)) return false
        // Two pages of YouTube Music's: one release only under the very same name (it keeps
        // several of some), and not when either could be the single or its album.
        if (isRelease(a) && isRelease(b)) {
            return OwnFileMatcher.key(a.name) == OwnFileMatcher.key(b.name) && (kinds || !namedAfter(a.name, songTitle))
        }
        return names(a.name).any { x -> names(b.name).any { y -> OwnLibrary.sameAlbum(x, y) } }
    }

    private fun isRelease(a: Album) = a.browseId?.startsWith("MPREb") == true

    private fun namedAfter(album: String, title: String): Boolean {
        val keys = OwnFileMatcher.allKeys(title)
        return OwnFileMatcher.allKeys(album).any { it in keys }
    }

    private val BRACKET = Regex("""[(\[（【]([^)\]）】]+)[)\]）】]""")

    /** An album's name, and the same in the other script its brackets give: "BAD Mode (BADモード)". */
    private fun names(name: String): List<String> {
        val bare = name.replace(BRACKET, " ").trim()
        return listOf(name) + BRACKET.findAll(name).map { it.groupValues[1].trim() }
            .filter { bare.isNotEmpty() && OwnFileMatcher.hasCjk(it) != OwnFileMatcher.hasCjk(bare) && OwnFileMatcher.hasCjk(it) }
    }
}
