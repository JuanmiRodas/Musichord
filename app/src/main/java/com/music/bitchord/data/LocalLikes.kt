package com.music.bitchord.data

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * BitChord Audio: the heart on songs that aren't YouTube's — your pCloud
 * files, a copy picked from JioSaavn.
 *
 * A like goes to YouTube whenever the song is there, so Liked Music stays the
 * one list on every device: the YouTube song the file stood in for (recorded
 * when the queue swapped it — [link]), else the YouTube song found by name,
 * artist and length. Only a song YouTube doesn't have is liked here, on the
 * device, and shown in Liked Music with the rest ([liked]).
 */
object LocalLikes {

    private const val PREFS = "bitchord_local_likes"
    private const val LINK = "link:"
    private const val LIKED = "liked:"
    private const val GONE = "gone:"

    /**
     * BitChord Audio: [id] was un-liked (a local like taken away, or an un-like kept by
     * Liked Music): a moved like never lands on it — that brought un-liked copies back.
     */
    private fun unlikedHere(id: String): Boolean =
        prefs?.contains(GONE + id) == true || LikedMusicCache.wasUnliked(id)

    /** BitChord Audio: when the like of [id] here was made (0 when not known). */
    fun likedTime(id: String): Long =
        runCatching { prefs?.getString(LIKED + id, null)?.let { JSONObject(it).optLong("at", 0L) } }.getOrNull() ?: 0L

    /** BitChord Audio: every like taken away here, with its time. */
    fun unlikes(): Map<String, Long> = prefs?.all.orEmpty().mapNotNull { (k, v) ->
        if (k.startsWith(GONE)) k.removePrefix(GONE) to ((v as? Long) ?: 0L) else null
    }.toMap()

    private var prefs: SharedPreferences? = null

    private val _links = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Non-YouTube song id → the YouTube song it is. */
    val links: StateFlow<Map<String, String>> = _links.asStateFlow()

    private val _liked = MutableStateFlow<Map<String, Song>>(emptyMap())

    /** Songs liked here because YouTube doesn't have them. */
    val liked: StateFlow<Map<String, Song>> = _liked.asStateFlow()

    /** Songs seen in the queue, so a heart on one knows its name. Not stored. */
    private val seen = java.util.concurrent.ConcurrentHashMap<String, Song>()

    /** BitChord Audio: a song played lately by its id (what was un-liked, when Liked Music hasn't it). */
    fun seenSong(id: String): Song? = seen[id]

    fun init(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        val links = HashMap<String, String>()
        val liked = HashMap<String, Song>()
        p.all.forEach { (k, v) ->
            when {
                k.startsWith(LINK) && v is String -> links[k.removePrefix(LINK)] = v
                k.startsWith(LIKED) && v is String -> songFrom(v)?.let {
                    liked[k.removePrefix(LIKED)] = it
                    runCatching { JSONObject(v).optString("anchor").takeIf(String::isNotEmpty) }.getOrNull()
                        ?.let { a -> anchors[k.removePrefix(LIKED)] = a }
                }
            }
        }
        _links.value = links
        _liked.value = liked
    }

    fun isYouTubeId(id: String): Boolean =
        !WebDavConfig.isWebDavId(id) && SourceRegistry.parseTrackKey(id) == null &&
            !id.startsWith("content://") && !id.startsWith("file://")

    /** [replacement] played in [original]'s place: a heart on it is a heart on [original]. */
    fun link(replacement: Song, original: Song) {
        seen[replacement.videoId] = replacement
        if (replacement.videoId == original.videoId || !isYouTubeId(original.videoId)) return
        if (com.music.bitchord.data.sources.NotSame.blocked(replacement.videoId, original.videoId)) return
        if (_links.value[replacement.videoId] == original.videoId) return
        _links.value = _links.value + (replacement.videoId to original.videoId)
        prefs?.edit()?.putString(LINK + replacement.videoId, original.videoId)?.apply()
        CloudBackup.soon(PREFS)
    }

    /** Whether [id] and [targetId] can share a heart given whatever metadata is known for both. */
    private fun compatibleLink(id: String, targetId: String, song: Song?): Boolean {
        if (com.music.bitchord.data.sources.NotSame.blocked(id, targetId)) return false
        val a = song ?: seen[id] ?: _liked.value[id] ?: WebDavRepository.song(id) ?: return true
        val b = seen[targetId] ?: _liked.value[targetId]
            ?: LikedMusicCache.likedSongs.value.firstOrNull { it.videoId == targetId }
            ?: WebDavRepository.song(targetId)
            ?: return true
        if (a.artist.isNotBlank() && b.artist.isNotBlank() &&
            !OwnFileMatcher.sameArtist(a.artist, b.artist) &&
            !com.music.bitchord.data.sources.ArtistLinks.linked(a.artist, b.artist)
        ) return false
        if (a.title.isNotBlank() && b.title.isNotBlank()) {
            val bothAlbums = !a.albumName.isNullOrBlank() && !b.albumName.isNullOrBlank()
            val ka = OwnFileMatcher.kindsOf(a.title, a.albumName.takeIf { bothAlbums })
            val kb = OwnFileMatcher.kindsOf(b.title, b.albumName.takeIf { bothAlbums })
            if (ka != kb) return false
        }
        if (com.music.bitchord.data.sources.AlbumVersionContext.areIncompatibleAlbums(
                a.artist.ifBlank { b.artist },
                a.albumName,
                b.albumName,
            )
        ) return false
        val isVideo = a.isVideo || b.isVideo ||
            SongVersions.looksLikeVideo(a) || SongVersions.looksLikeVideo(b)
        val sa = seconds(a)
        val sb = seconds(b)
        if (!isVideo && sa != null && sb != null && kotlin.math.abs(sa - sb) > 4) return false
        return true
    }

