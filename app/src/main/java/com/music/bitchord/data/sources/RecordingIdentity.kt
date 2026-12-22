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
     * [loneAlbum]: what [song]'s album says of it (live, a tribute…) counts even when the other
     * side's album isn't known.
     */
    fun conflicts(title: String, artist: String, album: String?, seconds: Double?, song: Song, video: Boolean = false, loneAlbum: Boolean = true): Boolean {
        if (LibraryLinks.isOtherArtist(artist, song.artist) && !ArtistLinks.linked(artist, song.artist)) return true
        if (title.isNotBlank() && song.title.isNotBlank()) {
            val mine = OwnFileMatcher.kindsOf(title, album.takeIf { !song.albumName.isNullOrBlank() })
            val its = OwnFileMatcher.kindsOf(song.title, song.albumName.takeIf { loneAlbum || !album.isNullOrBlank() })
            if (mine != its || otherNumber(title, song.title)) return true
        }
        if (AlbumVersionContext.areIncompatibleAlbums(artist.ifBlank { song.artist }, album, song.albumName)) return true
        if (video || song.isVideo || SongVersions.looksLikeVideo(song)) return false
        val its = secondsOf(song.durationText)
        return seconds != null && seconds > 0 && its != null && abs(seconds - its) > MAX_DRIFT_SEC
    }

    /**
     * Whether only a number tells [a] and [b] apart ("Theme" and "Theme 2009", "Theme 2"): another
     * song or a new recording of it, however the lists tie them.
     */
    fun otherNumber(a: String, b: String): Boolean = numberMissing(a, b) || numberMissing(b, a)

    private fun numberMissing(from: String, title: String): Boolean {
        val m = NUMBERED.matchEntire(from.replace(NOTE, " ").trim()) ?: return false
        val stem = OwnFileMatcher.key(m.groupValues[1])
        if (stem.length < 2) return false
        val keys = OwnFileMatcher.titleKeys(title) +
            listOfNotNull(NUMBERED.matchEntire(title.replace(NOTE, " ").trim())?.groupValues?.get(1)?.let(OwnFileMatcher::key))
        return stem in keys && OwnFileMatcher.key(m.groupValues[1] + " " + m.groupValues[2]) !in keys
    }

    private val NOTE = Regex("""\s*[(\[（【][^)\]）】]*[)\]）】]""")
    private val NUMBERED = Regex("""(.*[^\s\d.,:/+#-])\s+(\d{1,4})""")

    fun secondsOf(text: String?): Int? = text?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.takeIf { it.isNotEmpty() }?.fold(0) { acc, n -> acc * 60 + n }?.takeIf { it > 0 }
}
