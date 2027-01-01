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

    private class Known(val releases: Set<String>, val folders: Set<String>, val covers: Set<String>)

    /** Those of covers.json ([LibraryCovers]). */
    @Volatile private var mapped = Known(emptySet(), emptySet(), emptySet())

    /** Those found on a series page in this run: release → its cover's file name. */
    private val onPages = ConcurrentHashMap<String, String>()

    fun set(releases: Set<String>, folders: Set<String>, covers: Set<String>) {
        mapped = Known(releases, folders, covers)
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

    internal fun fileOf(cover: String): String = cover.substringBefore('#').substringAfterLast('/')

    private const val FEW = 3

    /**
     * Whether [tracks], filed under one release, are loose songs. Their pictures have to differ (when
     * none is known, both albums and artists do), and the albums they say they are on too — their
     * artists, when they don't say: a soundtrack whose files carry one picture, or an album whose
     * files carry its singles', is a release.
     */
    fun gathers(tracks: List<Track>): Boolean {
        if (tracks.size < FEW) return false
        val pictures = tracks.mapNotNull { t -> t.picture?.takeIf { it.isNotBlank() } }
        if (pictures.isNotEmpty() && !differ(pictures) { a, b -> a == b }) return false
        val albums = tracks.mapNotNull { t -> t.album?.replace(DISC, "")?.takeIf { it.isNotBlank() } }
        val others = differ(albums, OwnFileMatcher::sameAlbum)
        // Songs that say they are on one album are, whoever sings each.
        if (albums.size >= FEW && !others) return false
        if (pictures.isNotEmpty() && others) return true
        return differ(tracks.mapNotNull { t -> t.artist?.takeIf { it.isNotBlank() } }, OwnFileMatcher::sameArtist) && (others || pictures.isNotEmpty())
    }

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