    /**
     * BitChord Audio: the liked song [id] shares a heart with: a link kept here, else its
     * recording's (song links: looked up for this one song), else another release of it in
     * Liked Music (the Mac's release mapping).
     */
    fun youTubeOf(id: String, song: Song? = null): String? =
        _links.value[id]?.takeIf { compatibleLink(id, it, song) }
            ?: runCatching { com.music.bitchord.data.library.LibraryLinks.canonicalOf(id, song) }.getOrNull()
                ?.takeIf { compatibleLink(id, it, song) }
            ?: runCatching { com.music.bitchord.data.library.Releases.likedCopyOf(id, song) }.getOrNull()
                ?.takeIf { compatibleLink(id, it, song) }

    /** BitChord Audio: every id known to be the same song as [id] (your file, other uploads, the liked one). */
    fun sameAs(id: String): Set<String> {
        val links = _links.value
        val roots = setOfNotNull(id, links[id]?.takeUnless { com.music.bitchord.data.sources.NotSame.blocked(id, it) } ?: youTubeOf(id))
        val members = runCatching { com.music.bitchord.data.library.LibraryLinks.membersOf(id) }.getOrDefault(emptySet())
        val all = roots + members + links.filter { (k, v) ->
            !com.music.bitchord.data.sources.NotSame.blocked(k, v) && (v in roots || k in roots)
        }.flatMap { listOf(it.key, it.value) }
        return all.filterTo(LinkedHashSet()) { it == id || !com.music.bitchord.data.sources.NotSame.blocked(id, it) }
    }

    /** BitChord Audio: [a] and [b] are not the same song — a heart on one isn't on the other. */
    fun unlink(a: String, b: String) {
        val drop = _links.value.filter { (k, v) -> (k == a && v == b) || (k == b && v == a) }.keys
        if (drop.isEmpty()) return
        _links.value = _links.value - drop
        prefs?.edit()?.apply { drop.forEach { remove(LINK + it) } }?.apply()
        CloudBackup.soon(PREFS)
    }

    /**
     * [id] is the same recording as the liked song [likedId] (another upload
     * of it on YouTube, your file, JioSaavn's copy) — found for a search or
     * the player, not stored: worked out again next time.
     */
    fun alias(id: String, likedId: String) {
        if (id == likedId || _links.value[id] == likedId) return
        if (com.music.bitchord.data.sources.NotSame.blocked(id, likedId)) return
        _links.value = _links.value + (id to likedId)
    }

    /**
     * BitChord Audio: many [alias]es at once — every id of a recording to its liked song, from
     * the library's song links ([com.music.bitchord.data.library.LibraryLinks]). Not stored:
     * worked out again from the links each time they are read. Replaces the previous set.
     */
    fun aliasAll(pairs: Map<String, String>) {
        val stored = prefs?.all?.keys?.filter { it.startsWith(LINK) }?.mapTo(HashSet()) { it.removePrefix(LINK) }.orEmpty()
        val keep = _links.value.filter { (k, v) ->
            (k in stored || k !in fromLibrary) && !com.music.bitchord.data.sources.NotSame.blocked(k, v)
        }
        val valid = pairs.filter { (k, v) -> k != v && !com.music.bitchord.data.sources.NotSame.blocked(k, v) }
        fromLibrary = valid.keys
        _links.value = keep + valid
    }

    /** The ids [aliasAll] put in, so a new set replaces them rather than piling up. */
    @Volatile private var fromLibrary: Set<String> = emptySet()

    /**
     * BitChord Audio: a like kept here of [oldId] (a file that moved, an old copy) moved onto
     * [now], in its place in the list. False when there was no such like or [now] has one.
     */
    fun moveLike(oldId: String, now: Song, why: String): Boolean {
        val old = _liked.value[oldId] ?: return false
        if (now.videoId == oldId || _liked.value.containsKey(now.videoId)) return false
        if (unlikedHere(now.videoId)) {
            TrackLog.d("BitChord", "likes: '${old.title}' not moved to $why — that copy was un-liked")
            return false
        }
        val at = likedTime(oldId)
        val anchor = anchors[oldId]
        val kept = now.copy(thumbnailUrl = now.thumbnailUrl ?: old.thumbnailUrl, durationText = now.durationText ?: old.durationText)
        anchors.remove(oldId)
        anchor?.let { anchors[kept.videoId] = it }
        _liked.value = _liked.value - oldId + (kept.videoId to kept)
        prefs?.edit()
            ?.remove(LIKED + oldId)
            ?.putString(LIKED + kept.videoId, songJson(kept, anchor, at))
            ?.apply()
        com.music.bitchord.data.library.LikeBook.move(oldId, kept)
        TrackLog.d("BitChord", "likes: '${old.title}' — the like moves to $why (${runCatching { java.net.URLDecoder.decode(kept.videoId.substringAfterLast('/'), "UTF-8") }.getOrDefault(kept.videoId)})")
        CloudBackup.soon(PREFS)
        return true
    }

