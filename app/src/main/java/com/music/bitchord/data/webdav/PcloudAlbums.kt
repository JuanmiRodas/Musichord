package com.music.bitchord.data.webdav

import com.music.bitchord.data.LocalGroups
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.sources.OwnFileMatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.withLock

/**
 * BitChord Audio: the player's album link for any song that names an album.
 *
 * Only pCloud files used to get one: a song from YouTube without an album id
 * (an upload of yours, a video, a download of either) or a file on the phone
 * said "none of these tracks says which album it is" even with the album name
 * right there. Now, in order: the pCloud album page; your album page (pCloud
 * and uploads joined) found by the song's artist and album name in any script;
 * YouTube Music's album of that name and artist.
 */
object PcloudAlbums {

    /** The album page of [song] from your own library, or null when none of yours is on it. */
    fun pageIdOf(song: Song): String? {
        // A file outside Biblioteca is on no album page of the library: the release that plays it.
        runCatching { com.music.bitchord.data.library.ArtistPages.pageOfOnlineFile(song.videoId) }.getOrNull()?.let { return it }
        val album = (if (WebDavConfig.isWebDavId(song.videoId)) {
            WebDavRepository.song(song.videoId)?.albumName?.takeIf { it.isNotBlank() }
        } else {
            null
        }) ?: song.albumName?.takeIf { it.isNotBlank() } ?: ""
        if (album.isEmpty() && WebDavConfig.isWebDavId(song.videoId)) return null
        if (WebDavConfig.isWebDavId(song.videoId)) {
            // BitChord Audio: files inside unofficial/grab-bag folders ("Rarezas", "Random", etc.)
            // open their official release page first when the mapping knows one.
            val isUnofficial = com.music.bitchord.data.library.Releases.isUnofficialName(album) ||
                com.music.bitchord.data.library.Gatherings.isFolder(com.music.bitchord.data.library.Releases.folderOf(song.videoId))
            if (isUnofficial) {
                runCatching {
                    com.music.bitchord.data.library.LibraryLinks.youTubeIdsOf(song.videoId).firstNotNullOfOrNull { y ->
                        com.music.bitchord.data.library.Releases.cached(y)?.releases
                            ?.firstOrNull { !com.music.bitchord.data.library.Releases.isFolderAlbum(it.id) }?.id
                    }
                }.getOrNull()?.let { return it }
            }
            return (WebDavRepository.song(song.videoId) ?: song).artist.let { by -> OwnLibrary.pcloudAlbumPage(album, by) ?: LocalGroups.albumPageId(WebDavConfig.BROWSE_ID, album, by) }
        }
        // Your own file of the song first: the album it is on in your library ("Guapa"),
        // not the single YouTube files the song under.
        runCatching {
            com.music.bitchord.data.covers.CoverSources.filesOf(song).firstOrNull { !it.albumName.isNullOrBlank() }
                ?.let { f -> OwnLibrary.albumPageFor(f.artist, f.albumName!!) ?: LocalGroups.albumPageId(WebDavConfig.BROWSE_ID, f.albumName!!, f.artist).takeIf { WebDavConfig.isWebDavId(f.videoId) } }
        }.getOrNull()?.let { return it }
        if (album.isEmpty()) return null
        return runCatching { OwnLibrary.albumPageFor(song.artist, album) }.getOrNull()
    }

    private val _opens = MutableSharedFlow<Pair<String, Song>>(extraBufferCapacity = 1)

    /** Album pages found after a look-up, for the app to open: id and the song it is for. */
    val opens: SharedFlow<Pair<String, Song>> = _opens

    private val albumSearchCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val albumSearchLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    private const val MAX_ALBUM_SEARCH_CACHE = 1_000

    /** BitChord Audio: cached album search entries (for the memory census). */
    fun searchCacheSize(): Int = albumSearchCache.size

    /** BitChord Audio: clears cached album search entries under memory pressure. */
    fun clearSearchCache() {
        albumSearchCache.clear()
    }

