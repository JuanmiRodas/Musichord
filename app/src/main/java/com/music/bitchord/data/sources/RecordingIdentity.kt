package com.music.bitchord.data.sources

import com.music.bitchord.data.SongVersions
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlin.math.abs

/**
 * BitChord Audio: what recording a copy is, and whether two copies tied by an id are clearly two
 * recordings after all. One rule for the star, the shared hearts, the download mark and every list.
 *
 * A file is the recording it holds, wherever it is listed: a series page, an album folder's alias
 * or a compilation shows it under that release's name, and judged by that name the very file a
 * like belongs to was taken for another version (and its star showed empty). So a file is weighed
 * by its own details ([of]), never by those of the list it is in.
 */
object RecordingIdentity {

    /** Lengths further apart than this are two recordings (a video's length says nothing). */
    private const val MAX_DRIFT_SEC = 4.5

    /** [song] as its own file says it is; itself when it isn't a file of yours. */
    fun of(song: Song): Song {
        if (!WebDavConfig.isWebDavId(song.videoId)) return song
        LibraryLinks.recFor(song.videoId)?.let { return LibraryLinks.asRecorded(it, song) }
        val file = runCatching { WebDavRepository.song(song.videoId) }.getOrNull() ?: return song
        return song.copy(
            albumName = file.albumName?.takeIf { it.isNotBlank() } ?: song.albumName,
            durationText = file.durationText?.takeIf { it.isNotBlank() } ?: song.durationText,
        )
    }

    /**
     * Whether [song] is clearly another recording than the one described: another artist (a
     * cover), another kind of version, a release of other versions, or another length.
     * [folder]: the artist whose folder the described file is in, who made the song even when it is
     * credited to its singer. [loneAlbum]: what [song]'s album says of it (live, a tribute…) counts even when the other
     * side's album isn't known.
     *
     * The two are tied already, by an id, so what one side merely words otherwise is no conflict:
     * a song off the very same release is that song under another credit (its singer, its composer,
     * its group), and a version only one title names is the same when the other's album names it.
     */
    fun conflicts(title: String, artist: String, album: String?, seconds: Double?, song: Song, video: Boolean = false, loneAlbum: Boolean = true, folder: String? = null): Boolean {
        val its = secondsOf(song.durationText).takeUnless { video || song.isVideo || SongVersions.looksLikeVideo(song) }
        val drift = if (seconds != null && seconds > 0 && its != null) abs(seconds - its) else null
        val sameRelease = sameRelease(title, album, song)
        if (otherArtist(title, artist, album, song)) {
            val filedThere = filedUnder(folder, song.artist) && !namedAfter(album, title) ||
                filedUnder(LibraryLinks.recFor(song.videoId)?.let(LibraryLinks::folderOf), artist) && !namedAfter(song.albumName, song.title)
            if (drift == null || drift > (if (sameRelease) SAME_RELEASE_ARTIST_SEC else if (filedThere) SAME_SEC else -1.0)) return true
        }
        var sameVersion = false
        if (title.isNotBlank() && song.title.isNotBlank()) {
            val mineAlbum = album.takeIf { !song.albumName.isNullOrBlank() }
            val itsAlbum = song.albumName.takeIf { loneAlbum || !album.isNullOrBlank() }
            val mine = OwnFileMatcher.kindsOf(title, mineAlbum)
            val theirs = OwnFileMatcher.kindsOf(song.title, itsAlbum)
            if ((mine - theirs).any { !onlyWording(it, title, artist, "${song.title} ${song.albumName.orEmpty()}", drift, sameRelease) }) return true
            if ((theirs - mine).any { !onlyWording(it, song.title, artist, "$title ${album.orEmpty()}", drift, sameRelease) }) return true
            if (otherNumber(title, song.title)) return true
            sameVersion = mine.isNotEmpty() && mine == theirs
        }
        // Two albums whose other songs differ are only a hint: lengths that agree know better,
        // unless one of the two is an album of new versions and the names don't tell which this is.
        // BitChord Audio: short-circuit before computing the artist's album profile when it cannot change the verdict.
        val by = artist.ifBlank { song.artist }
        if (!(drift != null && drift <= SAME_SEC && sameVersion) &&
            AlbumVersionContext.areIncompatibleAlbums(by, album, song.albumName) &&
            (drift == null || drift > SAME_SEC || !sameVersion &&
                (AlbumVersionContext.isAlternateVersionAlbum(by, album) || AlbumVersionContext.isAlternateVersionAlbum(by, song.albumName)))
        ) return true
        return drift != null && drift > if (sameRelease) SAME_RELEASE_DRIFT_SEC else MAX_DRIFT_SEC
    }

    /** Both off one release, named by more than the song's own title (a cover's single is called that too). */
    private fun sameRelease(title: String, album: String?, song: Song): Boolean {
        if (album.isNullOrBlank() || song.albumName.isNullOrBlank() || !OwnFileMatcher.sameAlbum(album, song.albumName)) return false
        return !namedAfter(album, title) && !namedAfter(album, song.title)
    }

    /** Whether [album] is the single of [title] (or unknown), which a cover's is called just the same. */
    private fun namedAfter(album: String?, title: String): Boolean {
        if (album.isNullOrBlank()) return true
        val names = OwnFileMatcher.titleKeys(title)
        return OwnFileMatcher.key(album) in names || OwnFileMatcher.titleKeys(album).any { it in names }
    }