    /** A song seen playing, so a heart tapped on it knows its name. */
    fun saw(song: Song) {
        seen[song.videoId] = song
    }

    fun songFor(id: String): Song? =
        seen[id] ?: _liked.value[id] ?: WebDavRepository.song(id)

    /**
     * BitChord Audio: where in Liked Music each song liked here belongs — the
     * YouTube song that was newest when it was liked. It is shown just above
     * that one, so later likes go above it instead of under it forever.
     */
    private val anchors = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun anchorOf(id: String): String? = anchors[id]

    /**
     * BitChord Audio: [mine] placed among [list] — each above the song that
     * was newest when it was liked; one with no such song left (or liked
     * before this was kept) goes at the end, not over every newer like.
     */
    fun placeAmong(mine: List<Song>, list: List<Song>): List<Song> {
        if (mine.isEmpty()) return list
        val byAnchor = mine.groupBy { anchors[it.videoId] }
        val ids = list.mapTo(HashSet()) { it.videoId }
        val out = ArrayList<Song>(list.size + mine.size)
        // Liked here before anything was on YouTube's list at all.
        byAnchor[TOP]?.let(out::addAll)
        for (song in list) {
            byAnchor[song.videoId]?.let(out::addAll)
            out += song
        }
        // BitChord Audio: a like whose anchor has left the list (the song above which it was
        // liked was un-liked or replaced since) goes by when it was liked: above the first song
        // liked before it, not at the very end of the list where nobody sees a new like.
        val orphans = byAnchor.filterKeys { it != TOP && (it == null || it !in ids) }.values.flatten()
        if (orphans.isEmpty()) return out
        val dated = orphans.map { it to likedTime(it.videoId) }.sortedByDescending { it.second }
        val known = out.map { s -> if (isYouTubeId(s.videoId)) LikedMusicCache.likedTime(s.videoId) else likedTime(s.videoId) }
        val result = ArrayList<Song>(out.size + orphans.size)
        var i = 0
        for (k in out.indices) {
            val t = known[k]
            while (i < dated.size && dated[i].second > 0L && t in 1 until dated[i].second) result += dated[i++].first
            result += out[k]
        }
        while (i < dated.size) result += dated[i++].first
        return result
    }

