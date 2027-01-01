package com.music.bitchord.data.library

import com.music.bitchord.data.sources.OwnFileMatcher
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: folders of loose songs (a game's, "Rarezas") that the mapping files as if each were
 * one release. Such a "release" has the name and the cover of one of its songs, and gave them to all
 * the others. What its songs say tells them apart: each carries its own picture and is from another
 * album. Neither its cover nor its name is then any song's: each keeps its own.
 */
object Gatherings {

    /** What a song filed under a release says of itself: the album and artist it goes by, the picture in its file. */
    class Track(val album: String?, val artist: String?, val picture: String? = null)

    /** One of them in covers.json: its id, its folder, its cover's file name and its title. */
    class Found(val release: String, val folder: String, val cover: String, val title: String)

    /** [covers]: each cover's file name → the titles it was given under. */
    private class Known(val releases: Set<String>, val folders: Set<String>, val covers: Map<String, Set<String>>)

    /** Those of covers.json ([LibraryCovers]). */
    @Volatile private var mapped = Known(emptySet(), emptySet(), emptyMap())

    /** Those found on a series page in this run: release → its cover's file name. */
    private val onPages = ConcurrentHashMap<String, String>()

    fun set(found: List<Found>) {
        mapped = Known(
            found.mapTo(HashSet()) { it.release }, found.mapTo(HashSet()) { it.folder },
            found.groupBy({ it.cover }, { it.title }).mapValues { it.value.toSet() },
        )
    }

    fun note(release: String, cover: String?) { onPages[release] = cover?.let(::fileOf).orEmpty() }

    fun isRelease(id: String?): Boolean = id != null && (id in mapped.releases || onPages.containsKey(id))

    fun isFolder(folder: String?): Boolean = folder != null && folder in mapped.folders

    /** Whether the page [browseId] ("dir:<folder>") is that of such a folder. */
    fun isPage(browseId: String?): Boolean =
        browseId != null && Releases.isFolderAlbum(browseId) && isFolder(LibraryCovers.norm(Releases.folderParts(browseId).first))

    /** Whether [cover] (its address in pCloud, or its path in covers.json) is the one such a folder was given. */
    fun isCover(cover: String?): Boolean {
        if (cover.isNullOrEmpty() || (mapped.covers.isEmpty() && onPages.isEmpty())) return false
        val file = fileOf(cover)
        return file.isNotEmpty() && (file in mapped.covers || onPages.containsValue(file))
    }

    /**
     * The same for the song whose file is [path]: the one the cover was taken from keeps it, told by its
     * file's name ("12 - Believe - AI - What's Goin' On A.I.m4a").
     */
    fun isCover(cover: String?, path: String?): Boolean {
        if (!isCover(cover)) return false
        val name = path?.substringAfterLast('/')?.substringBeforeLast('.')?.let(OwnFileMatcher::key) ?: return true
        return mapped.covers[fileOf(cover!!)].orEmpty().none { t -> OwnFileMatcher.key(t).let { it.length >= FEW && name.endsWith(it) } }
    }

    internal fun fileOf(cover: String): String = cover.substringBefore('#').substringAfterLast('/')

    private const val FEW = 3

    /**
     * Whether [tracks], filed under one release, are loose songs. Their pictures have to differ (when
     * none is known, both albums and artists do), and the albums they say they are on too — their
     * artists, when they don't say: a soundtrack whose files carry one picture, or an album whose
     * files carry its singles', is a release. [named]: whether their folder is called as it is ([isNamed]).
     */
    fun gathers(tracks: List<Track>, named: Boolean = true): Boolean {
        if (tracks.size < FEW) return false
        val pictures = tracks.mapNotNull { t -> t.picture?.takeIf { it.isNotBlank() } }
        if (pictures.isNotEmpty() && !differ(pictures) { a, b -> a == b }) return false
        val albums = tracks.mapNotNull { t -> t.album?.replace(DISC, "")?.takeIf { it.isNotBlank() } }
        val others = differ(albums, OwnFileMatcher::sameAlbum)
        // Songs that say they are on one album are, whoever sings each. Unless the folder isn't called
        // so: the mapping then wrote that name, one song's album, on all of them.
        if (albums.size >= FEW && !others && named) return false
        if (pictures.isNotEmpty() && others) return true
        return differ(tracks.mapNotNull { t -> t.artist?.takeIf { it.isNotBlank() } }, OwnFileMatcher::sameArtist) && (others || pictures.isNotEmpty())
    }

    /** Whether [folder] is called as the release [title], in any of the spellings either has. */
    internal fun isNamed(folder: String, title: String): Boolean {
        val own = OwnFileMatcher.allKeys(folder.trimEnd('/').substringAfterLast('/').replace(NUMBER, ""))
        val names = OwnFileMatcher.allKeys(title)
        return own.any { a -> names.any { b -> a == b || (minOf(a.length, b.length) >= 4 && (a in b || b in a)) } }
    }

    /** "2006 - " or "01 - " before a folder's name. */
    private val NUMBER = Regex("""^\d{1,4}(?:[-.]\d{2}){0,2}\s*[-.]\s+""")

    /** "… Disc 2" at the end of an album's name: its discs are one album. */
    private val DISC = Regex("""(?i)[\s,:(\[-]*\b(?:disc|disk|cd|disco)\s*\d+\s*[)\]]?\s*$""")

    /** At least [FEW] different ones, and none of them most of the songs'. */
    internal fun differ(values: List<String>, same: (String, String) -> Boolean): Boolean {
        val kinds = ArrayList<Pair<String, Int>>()
        for ((value, times) in values.groupingBy { it }.eachCount()) {
            val at = kinds.indexOfFirst { same(it.first, value) }
            if (at < 0) kinds += value to times else kinds[at] = kinds[at].first to kinds[at].second + times
        }
        return kinds.size >= FEW && kinds.maxOf { it.second } * 2 <= values.size
    }
}
