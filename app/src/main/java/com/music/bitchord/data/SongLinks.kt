package com.music.bitchord.data

import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.library.Releases
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.ArtistLinks
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.PreferredSource
import com.music.bitchord.data.sources.SongOrigins
import com.music.bitchord.data.sources.SourceMap
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.download.DownloadedCopies

/**
 * BitChord Audio: undoing a match that was wrong — [song] played as [other]
 * (another artist's song of the same name on the same compilation, say).
 * From now on each plays as itself: the pair is never matched again, the
 * artist link that made it is forgotten, the remembered match and any shared
 * heart are dropped.
 */
object SongLinks {
    /** [a] and [b] (ids) are two songs: never matched, nothing remembered between them. */
    fun unlinkIds(a: String, b: String) {
        NotSame.add(a, b)
        SourceMap.forget(a)
        SourceMap.forget(b)
        if (SourceMap.saavnKeyOf(a) == b) SourceMap.forgetSaavn(a)
        if (SourceMap.saavnKeyOf(b) == a) SourceMap.forgetSaavn(b)
        LocalLikes.unlink(a, b)
        SongOrigins.forget(a, b)
        LibraryLinks.reapply()
        AlbumAppearances.invalidate()
        DownloadedCopies.invalidate()
        TrackLog.d("BitChord", "unlinked $a from $b")
    }

    fun unlink(song: Song, other: Song) {
        NotSame.add(song.videoId, other.videoId)
        if (!OwnFileMatcher.sameArtist(song.artist, other.artist)) ArtistLinks.forget(song.artist, other.artist)
        SourceMap.forget(song.videoId)
        SourceMap.forget(other.videoId)
        if ((PreferredSource.get(song) as? PreferredSource.File)?.id == other.videoId) PreferredSource.clear(song)
        if ((PreferredSource.get(song) as? PreferredSource.Chosen)?.song?.videoId == other.videoId) PreferredSource.clear(song)
        if (SourceMap.saavnKeyOf(song.videoId) == other.videoId) SourceMap.forgetSaavn(song.videoId)
        LocalLikes.unlink(song.videoId, other.videoId)
        SongOrigins.forget(song.videoId, other.videoId)
        LibraryLinks.reapply()
        AlbumAppearances.invalidate()
        DownloadedCopies.invalidate()
        TrackLog.d("BitChord", "unlinked \"${song.title}\" (${song.artist}) from \"${other.title}\" (${other.artist})")
    }

    /**
     * What [song] is tied to, as (other id, what to show): the pCloud file or
     * JioSaavn copy it would play as, a copy picked for it, and — when [song]
     * is itself a stand-in (the player's song) — the song it replaced.
     */
    fun linksOf(song: Song): List<Pair<String, String>> {
        val out = LinkedHashMap<String, String>()
        LocalLikes.youTubeOf(song.videoId, song)?.takeIf { it != song.videoId }?.let { orig ->
            val o = LocalLikes.songFor(orig) ?: LikedMusicCache.likedSongs.value.firstOrNull { it.videoId == orig }
            out[orig] = o?.let { "Replaces ${it.title} · ${it.artist}" } ?: "Replaces another song"
        }
        val sec = song.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }?.fold(0) { a, p -> a * 60 + p }?.takeIf { it > 0 }
        (runCatching { OwnFileMatcher.decide(song.title, song.artist, sec, song.albumName, song.videoId) }.getOrNull() as? OwnFileMatcher.Play)
            ?.file?.takeIf { it.videoId != song.videoId }
            ?.let { f -> out.putIfAbsent(f.videoId, "Plays as ${f.title} · ${f.artist} · ${f.albumName.orEmpty()} (pCloud)") }
        SourceMap.saavnKeyOf(song.videoId)?.takeIf { SourceMap.saavnPlayable() && !NotSame.blocked(song.videoId, it) }
            ?.let { k -> out.putIfAbsent(k, "Plays as JioSaavn's copy") }
        (PreferredSource.get(song) as? PreferredSource.Chosen)?.song
            ?.takeIf { it.videoId != song.videoId && !NotSame.blocked(song.videoId, it.videoId) }
            ?.let { c -> out.putIfAbsent(c.videoId, "Plays as ${c.title} · ${c.artist} (picked)") }
        return out.toList()
    }

    /** The menu's "not the same song": [song] and [otherId] each play as themselves from now on. */
    fun unlinkFrom(song: Song, otherId: String) {
        val other = LocalLikes.songFor(otherId)
            ?: LikedMusicCache.likedSongs.value.firstOrNull { it.videoId == otherId }
        if (other != null && !OwnFileMatcher.sameArtist(song.artist, other.artist)) {
            ArtistLinks.forget(song.artist, other.artist)
        }
        // Detach the outlier track from every member of the other recording (file + YouTube IDs)
        // without severing legitimate links between the other recording's own members.
        val songIsFile = WebDavConfig.isWebDavId(song.videoId) && LocalLikes.isYouTubeId(otherId)
        val detached = if (songIsFile) otherId else song.videoId
        val anchor = if (songIsFile) song.videoId else otherId
        val others = LinkedHashSet<String>()
        others += anchor
        runCatching { others += LibraryLinks.membersOf(anchor) }
        runCatching {
            val info = Releases.cached(detached)
            if (info != null) {
                val infoFile = info.file?.let { LibraryLinks.fileIdOf(it) }
                if (infoFile != null && (infoFile == anchor || infoFile in others || info.ytm.any { it == anchor || it in others })) {
                    others += infoFile
                    others += info.ytm
                }
            }
        }
        others.remove(detached)

        NotSame.addAll(detached, others)
        SourceMap.forget(detached)
        SourceMap.forget(anchor)
        for (o in others) {
            if (SourceMap.saavnKeyOf(detached) == o) SourceMap.forgetSaavn(detached)
            if (SourceMap.saavnKeyOf(o) == detached) SourceMap.forgetSaavn(o)
            LocalLikes.unlink(detached, o)
            SongOrigins.forget(detached, o)
        }
        // A copy picked by hand for it (only when PreferredSource actually resolves to this recording)
        // is let go of too — without wiping a pick belonging to another version of the same title.
        when (val c = PreferredSource.get(song)) {
            is PreferredSource.Chosen -> if (c.song.videoId == otherId || c.song.videoId in others) PreferredSource.clear(song)
            is PreferredSource.File -> if (c.id == otherId || c.id in others) PreferredSource.clear(song)
            else -> Unit
        }
        // The song it replaced keeps its own copy choices clean too.
        other?.let { o ->
            if ((PreferredSource.get(o) as? PreferredSource.File)?.id == song.videoId) PreferredSource.clear(o)
            if ((PreferredSource.get(o) as? PreferredSource.Chosen)?.song?.videoId == song.videoId) PreferredSource.clear(o)
        }
        LibraryLinks.reapply()
        AlbumAppearances.invalidate()
        DownloadedCopies.invalidate()
        TrackLog.d("BitChord", "unlinked $detached from ${others.size} member(s) via $anchor")
    }
}