    private fun otherArtist(title: String, artist: String, album: String?, song: Song): Boolean {
        if (!LibraryLinks.isOtherArtist(artist, song.artist) || ArtistLinks.linked(artist, song.artist)) return false
        if (album.isNullOrBlank() && namedIn(title, song.artist) || song.albumName.isNullOrBlank() && namedIn(song.title, artist)) return false
        val names = namesOf(artist)
        return names.none { a -> namesOf(song.artist).any { b -> sameSpelling(a, b) } }
    }

    /** An upload (it has no album) under a channel's name, with [artist] in its [title]. */
    private fun namedIn(title: String, artist: String): Boolean {
        val words = " " + spaced(title) + " "
        return artist.split(',', '&', '/', '、').map(::spaced).any { it.length >= 5 && " $it " in words }
    }

    private fun filedUnder(folder: String?, artist: String): Boolean =
        !folder.isNullOrBlank() && artist.isNotBlank() && !LibraryLinks.isOtherArtist(folder, artist)

    private fun namesOf(artist: String): List<List<String>> = artist.split(',', '&', '/', '、', '(', ')', '（', '）', ':')
        .map { n -> n.trim().split(' ', '-').map(OwnFileMatcher::key).filter { it.isNotEmpty() }.sorted() }.filter { it.isNotEmpty() }

    /** One name in two romanizations ("Ohnuki" and "Onuki", "Shizuka" and "Sizuka"): a letter apart, two in a long one. */
    private fun sameSpelling(a: List<String>, b: List<String>): Boolean {
        val x = a.joinToString("")
        val y = b.joinToString("")
        val shorter = minOf(x.length, y.length)
        val most = if (shorter >= 14) 2 else if (shorter >= 8) 1 else return false
        if (abs(x.length - y.length) > most) return false
        var row = IntArray(y.length + 1) { it }
        for (i in 1..x.length) {
            val next = IntArray(y.length + 1)
            next[0] = i
            for (j in 1..y.length) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1)
            row = next
        }
        return row[y.length] <= most
    }

    /**
     * Whether [kind], which only the copy called [title] has, is a matter of wording: the lengths
     * agree, and both are off the same release or the other copy's names ([other]) say that
     * version too ("Song - 4.0 Version" off "4.0"). Never an instrumental, a remix, a demo…
     */
    private fun onlyWording(kind: String, title: String, artist: String, other: String, drift: Double?, sameRelease: Boolean): Boolean {
        if (drift == null) return false
        return when (kind) {
            "short" -> drift <= SAME_SEC
            // Its album is one of covers; the song itself doesn't say it is one.
            "cover" -> drift <= SAME_RELEASE_ARTIST_SEC && kind !in OwnFileMatcher.kindsOf(title, null)
            "altver", "edition", "live", "anniversary" -> {
                if (sameRelease) return drift <= SAME_RELEASE_DRIFT_SEC
                if (drift > MAX_DRIFT_SEC - 1) return false
                val words = wordsOf(OwnFileMatcher.versionNotesRaw(title)).filterNotTo(HashSet()) { ORDINAL.matches(it) } - wordsOf(artist) - COMMON
                if (words.isEmpty()) return kind == "altver" && drift <= SAME_SEC
                val there = wordsOf(other)
                words.count { it in there } * 2 >= words.size
            }
            else -> false
        }
    }

    private fun spaced(text: String): String = WORD.findAll(java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).lowercase()).joinToString(" ") { it.value }

    private fun wordsOf(text: String): Set<String> = WORD.findAll(java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).lowercase())
        .map { it.value }.filterTo(LinkedHashSet()) { it.length > 1 || it[0].isDigit() }

    private val WORD = Regex("[\\p{L}\\p{N}]+")

    /** "20th" (Anniversary Edition): which edition, not which song. */
    private val ORDINAL = Regex("[0-9]+(st|nd|rd|th)")

    /** Words that name no version in particular. */
    private val COMMON = setOf(
        "ver", "version", "versión", "edition", "edición", "edicion", "edit", "mix", "single", "complete", "full",
        "the", "of", "at", "in", "la", "el", "de", "live", "directo", "aniversario", "anniversary", "バージョン", "ヴァージョン",
    )

    /** Lengths that are the same but for how each was measured. */
    private const val SAME_SEC = 1.5
    private const val SAME_RELEASE_ARTIST_SEC = 3.0
    /** One release's song in two masterings, with a longer end. */
    private const val SAME_RELEASE_DRIFT_SEC = 8.0

    /**
     * Whether [a] ends in a number [b] says nowhere, or the other way round ("Theme" and "Theme
     * 2009", "Theme 2"): another song or a new recording of it, whatever ties the two. The names
     * aren't compared, they may be in two scripts: only for titles something else already ties.
     */
    fun otherNumber(a: String, b: String): Boolean = numberMissing(a, b) || numberMissing(b, a)

    private fun numberMissing(from: String, title: String): Boolean {
        fun plain(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
        val n = NUMBERED.matchEntire(plain(from).replace(NOTE, " ").trim())?.groupValues?.get(1)?.toInt() ?: return false
        return DIGITS.findAll(plain(title)).none { it.value.toIntOrNull() == n }
    }

    private val DIGITS = Regex("\\d+")
    private val NOTE = Regex("""\s*[(\[（【][^)\]）】]*[)\]）】]""")
    private val NUMBERED = Regex(""".*[^\s\d.,:/+#-]\s+(\d{1,4})""")

    fun secondsOf(text: String?): Int? = text?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.takeIf { it.isNotEmpty() }?.fold(0) { acc, n -> acc * 60 + n }?.takeIf { it > 0 }
}
