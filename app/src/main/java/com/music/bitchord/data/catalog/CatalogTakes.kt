package com.music.bitchord.data.catalog

import com.music.bitchord.data.sources.OwnFileMatcher
import kotlin.math.roundToInt

/**
 * BitChord Audio: which tracks of a series' releases are the very same recording.
 *
 * The catalog groups by `work`, which is the composition: "Moonlight Densetsu" by DALI, by MOON LIPS,
 * by Momoiro Clover Z and by the cast is one work, in one version and language, and four recordings.
 * A recording is on another release when the catalog gives both one `rec` (or one YouTube song), or
 * when the singer and the length are the same too. What isn't known isn't taken for the same.
 */
internal object CatalogTakes {

    class Take(
        /** work|version|lang: the song, whoever sings it. */
        val key: String,
        val rec: String?,
        val video: String?,
        val title: String,
        val artist: String,
        val seconds: Double?,
        val release: CatalogAlbums.Release,
    )

    fun same(a: Take, b: Take): Boolean {
        if (a.rec != null && a.rec == b.rec) return true
        if (a.video != null && a.video == b.video) return true
        if (a.key != b.key || a.artist.isBlank() || b.artist.isBlank()) return false
        val x = a.seconds?.takeIf { it > 0 } ?: return false
        val y = b.seconds?.takeIf { it > 0 } ?: return false
        return OwnFileMatcher.sameLength(x.roundToInt(), y.roundToInt()) &&
            OwnFileMatcher.sameArtist(a.artist, b.artist) &&
            OwnFileMatcher.kindsOf(a.title, null) == OwnFileMatcher.kindsOf(b.title, null) &&
            OwnFileMatcher.isLiveRelease(a.release.title) == OwnFileMatcher.isLiveRelease(b.release.title)
    }

    /** The releases with the recording [rec], each once. */
    fun releasesOf(rec: String, all: List<Take>): List<CatalogAlbums.Release> {
        val own = all.filter { it.rec == rec }
        return all.filter { t -> own.any { same(it, t) } }.map { it.release }.distinctBy { it.id }
    }
}