    /** BitChord Audio: the song's cover now — your file's folder art when the like saved none. */
    fun withCover(song: Song): Song {
        found[song.videoId]?.let { return song.copy(thumbnailUrl = song.thumbnailUrl ?: it.first, durationText = song.durationText ?: it.second) }
        if (!song.thumbnailUrl.isNullOrBlank() || !WebDavConfig.isWebDavId(song.videoId)) return song
        // BitChord Audio: the library's cover for the album first (covers.json), then the
        // file's own picture as the library index has it — never the whole library in memory.
        val thumb = runCatching { com.music.bitchord.data.library.LibraryCovers.coverFor(song.videoId) }.getOrNull()
            ?: runCatching { com.music.bitchord.data.webdav.LibraryIndex.song(song.videoId)?.thumbnailUrl }.getOrNull()
            // Another file of the same folder (its album) with a picture.
            ?: runCatching {
                val folder = song.videoId.removePrefix("webdav:").substringBeforeLast('/')
                com.music.bitchord.data.webdav.LibraryIndex.inFolder(folder)
                    .firstOrNull { it.videoId.removePrefix("webdav:").substringBeforeLast('/') == folder && !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            }.getOrNull()
        return if (!thumb.isNullOrBlank()) song.copy(thumbnailUrl = thumb) else song
    }

    private const val TOP = "^"

    /** BitChord Audio: covers (and lengths) found for liked songs that had none: id → (cover, length). */
    private val found = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, String?>>()
    @Volatile private var filling = false

    /**
     * BitChord Audio: your local likes shown without a cover (a pCloud file with no picture
     * in it or its folder, a song liked from another source) get one: the file's own when
     * the library has it now, the download's, else the same song's on YouTube Music (title
     * and artist, any script). Kept with the like, so it is found once.
     */
    private const val NO_COVER = "nocover:"
    private const val FORMER_COVER = "formercover:"

    suspend fun fillCovers() {
        if (filling) return
        filling = true
        try {
            NightShift.work("covers of local likes", quiet = true) {
            // Twice-liked songs first: one like each.
            runCatching { dedupe() }
            // The cover search knows more places now: the "not found" marks of before are forgotten once.
            prefs?.let { p ->
                if (!p.getBoolean("nocover_v2", false)) {
                    val e = p.edit()
                    p.all.keys.filter { it.startsWith(NO_COVER) }.forEach { e.remove(it) }
                    e.putBoolean("nocover_v2", true).apply()
                }
            }
            // Covers found before by song name alone (a studio song's on a live album's copy, the
            // shop's first answer): looked for again once, now only from that very album.
            prefs?.let { p ->
                if (!p.getBoolean("covers_v3", false)) {
                    var redone = 0
                    for ((id, s) in _liked.value) {
                        val url = s.thumbnailUrl ?: continue
                        if (isYouTubeId(id) || s.albumName.isNullOrBlank()) continue
                        if (!(url.contains("googleusercontent") || url.contains("ytimg") || url.contains("mzstatic"))) continue
                        p.edit().putString(FORMER_COVER + id, url).apply()
                        val cleared = s.copy(thumbnailUrl = null)
                        _liked.value = _liked.value + (id to cleared)
                        p.edit().putString(LIKED + id, songJson(cleared, anchors[id], likedTime(id))).apply()
                        redone++
                    }
                    p.edit().putBoolean("covers_v3", true).apply()
                    TrackLog.d("BitChord", "likes: $redone covers found by name looked for again by album")
                }
            }
            // BitChord Audio: each liked file read from the library's database on its own, not
            // the whole library held three times over (by id, by decoded id, by folder).
            fun inLibrary(id: String): Song? = WebDavRepository.song(id)
                ?: runCatching { java.net.URLDecoder.decode(id, "UTF-8") }.getOrNull()?.takeIf { it != id }?.let { d ->
                    WebDavRepository.song(d) ?: WebDavRepository.song("webdav:" + java.net.URLEncoder.encode(d.removePrefix("webdav:"), "UTF-8"))
                }
            fun folderCover(folder: String): String? = runCatching {
                com.music.bitchord.data.webdav.LibraryIndex.inFolder(folder)
                    .firstOrNull { it.videoId.removePrefix("webdav:").substringBeforeLast('/') == folder.removePrefix("webdav:") && !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            }.getOrNull()
            for ((id, s) in _liked.value) {
                if (!NightShift.breathe()) return@work
                if (!s.thumbnailUrl.isNullOrBlank() && !s.durationText.isNullOrBlank()) continue
                // BitChord Audio: a cover already there is kept as it is — nothing is searched;
                // only a missing length is taken from your own file.
                if (!s.thumbnailUrl.isNullOrBlank()) {
                    val length = inLibrary(id)?.durationText ?: continue
                    val updated = s.copy(durationText = length)
                    _liked.value = _liked.value + (id to updated)
                    prefs?.edit()?.putString(LIKED + id, songJson(updated, anchors[id], likedTime(id)))?.apply()
                    continue
                }
                val shown = withCover(s)
                var cover = shown.thumbnailUrl ?: com.music.bitchord.download.Downloads.savedArtwork(id)
                    ?: com.music.bitchord.data.covers.CoverOverrides.get(s)
                val own = inLibrary(id)
                var length = s.durationText ?: own?.durationText
                cover = cover ?: own?.thumbnailUrl
                // A file of yours with no picture: the cover of its album (another file in the folder).
                if (cover == null && id.startsWith("webdav:")) {
                    cover = folderCover(id.substringBeforeLast('/'))
                }
                // Looked for in the last week and not found: not searched again on every start.
                val tried = prefs?.getLong(NO_COVER + id, 0L) ?: 0L
                if (cover == null && System.currentTimeMillis() - tried < 7 * 24 * 3_600_000L) continue
                // The album named: the cover of that album among your own files, exactly that release.
                if (cover == null && !s.albumName.isNullOrBlank()) {
                    cover = runCatching {
                        OwnLibrary.songsBy(s.artist).firstOrNull { f ->
                            !f.thumbnailUrl.isNullOrBlank() && f.albumName?.let { OwnLibrary.sameAlbum(s.albumName!!, it) } == true
                        }?.thumbnailUrl
                    }.getOrNull()
                }
                if (cover == null) {
                    val hit = runCatching {
                        YtMusicRepository.search("${s.title} ${s.artist}", SearchFilter.SONGS).getOrNull().orEmpty()
                            .mapNotNull { (it as? SearchResult.Track)?.song ?: (it as? SearchResult.TopTrack)?.song }
                            .firstOrNull { c ->
                                OwnFileMatcher.allKeys(c.title).any { it in OwnFileMatcher.allKeys(s.title) } &&
                                    s.artist.split(",", "&", "·").any { a -> OwnFileMatcher.sameArtist(a.trim(), c.artist) }
                            }
                    }.getOrNull()
                    // Its picture only when it is the same release: the studio song's cover on a
                    // live or other album's copy was the wrong cover.
                    cover = hit?.takeIf { h ->
                        s.albumName.isNullOrBlank() || h.albumName?.let { OwnLibrary.sameAlbum(s.albumName!!, it) } == true
                    }?.thumbnailUrl
                    length = length ?: hit?.durationText
                    // Not on YouTube Music: the shop's cover of the song (iTunes), when it is there.
                    if (cover == null && !s.albumName.isNullOrBlank()) cover = runCatching {
                        com.music.bitchord.data.cleanup.CoverMatch.itunesAlbum(s.albumName!!, s.artist.split(',', '·').first().trim())
                    }.getOrNull()
                    kotlinx.coroutines.delay(1_500)
                }
                // Nothing from the album itself: the cover it had stays.
                if (cover == null) cover = prefs?.getString(FORMER_COVER + id, null)
                prefs?.edit()?.remove(FORMER_COVER + id)?.apply()
                if (cover == null) prefs?.edit()?.putLong(NO_COVER + id, System.currentTimeMillis())?.apply()
                if (cover == null && length == null) continue
                found[id] = cover to length
                val updated = s.copy(thumbnailUrl = s.thumbnailUrl ?: cover, durationText = s.durationText ?: length)
                _liked.value = _liked.value + (id to updated)
                prefs?.edit()?.putString(LIKED + id, songJson(updated, anchors[id], likedTime(id)))?.apply()
                TrackLog.d("BitChord", "likes: a cover for '${s.title}' — ${cover?.take(60) ?: "none"}")
            }
            }
        } finally {
            filling = false
        }
    }

    // ── BitChord Audio: one like per song, whatever copies of it there are ──

    private fun seconds(s: Song): Int? = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    private val NOTE = Regex("\\s*[(\\[（【][^)\\]）】]*(karaoke|off ?vocal|without vocals?|w/o vocals?|no vocals?|backing track|instrumental|inst\\.|live|remix|mix|ver\\.|version|edit|acoustic|tv size|short)[^)\\]）】]*[)\\]）】]", RegexOption.IGNORE_CASE)
    private val VARIANT = Regex("(?i)karaoke|off ?vocal|without vocals?|w/o vocals?|no vocals?|backing track|tv size|instrumental|\\binst\\b|live|remix|\\bmix\\b|acoustic|ver\\.|version|edit|カラオケ")

    /** Whether [a] and [b] are the same song: one title (in any script), one artist, one length. */
    fun sameSong(a: Song, b: Song): Boolean {
        if (a.videoId == b.videoId) return true
        if (com.music.bitchord.data.sources.NotSame.blocked(a.videoId, b.videoId)) return false
        // A karaoke, live, re-recording, anniversary or other version is never the original.
        if (VARIANT.containsMatchIn(a.title) != VARIANT.containsMatchIn(b.title)) return false
        if (OwnFileMatcher.kindsOf(a.title, a.albumName) != OwnFileMatcher.kindsOf(b.title, b.albumName)) return false
        if (com.music.bitchord.data.sources.AlbumVersionContext.areIncompatibleAlbums(
                a.artist.ifBlank { b.artist },
                a.albumName,
                b.albumName,
            )
        ) return false
        val ka = runCatching { OwnFileMatcher.allKeys(a.title.replace(NOTE, "")) }.getOrDefault(emptySet()).filter { it.removePrefix("~").length >= 3 }
        val kb = runCatching { OwnFileMatcher.allKeys(b.title.replace(NOTE, "")) }.getOrDefault(emptySet())
        if (ka.none { it in kb }) return false
        val artistA = a.artist.split(',', '&', '·').map { it.trim() }.filter { it.isNotEmpty() }
        if (artistA.none { x -> b.artist.split(',', '&', '·').any { y -> OwnFileMatcher.sameArtist(x, y.trim()) } }) return false
        val sa = seconds(a)
        val sb = seconds(b)
        return sa == null || sb == null || kotlin.math.abs(sa - sb) <= 3
    }

    /** A song already liked that is [song] (another copy of it), if any. */
    fun likedTwin(song: Song): Song? =
        (LikedMusicCache.likedSongs.value + _liked.value.values).firstOrNull { it.videoId != song.videoId && sameSong(song, it) }

    /** Which of two copies keeps the like: the one on the phone, then the one with a cover and a length. */
    fun rank(s: Song): Int =
        (if (com.music.bitchord.download.Downloads.localCopyOf(s.videoId) != null) 8 else 0) +
            (if (isYouTubeId(s.videoId)) 4 else 0) +
            (if (!s.thumbnailUrl.isNullOrBlank()) 2 else 0) +
            (if (!s.durationText.isNullOrBlank()) 1 else 0)

    /**
     * Likes of the same song twice (two files of it in a pCloud folder, liked with the whole
     * album; or a file and its YouTube release): the copy that ranks lower loses its like.
     * Only likes kept here (files) are removed — a YouTube like stays as YouTube has it.
     */
    fun dedupe() {
        val all = (LikedMusicCache.likedSongs.value + _liked.value.values).distinctBy { it.videoId }
        val byKey = HashMap<String, MutableList<Song>>(all.size * 2)
        for (song in all) {
            for (k in runCatching { OwnFileMatcher.allKeys(song.title) }.getOrDefault(emptySet())) {
                if (k.removePrefix("~").length >= 3) byKey.getOrPut(k) { ArrayList(2) }.add(song)
            }
        }
        val gone = HashSet<String>()
        for (s in all) {
            if (s.videoId in gone || isYouTubeId(s.videoId) || s.videoId !in _liked.value) continue
            val ka = runCatching { OwnFileMatcher.allKeys(s.title.replace(NOTE, "")) }.getOrDefault(emptySet())
                .filter { it.removePrefix("~").length >= 3 }
            var twin: Song? = null
            outer@ for (k in ka) {
                val bucket = byKey[k] ?: continue
                for (cand in bucket) {
                    if (cand.videoId != s.videoId && cand.videoId !in gone && sameSong(s, cand)) {
                        twin = cand
                        break@outer
                    }
                }
            }
            if (twin == null) continue
            val loser = if (rank(twin) >= rank(s)) s else twin
            if (isYouTubeId(loser.videoId) || loser.videoId !in _liked.value) continue
            gone += loser.videoId
            com.music.bitchord.data.library.LikeBook.move(loser.videoId, if (loser === s) twin else s)
            TrackLog.d("BitChord", "likes: '${loser.title}' liked twice — kept '${(if (loser === s) twin else s).title}', removed the other copy")
        }
        gone.forEach { id -> _liked.value[id]?.let { setLocal(it, false, share = false) } }
        if (gone.isNotEmpty()) TrackLog.d("BitChord", "likes: ${gone.size} duplicate like(s) removed")
    }

    /**
     * Likes of your files that are no longer where they were (moved or renamed in pCloud —
     * they answered 404: no playing, no download, no cover) moved onto the same song in the
     * library just listed: in the same folder first, else anywhere. Its place in the list kept.
     */
    fun relink(library: List<Song>, complete: Boolean = true) {
        if (library.isEmpty()) return
        // BitChord Audio: only over a listing read whole — with folders missing, files there
        // looked gone and their likes jumped to other copies (some of them un-liked).
        if (!complete) {
            TrackLog.d("BitChord", "likes: library listing incomplete; no likes moved")
            return
        }
        fun dec(u: String) = runCatching { java.net.URLDecoder.decode(u.replace("+", "%2B"), "UTF-8") }.getOrDefault(u)
        val here = library.mapTo(HashSet()) { dec(it.videoId) }
        val stale = _liked.value.values.filter { it.videoId.startsWith("webdav:") && dec(it.videoId) !in here }
        if (stale.isEmpty()) return
        val byArtist = library.groupBy { OwnFileMatcher.key(it.artist.split(',', '&', '·').first().trim()) }
        val taken = _liked.value.keys.mapTo(HashSet()) { dec(it) }
        var moved = 0
        for (old in stale) {
            val artistKey = OwnFileMatcher.key(old.artist.split(',', '&', '·').first().trim())
            val pool = (byArtist[artistKey].orEmpty()).ifEmpty { library }
            val folder = dec(old.videoId).substringBeforeLast('/')
            val match = pool.filter { dec(it.videoId) !in taken && !unlikedHere(it.videoId) && sameSong(old, it) }
                .minByOrNull { if (dec(it.videoId).substringBeforeLast('/') == folder) 0 else 1 }
                ?: continue
            val at = likedTime(old.videoId)
            val anchor = anchors[old.videoId]
            val kept = match.copy(thumbnailUrl = match.thumbnailUrl ?: old.thumbnailUrl, durationText = match.durationText ?: old.durationText)
            anchors.remove(old.videoId)
            anchor?.let { anchors[kept.videoId] = it }
            _liked.value = _liked.value - old.videoId + (kept.videoId to kept)
            prefs?.edit()
                ?.remove(LIKED + old.videoId)
                ?.putString(LIKED + kept.videoId, songJson(kept, anchor, at))
                ?.apply()
            taken += dec(kept.videoId)
            com.music.bitchord.data.library.LikeBook.move(old.videoId, kept)
            moved++
            TrackLog.d("BitChord", "likes: '${old.title}' moved in pCloud — the like follows it to ${dec(kept.videoId).substringAfterLast('/')}")
        }
        if (moved > 0) {
            TrackLog.d("BitChord", "likes: $moved like(s) of moved files relinked, ${stale.size - moved} not found in the library")
            CloudBackup.soon(PREFS)
        }
    }

    /** BitChord Audio: files of liked songs found still there ([relinkGone]), not asked again this session. */
    private val stillThere = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * BitChord Audio: likes of files in the folders of a series page's [songs] (its files in pCloud,
     * as the catalog names them now) whose file is gone — [exists] says so, by asking pCloud — moved
     * onto the same song among [songs], in the same folder first. The library listing only knows
     * the files it lists ([relink]); a series' files renamed by the Mac were left behind otherwise.
     */
    suspend fun relinkGone(songs: List<Song>, exists: suspend (String) -> Boolean) {
        fun dec(u: String) = runCatching { java.net.URLDecoder.decode(u.replace("+", "%2B"), "UTF-8") }.getOrDefault(u)
        val files = songs.filter { it.videoId.startsWith("webdav:") }
        if (files.isEmpty()) return
        val here = files.mapTo(HashSet()) { dec(it.videoId) }
        // The series' top folders in the library ("…/<library>/Pokémon/").
        val mark = "/" + com.music.bitchord.data.library.LibraryRoot.name + "/"
        val roots = here.mapNotNull { p ->
            val i = p.indexOf(mark, ignoreCase = true)
            if (i < 0) null else p.substring(0, p.indexOf('/', i + mark.length).takeIf { it > 0 } ?: return@mapNotNull null) + "/"
        }.toSet()
        val candidates = _liked.value.values.filter { s ->
            val d = dec(s.videoId)
            s.videoId.startsWith("webdav:") && d !in here && s.videoId !in stillThere && roots.any { d.startsWith(it) }
        }
        if (candidates.isEmpty()) return
        val taken = _liked.value.keys.mapTo(HashSet()) { dec(it) }
        var moved = 0
        for (old in candidates) {
            val url = WebDavConfig.fileUrlOf(old.videoId) ?: continue
            if (exists(url)) { stillThere += old.videoId; continue }
            val folder = dec(old.videoId).substringBeforeLast('/')
            val match = files.filter { dec(it.videoId) !in taken && !unlikedHere(it.videoId) && sameSong(old, it) }
                .minByOrNull { if (dec(it.videoId).substringBeforeLast('/') == folder) 0 else 1 } ?: continue
            val at = likedTime(old.videoId)
            val anchor = anchors[old.videoId]
            val kept = match.copy(thumbnailUrl = match.thumbnailUrl ?: old.thumbnailUrl, durationText = match.durationText ?: old.durationText)
            anchors.remove(old.videoId)
            anchor?.let { anchors[kept.videoId] = it }
            _liked.value = _liked.value - old.videoId + (kept.videoId to kept)
            prefs?.edit()
                ?.remove(LIKED + old.videoId)
                ?.putString(LIKED + kept.videoId, songJson(kept, anchor, at))
                ?.apply()
            taken += dec(kept.videoId)
            com.music.bitchord.data.library.LikeBook.move(old.videoId, kept)
            moved++
            TrackLog.d("BitChord", "likes: '${old.title}' renamed in pCloud — the like follows it to ${dec(kept.videoId).substringAfterLast('/')}")
        }
        if (moved > 0) CloudBackup.soon(PREFS)
        TrackLog.d("BitChord", "likes: ${candidates.size} liked file(s) of a series page not where its catalog has them; $moved moved onto their renamed file")
    }

    /**
     * BitChord Audio: a local like's song written again (its title and artist as your file has
     * them), keeping its place. Nothing when [song] isn't liked here or is already the same.
     */
    fun rewrite(song0: Song) {
        val old = _liked.value[song0.videoId] ?: return
        if (old.title == song0.title && old.artist == song0.artist) return
        // Only the names change: the cover, album and length it had stay.
        val song = old.copy(title = song0.title, artist = song0.artist, albumName = song0.albumName ?: old.albumName)
        val anchor = anchors[song.videoId] ?: TOP
        _liked.value = _liked.value + (song.videoId to song)
        prefs?.edit()?.putString(LIKED + song.videoId, songJson(song, anchor, likedTime(song.videoId)))?.apply()
        CloudBackup.soon(PREFS)
        TrackLog.d("BitChord", "likes: '${old.title}' · ${old.artist} shown as your file: '${song.title}' · ${song.artist}")
    }

    /**
     * BitChord Audio: likes here whose names were read off a file name ("01" as the artist,
     * "Title - Artist - 2009" as the title) are named as the library has them, via [lookup].
     * Returns how many were renamed.
     */
    fun repairNames(lookup: (String) -> Song?): Int {
        var n = 0
        for (s in _liked.value.values.toList()) {
            if (!fileNamed(s)) continue
            val named = runCatching { lookup(s.videoId) }.getOrNull() ?: continue
            if (named.artist.isBlank() || TRACK_NO.matches(named.artist.trim())) continue
            rewrite(named)
            n++
        }
        return n
    }

    /**
     * BitChord Audio: likes of your files named by the file's own name when theirs don't fit
     * it: an artist that is only a folder of the path ("Anime", "Naruto", "Sailor Moon" — the
     * series, not who sings), or a title the file's name doesn't hold (a YouTube video's
     * title kept on the like). The library's files are named "Title - Artist - …".
     */
    fun nameFromPaths(): Int {
        var n = 0
        for (s in _liked.value.values.toList()) {
            if (!WebDavConfig.isWebDavId(s.videoId)) continue
            val path = runCatching {
                java.net.URLDecoder.decode(WebDavConfig.fileUrlOf(s.videoId).orEmpty().replace("+", "%2B"), "UTF-8")
            }.getOrNull()?.let { com.music.bitchord.data.library.LibraryRoot.relative(it) }.orEmpty()
            if (path.isEmpty()) continue
            val folders = path.split('/').dropLast(1).map(::plain)
            val base = path.substringAfterLast('/').substringBeforeLast('.')
            val parts = base.split(" - ").map { it.trim() }.filter { it.isNotEmpty() }
            fun skip(p: String) = TRACK_NO.matches(p) || YEAR.matches(p) || SECTION.matches(p) || plain(p) in folders
            val t0 = plain(s.title)
            fun holds(p: String): Boolean { val q = plain(p); return t0.isNotEmpty() && q.isNotEmpty() && (q.contains(t0) || (q.length > 3 && t0.contains(q))) }
            val titleIn = parts.any(::holds)
            val folderArtist = plain(s.artist).let { a -> a.isNotEmpty() && a in folders && parts.none { plain(it) == a } }
            if (titleIn && !folderArtist) continue
            // The title: the part that holds it, else the first that is no number, section or folder.
            val ti = parts.indexOfFirst { titleIn && holds(it) }.takeIf { it >= 0 } ?: parts.indexOfFirst { !skip(it) }.takeIf { it >= 0 } ?: continue
            val title = if (titleIn) s.title else parts[ti]
            val artist = if (folderArtist || !titleIn) parts.drop(ti + 1).firstOrNull { !skip(it) } ?: s.artist else s.artist
            if (title == s.title && artist == s.artist) continue
            rewrite(s.copy(title = title, artist = artist))
            n++
        }
        return n
    }

    private fun plain(x: String) = buildString { x.lowercase().forEach { if (it.isLetterOrDigit()) append(it) } }
    private val YEAR = Regex("^(19|20)[0-9]{2}$")
    private val SECTION = Regex("(?i)^(op|ed|in|insert|movie|ost|tv)\\s*[0-9]*$")

    private val TRACK_NO = Regex("^[0-9]{1,3}([-.][0-9]{1,3})?$")
    private val FILE_TITLE = Regex(" - .+ - (19|20)[0-9]{2}$")
    internal fun fileNamed(s: Song): Boolean =
        s.artist.isBlank() || TRACK_NO.matches(s.artist.trim()) || FILE_TITLE.containsMatchIn(s.title)

    /** BitChord Audio: as the one list of likes has it ([com.music.bitchord.data.library.LikeBook]); nobody else is told. */
    fun put(song: Song, at: Long) {
        val anchor = LikedMusicCache.likedSongs.value.firstOrNull { it.videoId != song.videoId }?.videoId ?: TOP
        anchors[song.videoId] = anchor
        _liked.value = _liked.value + (song.videoId to song)
        prefs?.edit()?.putString(LIKED + song.videoId, songJson(song, anchor, at))?.remove(GONE + song.videoId)?.apply()
        CloudBackup.soon(PREFS)
    }

    fun take(ids: Collection<String>) {
        if (ids.isEmpty()) return
        _liked.value = _liked.value - ids.toSet()
        prefs?.edit()?.apply { ids.forEach { remove(LIKED + it); putLong(GONE + it, System.currentTimeMillis()) } }?.apply()
        CloudBackup.soon(PREFS)
    }

    /** [share]: false when the song goes on being liked in another copy — the others aren't told it was un-liked. */
    fun setLocal(song: Song, like: Boolean, share: Boolean = true) {
        val id = song.videoId
        if (like) {
            // Another copy of this song is liked already (a whole folder liked, with two files
            // of a song in it): one like is enough.
            // (Only two files: a like moved from a video or a YouTube song onto your file is a swap.)
            likedTwin(song)?.takeIf { !isYouTubeId(it.videoId) && !isYouTubeId(id) }?.let { twin ->
                TrackLog.d("BitChord", "likes: '${song.title}' is liked already ('${twin.title}'); not liked twice")
                return
            }
            val anchor = LikedMusicCache.likedSongs.value.firstOrNull { it.videoId != id }?.videoId ?: TOP
            anchors[id] = anchor
            _liked.value = _liked.value + (id to song)
            prefs?.edit()?.putString(LIKED + id, songJson(song, anchor, System.currentTimeMillis()))?.remove(GONE + id)?.apply()
        } else {
            _liked.value = _liked.value - id
            // Marked, so pCloud's copy doesn't bring it back — with its time (BitChord Audio),
            // so a later like elsewhere still can ([CloudBackup]: the latest wins).
            prefs?.edit()?.remove(LIKED + id)?.putLong(GONE + id, System.currentTimeMillis())?.apply()
        }
        // BitChord Audio: these likes live nowhere else — to pCloud right away.
        CloudBackup.soon(PREFS)
        // BitChord Audio: and into BitChord Likes, shared with the Mac.
        // (Once the one list leads, it tells them: [com.music.bitchord.data.library.LikeBook].)
        if (share && !com.music.bitchord.data.library.LikeBook.leads) com.music.bitchord.data.library.BitChordLikes.record(song, like)
    }

    /** The YouTube song [song] is, by name, artist and length — or null. */
    suspend fun findOnYouTube(song: Song): Song? {
        val seconds = song.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
            ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }
        val results = YtMusicRepository.search("${song.title} ${song.artist}", SearchFilter.SONGS).getOrNull().orEmpty()
            .mapNotNull {
                when (it) {
                    is SearchResult.Track -> it.song
                    is SearchResult.TopTrack -> it.song
                    else -> null
                }
            }
            .filterNot { it.isVideo }
            .filterNot { com.music.bitchord.data.sources.NotSame.blocked(song.videoId, it.videoId) }
            .filter { r ->
                val rSec = TrackMatcher.secondsOf(r.durationText)
                OwnFileMatcher.kindsOf(song.title, song.albumName) == OwnFileMatcher.kindsOf(r.title, r.albumName) &&
                    (seconds == null || rSec == null || kotlin.math.abs(seconds - rSec) <= 4)
            }
        val target = TrackMatcher.Target(title = song.title, artist = song.artist, album = song.albumName, durationSec = seconds)
        val keys = OwnFileMatcher.titleKeys(song.title)
        return (TrackMatcher.ranked(results, target).firstOrNull()
            ?: results.firstOrNull { r ->
                OwnFileMatcher.titleKeys(r.title).any { it in keys } &&
                    OwnFileMatcher.sameArtist(song.artist, r.artist)
            }).also { found ->
                if (found == null) TrackLog.d("BitChord", "likes: no YouTube match for '${song.title}' among " +
                    results.take(4).joinToString { "'${it.title}' · ${it.artist} ${it.durationText}" })
            }
    }

    private fun songJson(s: Song, anchor: String? = null, at: Long? = null): String = JSONObject().apply {
        anchor?.let { put("anchor", it) }
        // BitChord Audio: when it was liked, so a backup merge can tell which came last.
        at?.takeIf { it > 0L }?.let { put("at", it) }
        put("id", s.videoId)
        put("title", s.title)
        put("artist", s.artist)
        s.albumName?.let { put("album", it) }
        s.durationText?.let { put("duration", it) }
        s.thumbnailUrl?.let { put("thumb", it) }
        s.sourceQuality?.let { put("quality", it) }
    }.toString()

    private fun songFrom(json: String): Song? = runCatching {
        val o = JSONObject(json)
        fun str(k: String) = if (o.has(k) && !o.isNull(k)) o.getString(k) else null
        Song(
            videoId = o.getString("id"),
            title = o.getString("title"),
            artist = o.optString("artist"),
            thumbnailUrl = str("thumb"),
            albumName = str("album"),
            durationText = str("duration"),
            sourceQuality = str("quality"),
        )
    }.getOrNull()
}