    /** YouTube Music's album named like [song]'s, by its artist; null when none matches. */
    suspend fun youTubeAlbumId(song: Song): String? {
        val album = song.albumName?.takeIf { it.isNotBlank() } ?: return null
        // BitChord Audio: the Mac's release mapping first — every release the recording is on,
        // with its YouTube Music id: the one of this name is the album, whoever it is billed to.
        mappedRelease(song, album)?.let { return it }
        val artist = song.artist.substringBefore(',').trim()
        val cacheKey = "${OwnFileMatcher.key(artist)}|${OwnFileMatcher.key(album)}"
        albumSearchCache[cacheKey]?.let { return it.takeUnless { v -> v == NONE } }
        val lock = albumSearchLocks.computeIfAbsent(cacheKey) { kotlinx.coroutines.sync.Mutex() }
        return lock.withLock {
            albumSearchCache[cacheKey]?.let { return@withLock it.takeUnless { v -> v == NONE } }
            // BitChord Audio: the album's artist as your library files it too (its folders, the
            // song links' artist) — a file tagged with the singer's own name ("Chiaki Ishikawa")
            // still finds the band's album ("See-Saw").
            val path = if (WebDavConfig.isWebDavId(song.videoId)) {
                runCatching { java.net.URLDecoder.decode(song.videoId.removePrefix("webdav:").replace("+", "%2B"), "UTF-8") }.getOrNull()
            } else null
            val recArtist = runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(song.videoId)?.artist }.getOrNull()
            fun byArtist(subtitle: String): Boolean {
                val credit = subtitle.substringAfterLast(" • ")
                return subtitle.contains(artist, ignoreCase = true) || OwnFileMatcher.sameArtist(song.artist, credit) ||
                    (recArtist != null && OwnFileMatcher.sameArtist(recArtist, credit)) ||
                    (path != null && credit.isNotBlank() && com.music.bitchord.data.library.LibraryLinks.artistInPath(credit, path.substringBeforeLast('/')))
            }
            // A search YouTube refused is thrown: "not asked" isn't "no album".
            val results = com.music.bitchord.data.YtMusicRepository.search(
                "$album $artist",
                com.music.bitchord.data.model.SearchFilter.ALBUMS,
            ).getOrThrow()
            val albums = results.mapNotNull { (it as? com.music.bitchord.data.model.SearchResult.Browse)?.item }
            val hit = albums.firstOrNull { OwnFileMatcher.sameAlbum(album, it.title) && it.subtitle.contains(artist, ignoreCase = true) }
                ?: albums.firstOrNull { OwnFileMatcher.sameAlbum(album, it.title) && byArtist(it.subtitle) }
            // A compilation is billed to many artists (or "Various"): its name alone, strictly.
            val compiled = hit ?: if (com.music.bitchord.data.OwnLibrary.isCompilationName(album)) {
                com.music.bitchord.data.YtMusicRepository.search(album, com.music.bitchord.data.model.SearchFilter.ALBUMS)
                    .getOrNull().orEmpty().mapNotNull { (it as? com.music.bitchord.data.model.SearchResult.Browse)?.item }
                    .firstOrNull { OwnFileMatcher.key(it.title) == OwnFileMatcher.key(album) }
            } else null
            TrackLog.d("BitChord", "album of '${song.title}': '$album' on YouTube Music " +
                (compiled?.let { "→ ${it.title}" + if (hit == null) " (compilation, by name)" else "" } ?: "not found (${albums.size} albums)"))
            val id = compiled?.browseId
            if (albumSearchCache.size >= MAX_ALBUM_SEARCH_CACHE) albumSearchCache.clear()
            albumSearchCache[cacheKey] = id ?: NONE
            id
        }
    }

    /**
     * BitChord Audio: the release named [album] among those the Mac mapped for [song]'s recording:
     * YouTube Music's id, or "dir:…" for one only your library has, which opens from your files.
     */
    private suspend fun mappedRelease(song: Song, album: String): String? {
        val links = com.music.bitchord.data.library.LibraryLinks
        val ids = (if (com.music.bitchord.data.LocalLikes.isYouTubeId(song.videoId)) listOf(song.videoId) else emptyList()) +
            runCatching { links.youTubeIdsOf(song.videoId) }.getOrDefault(emptyList())
        for (id in ids.distinct().take(3)) {
            val info = runCatching { com.music.bitchord.data.library.Releases.of(id) }.getOrNull() ?: continue
            val ordered = info.releases.sortedBy { com.music.bitchord.data.library.Releases.officialRank(it.id, it.title) }
            val r = ordered.firstOrNull { OwnFileMatcher.key(it.title) == OwnFileMatcher.key(album) }
                ?: ordered.firstOrNull { OwnFileMatcher.sameAlbum(album, it.title) }
                ?: continue
            TrackLog.d("BitChord", "album of '${song.title}': '$album' → ${r.title} (${r.type}, the Mac's release mapping)")
            return r.id
        }
        return null
    }

    fun open(id: String, song: Song) {
        _opens.tryEmit(id to song)
    }

    // ── BitChord Audio: the whole album, wherever the song came from ──

    private val ytAlbums = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val NONE = "-"

    private fun albumKey(artist: String, album: String) =
        artist.substringBefore(',').lowercase().filter { it.isLetterOrDigit() } + "|" + album.lowercase().filter { it.isLetterOrDigit() }

    /** YouTube Music's album page already known for [song] (no look-up). */
    fun knownYouTubeAlbum(song: Song): String? {
        // The album named on the song decides (a live album isn't its studio album, whatever
        // id a matched copy carries); the id alone only for a song with no album name.
        val album = song.albumName?.takeIf { it.isNotBlank() }
            ?: return song.albumId?.takeIf { it.startsWith("MPREb") }
                ?: ytAlbums["song|" + song.videoId + "|" + (durationSecOf(song) ?: 0)]?.takeIf { it != NONE }
                ?: ytAlbums["song|" + song.videoId]?.takeIf { it != NONE }
        return ytAlbums[albumKey(song.artist, album)]?.takeIf { it != NONE }
    }

    /**
     * The YouTube Music album of [song] — the whole album, with your own copies of its songs
     * shown in it — rather than the page of only the songs of it you have. Found by the album's
     * name; a song with no album name is looked up as a song for the album it is on. Kept.
     */
    suspend fun resolveYouTubeAlbum(song: Song): String? {
        knownYouTubeAlbum(song)?.let { return it }
        // BitChord Audio: while YouTube is limiting requests it isn't asked at all; and the
        // player's three places asking at once for a new song share one look-up.
        if (com.music.bitchord.data.YouTubeLimit.active()) return null
        val flight = (song.albumName?.takeIf { it.isNotBlank() }?.let { albumKey(song.artist, it) } ?: ("song|" + song.videoId))
        resolving[flight]?.let { return runCatching { it.await() }.getOrNull() }
        val job = scope.async { resolveOnce(song) }
        resolving[flight] = job
        return try {
            runCatching { job.await() }.getOrNull()
        } finally {
            resolving.remove(flight)
        }
    }

    private val resolving = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<String?>>()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO + com.music.bitchord.data.JobCost("PcloudAlbums"))

    private suspend fun resolveOnce(song: Song): String? {
        val album = song.albumName?.takeIf { it.isNotBlank() }
        if (album != null) {
            val key = albumKey(song.artist, album)
            if (ytAlbums[key] == NONE) return null
            // Kept as "none" only when YouTube answered; a refused search is asked again later.
            val id = runCatching { youTubeAlbumId(song) }.getOrElse { return null }
            ytAlbums[key] = id ?: NONE
            return id
        }
        val origin = runCatching { com.music.bitchord.data.sources.SongOrigins.originOf(song.videoId) }.getOrNull()
        val recovered = origin?.albumName?.takeIf { it.isNotBlank() }
            ?: runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(song.videoId)?.album?.takeIf { it.isNotBlank() } }.getOrNull()
            ?: origin?.videoId?.let { oid -> runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(oid)?.album?.takeIf { it.isNotBlank() } }.getOrNull() }
        if (recovered != null) {
            val rKey = albumKey(song.artist, recovered)
            if (ytAlbums[rKey] != NONE) {
                val id = ytAlbums[rKey] ?: runCatching { youTubeAlbumId(song.copy(albumName = recovered)) }.getOrElse { return null }
                ytAlbums[rKey] = id ?: NONE
                if (id != null) return id
            }
        }
        val dur = durationSecOf(song)
        val key = "song|" + song.videoId + "|" + (dur ?: 0)
        if (ytAlbums[key] == NONE) return null
        val title = song.title.replace(NOTES, "").trim()
        val artist = song.artist.substringBefore(',').trim()
        val hit = com.music.bitchord.data.YtMusicRepository.search("$title $artist", com.music.bitchord.data.model.SearchFilter.SONGS)
            .getOrElse { return null }.mapNotNull { (it as? com.music.bitchord.data.model.SearchResult.Track)?.song }
            .firstOrNull { s ->
                s.albumId?.startsWith("MPREb") == true && isTake(song, s)
            }
        var resolvedId = hit?.albumId
        var resolvedName = hit?.albumName
        if (resolvedId == null && dur != null) {
            val matches = runCatching { OwnFileMatcher.matches(title, song.artist, dur) }.getOrDefault(emptyList())
            val albums = matches.mapNotNull { it.albumName?.takeIf(String::isNotBlank) }
            val uniqueKey = albums.map(OwnFileMatcher::key).filter(String::isNotEmpty).distinct().singleOrNull()
            if (uniqueKey != null) {
                val uniqueAlbum = albums.first { OwnFileMatcher.key(it) == uniqueKey }
                resolvedId = runCatching { youTubeAlbumId(song.copy(albumName = uniqueAlbum)) }.getOrNull()
                if (resolvedId != null) resolvedName = uniqueAlbum
            }
        }
        TrackLog.d("BitChord", "album of '${song.title}' (no album name): " + (resolvedName?.let { "$it on YouTube Music" } ?: "not found"))
        if (dur != null || resolvedId != null) {
            ytAlbums[key] = resolvedId ?: NONE
        }
        return resolvedId
    }

    internal fun durationSecOf(song: Song): Int? {
        seconds(song)?.let { return it }
        song.durationMillis().takeIf { it > 0 }?.let { return (it / 1000).toInt() }
        com.music.bitchord.playback.LiveTrackDuration.secondsOf(song.videoId)?.let { return it }
        val origin = runCatching { com.music.bitchord.data.sources.SongOrigins.originOf(song.videoId) }.getOrNull()
        origin?.let { o -> seconds(o) ?: com.music.bitchord.playback.LiveTrackDuration.secondsOf(o.videoId) }?.let { return it }
        runCatching {
            com.music.bitchord.data.library.LibraryLinks.recFor(song.videoId)?.seconds
                ?.takeIf { it > 0 }?.let { Math.round(it).toInt() }
        }.getOrNull()?.let { return it }
        return origin?.videoId?.let { oid ->
            runCatching {
                com.music.bitchord.data.library.LibraryLinks.recFor(oid)?.seconds
                    ?.takeIf { it > 0 }?.let { Math.round(it).toInt() }
            }.getOrNull()
        }
    }

    /**
     * Whether [found], a song of YouTube Music's, is [song]: the title and artist, the same kind of
     * recording (a demo isn't on the studio album), and for a file of yours the same length too. A
     * YouTube video keeps its own length: its opening and ending aren't the song's.
     */
    internal fun isTake(song: Song, found: Song): Boolean {
        fun plain(t: String) = t.lowercase().filter { it.isLetterOrDigit() }
        if (plain(song.title.replace(NOTES, "")) != plain(found.title) || !OwnFileMatcher.sameArtist(song.artist, found.artist)) return false
        if (OwnFileMatcher.kindsOf(song.title, null) != OwnFileMatcher.kindsOf(found.title, null)) return false
        // BitChord Audio: only music videos have intro/outro lengths unrelated to the song;
        // audio tracks (YouTube Music, JioSaavn, pCloud) must agree in length so a 4:02 demo
        // never resolves to the 3:53 album release.
        if (song.isVideo || com.music.bitchord.data.SongVersions.looksLikeVideo(song)) return true
        val a = durationSecOf(song) ?: return true
        val b = seconds(found) ?: return true
        return OwnFileMatcher.sameLength(a, b)
    }

    /** The album most of [songs] name, for a page that came with no title. */
    internal fun nameOn(songs: List<Song>): String? =
        songs.mapNotNull { it.albumName?.trim()?.takeIf(String::isNotEmpty) }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

    private val NOTES = Regex("""\s*[(\[].*?[)\]]""")

    private fun seconds(s: Song): Int? = s.durationText?.split(':')?.map { it.trim().toIntOrNull() ?: return null }
        ?.fold(0) { t, n -> t * 60 + n }?.takeIf { it > 0 }
}
