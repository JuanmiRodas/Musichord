package com.music.bitchord.data

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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

    /**
     * BitChord Audio: whether the like of a file that moved, made at [since], must not land on [id]:
     * un-liked at that time or later, or for good. An older un-like doesn't count: handing a file's
     * like to its YouTube song leaves the file as un-liked, and a like given back to it since was
     * then sent to any other copy.
     */
    private fun refuses(id: String, since: Long): Boolean = unlikedHere(id) && !likedAfter(
        since,
        prefs?.takeIf { it.contains(GONE + id) }?.let { goneAt(it, id) },
        LikedMusicCache.unlikedAt(id).takeIf { LikedMusicCache.wasUnliked(id) },
    )

    /** When [id] was un-liked here: 0 for the un-likes of before December 2026, kept as a mark with no time. */
    private fun goneAt(p: SharedPreferences, id: String): Long = runCatching { p.getLong(GONE + id, 0L) }.getOrDefault(0L)

    /** Whether a like made at [since] is later than every one of [unlikes] (null: none; 0: of no known time). */
    internal fun likedAfter(since: Long, vararg unlikes: Long?): Boolean =
        since > 0L && unlikes.all { it == null || (it > 0L && it < since) }

    /**
     * The address of [id] to compare files by: decoded, its accents and kana marks written one way.
     * The Mac's data write them composed and pCloud lists many files with them apart: the same file
     * looked gone, and its like jumped to another copy.
     */
    internal fun address(id: String): String = java.text.Normalizer.normalize(
        runCatching { java.net.URLDecoder.decode(id.replace("+", "%2B"), "UTF-8") }.getOrDefault(id),
        java.text.Normalizer.Form.NFC,
    )

    /** BitChord Audio: when the like of [id] here was made (0 when not known). */
    fun likedTime(id: String): Long = times[id] ?: 0L
    private val times = java.util.concurrent.ConcurrentHashMap<String, Long>()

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
    private const val MAX_SEEN = 1_000
    private val seen = java.util.concurrent.ConcurrentHashMap<String, Song>()

    private fun noteSeen(song: Song) {
        if (seen.size >= MAX_SEEN && !seen.containsKey(song.videoId)) seen.clear()
        seen[song.videoId] = song
    }

    /** BitChord Audio: counts of in-memory seen/found/places maps (for the memory census). */
    fun cacheCounts(): Triple<Int, Int, Int> = Triple(seen.size, found.size, places.size)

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
                    val id = k.removePrefix(LIKED)
                    liked[id] = it
                    runCatching {
                        val o = JSONObject(v)
                        o.optString("anchor").takeIf(String::isNotEmpty)?.let { a -> places[id] = a }
                        times[id] = o.optLong("at", 0L)
                    }
                }
            }
        }
        _links.value = links
        _liked.value = liked
    }

    /**
     * BitChord Audio: whether [id] is a song or video of YouTube's: eleven characters, always.
     * Whatever is none of the other kinds used to count, so the Mac's references ("bc-…") were
     * sent to YouTube as songs, refused, and held up the likes behind them.
     */
    fun isYouTubeId(id: String): Boolean = YOUTUBE_ID.matches(id)

    private val YOUTUBE_ID = Regex("[A-Za-z0-9_-]{11}")

    /** [replacement] played in [original]'s place: a heart on it is a heart on [original]. */
    fun link(replacement: Song, original: Song) {
        noteSeen(replacement)
        if (replacement.videoId == original.videoId || !isYouTubeId(original.videoId)) return
        if (com.music.bitchord.data.sources.NotSame.blocked(replacement.videoId, original.videoId)) return
        if (_links.value[replacement.videoId] == original.videoId) return
        _links.value = _links.value + (replacement.videoId to original.videoId)
        prefs?.edit()?.putString(LINK + replacement.videoId, original.videoId)?.apply()
        CloudBackup.soon(PREFS)
    }

    /** The song [id] is, from whatever here knows it: played, liked, your file, or the Mac's song links. */
    internal fun known(id: String): Song? = seen[id] ?: _liked.value[id]
        ?: LikedMusicCache.songOf(id)
        ?: WebDavRepository.song(id)
        ?: runCatching { com.music.bitchord.data.library.LibraryLinks.songFor(id) }.getOrNull()?.copy(videoId = id)

    /** Whether [id] and [targetId] can share a heart given whatever metadata is known for both. */
    private fun compatibleLink(id: String, targetId: String, song: Song?): Boolean {
        if (com.music.bitchord.data.sources.NotSame.blocked(id, targetId)) return false
        if (com.music.bitchord.data.library.LibraryLinks.surelySame(id, targetId)) return true
        val a = song ?: known(id) ?: return true
        val b = known(targetId) ?: return true
        // BitChord Audio: each as its own file says it is, not as the list it is shown in does.
        val mine = com.music.bitchord.data.sources.RecordingIdentity.of(a)
        val liked = com.music.bitchord.data.sources.RecordingIdentity.of(b)
        return !com.music.bitchord.data.sources.RecordingIdentity.conflicts(
            liked.title, liked.artist, liked.albumName, seconds(liked)?.toDouble(), mine,
            video = liked.isVideo || SongVersions.looksLikeVideo(liked),
            loneAlbum = false,
        )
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

    /**
     * BitChord Audio: the songs whose heart [id] may share, nearest first — the YouTube song it is
     * tied to, then the liked release of that one. The star shows the first of them that has a
     * like, and a tap acts on that same one ([heartOf]): asked in two different ways, a song with
     * an empty star was found liked under another name when tapped, and its like went nowhere.
     */
    fun heartsOf(id: String, song: Song? = null): Sequence<String> = sequence {
        val been = hashSetOf(id)
        var at = id
        while (been.size <= 3) {
            val next = youTubeOf(at, song.takeIf { at == id })?.takeIf(been::add) ?: break
            if (at != id && !compatibleLink(id, next, song)) break
            yield(next)
            at = next
        }
        // Another file of yours of the same track (a concert's copy in another folder), when that one is liked.
        for (copy in com.music.bitchord.data.library.ArtistPages.copiesOf(id)) {
            if (com.music.bitchord.data.sources.NotSame.blocked(id, copy)) continue
            val liked = copy.takeIf(::hasLike) ?: youTubeOf(copy)?.takeIf { hasLike(it) && !com.music.bitchord.data.sources.NotSame.blocked(id, it) } ?: continue
            if (been.add(liked)) yield(liked)
        }
    }

    /** Whether [id] itself is liked: tapped, in Liked Music, or only here. */
    fun hasLike(id: String): Boolean = when (LikeState.overrides.value[id]) {
        // The one list says so; the lists made from it only for what it doesn't know.
        null -> com.music.bitchord.data.library.LikeBook.saysOf(id) ?: (id in LikedMusicCache.likedIds.value || id in _liked.value)
        else -> LikeState.overrides.value[id] == com.music.bitchord.data.model.LikeStatus.LIKE
    }

    /** The song a tap on [id]'s star likes or un-likes: the liked one it shares a heart with, else its YouTube song. */
    fun heartOf(id: String, song: Song? = null): String? {
        val hearts = heartsOf(id, song).toList()
        return hearts.firstOrNull(::hasLike) ?: hearts.firstOrNull()
    }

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

    /**
     * BitChord Audio: the songs of [sameAs] an un-like of [id] takes along: those whose heart it may
     * share ([compatibleLink], as the star asks). A link kept here long ago can tie two songs by
     * different artists: the star never followed it, but the un-like did and took the other's like.
     */
    fun heartCopiesOf(id: String): Set<String> {
        val members = runCatching { com.music.bitchord.data.library.LibraryLinks.membersOf(id) }.getOrDefault(emptySet())
        return sameAs(id).filterTo(LinkedHashSet()) { c ->
            (c == id || c in members || compatibleLink(c, id, null)).also {
                if (!it && hasLike(c)) TrackLog.d("BitChord", "likes: $c is tied to $id but is another song — its like stays")
            }
        }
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
        _links.update { it + (id to likedId) }
    }

    /**
     * BitChord Audio: many [alias]es at once, found for the songs of a page or a search. Added to
     * the library's ([aliasAll]), never in their place: put in through it, each page opened threw
     * away the shared hearts of the whole library and of every page before it.
     */
    fun aliasFound(pairs: Map<String, String>) {
        val valid = pairs.filter { (k, v) -> k != v && !com.music.bitchord.data.sources.NotSame.blocked(k, v) }
        if (valid.isNotEmpty()) _links.update { it + valid }
    }

    /**
     * BitChord Audio: many [alias]es at once — every id of a recording to its liked song, from
     * the library's song links ([com.music.bitchord.data.library.LibraryLinks]). Not stored:
     * worked out again from the links each time they are read. Replaces the previous set.
     */
    fun aliasAll(pairs: Map<String, String>) {
        val stored = prefs?.all?.keys?.filter { it.startsWith(LINK) }?.mapTo(HashSet()) { it.removePrefix(LINK) }.orEmpty()
        val valid = pairs.filter { (k, v) -> k != v && !com.music.bitchord.data.sources.NotSame.blocked(k, v) }
        val before = fromLibrary
        fromLibrary = valid.keys
        _links.update { now ->
            now.filter { (k, v) -> (k in stored || k !in before) && !com.music.bitchord.data.sources.NotSame.blocked(k, v) } + valid
        }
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
        if (refuses(now.videoId, likedTime(oldId))) {
            TrackLog.d("BitChord", "likes: '${old.title}' not moved to $why — that copy was un-liked")
            return false
        }
        val kept = carry(old, now)
        TrackLog.d("BitChord", "likes: '${old.title}' — the like moves to $why (${runCatching { java.net.URLDecoder.decode(kept.videoId.substringAfterLast('/'), "UTF-8") }.getOrDefault(kept.videoId)})")
        CloudBackup.soon(PREFS)
        return true
    }

    /** The id a like here of the file [id] is kept under, however its address is written; null when it isn't liked here. */
    fun likedAs(id: String): String? = address(id).let { at -> _liked.value.keys.firstOrNull { address(it) == at } }

    /** The like of [old] held by [now] from here on: its date and its place kept, with the cover or length [now] lacks. */
    private fun carry(old: Song, now: Song): Song {
        val kept = now.copy(thumbnailUrl = now.thumbnailUrl ?: old.thumbnailUrl, durationText = now.durationText ?: old.durationText)
        val at = likedTime(old.videoId)
        val place = places.remove(old.videoId)
        times.remove(old.videoId)
        _liked.update { it - old.videoId }
        prefs?.edit()?.remove(LIKED + old.videoId)?.apply()
        keep(kept, place, at)
        com.music.bitchord.data.library.LikeBook.move(old.videoId, kept)
        return kept
    }

    /** [song]'s like here as given, written down. */
    private fun keep(song0: Song, place: String?, at: Long) {
        // BitChord Audio: whoever likes it, never with a folder as its artist.
        val song = com.music.bitchord.data.library.LibraryNames.named(song0)
        place?.let { places[song.videoId] = it }
        times[song.videoId] = at
        _liked.update { it + (song.videoId to song) }
        prefs?.edit()?.putString(LIKED + song.videoId, songJson(song, place, at))?.remove(GONE + song.videoId)?.apply()
    }

    /** A song seen playing, so a heart tapped on it knows its name. */
    fun saw(song: Song) {
        noteSeen(song)
    }

    fun songFor(id: String): Song? =
        seen[id] ?: _liked.value[id] ?: WebDavRepository.song(id)

    /** BitChord Audio: where in Liked Music each song liked here belongs ([LikePlaces]). */
    private val places = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** BitChord Audio: [mine] in their places among [list]. */
    fun placeAmong(mine: List<Song>, list: List<Song>): List<Song> = LikePlaces.among(
        mine, list,
        placeOf = { places[it] },
        likedAt = ::likedTime,
        timeOf = { maxOf(LikedMusicCache.likedTime(it), com.music.bitchord.data.library.LikeBook.likedAt(it)) },
        datedSince = com.music.bitchord.data.library.LikeBook.since,
    ).also { all ->
        TrackLog.d("BitChord", "likes: ${mine.size} of your files among ${list.size}; first: " + all.take(5).joinToString { "'${it.title}' (${likedTime(it.videoId).takeIf { t -> t > 0L } ?: com.music.bitchord.data.library.LikeBook.likedAt(it.videoId)}${if (places[it.videoId] == LikePlaces.TOP) " ^" else ""})" })
    }

    /** A like just made: above every other. */
    private fun newest(id: String): String =
        LikePlaces.above(LikedMusicCache.likedSongs.value, 0, id) ?: LikePlaces.TOP

    /** BitChord Audio: the song's cover now — your file's folder art when the like saved none. */
    fun withCover(song: Song): Song {
        found[song.videoId]?.let { return song.copy(thumbnailUrl = song.thumbnailUrl ?: it.first, durationText = song.durationText ?: it.second) }
        if (!song.thumbnailUrl.isNullOrBlank() || !WebDavConfig.isWebDavId(song.videoId)) return song
        // BitChord Audio: the file's own picture as the library index has it, then the library's
        // cover for its folder (covers.json) — never the whole library in memory.
        val thumb = runCatching { com.music.bitchord.data.webdav.LibraryIndex.song(song.videoId)?.thumbnailUrl }.getOrNull()
            ?: runCatching { com.music.bitchord.data.library.LibraryCovers.coverFor(song.videoId) }.getOrNull()
                ?.let { com.music.bitchord.data.remote.RemoteArtworkStore.embeddedUrlFor(song.videoId, it) }
            // Another file of the same folder (its album) with a picture.
            ?: runCatching {
                val folder = song.videoId.removePrefix("webdav:").substringBeforeLast('/')
                com.music.bitchord.data.webdav.LibraryIndex.inFolder(folder)
                    .firstOrNull { it.videoId.removePrefix("webdav:").substringBeforeLast('/') == folder && !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            }.getOrNull()
        return if (!thumb.isNullOrBlank()) song.copy(thumbnailUrl = thumb) else song
    }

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
                        keep(cleared, places[id], likedTime(id))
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
                    keep(updated, places[id], likedTime(id))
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
                keep(updated, places[id], likedTime(id))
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
        if (com.music.bitchord.data.sources.RecordingIdentity.otherNumber(a.title, b.title)) return false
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
                    // BitChord Audio: a like is only taken away on a length that agrees (or the same album).
                    if (cand.videoId != s.videoId && cand.videoId !in gone && sameSong(s, cand) &&
                        ((seconds(s) != null && seconds(cand) != null) || OwnFileMatcher.sameAlbum(s.albumName, cand.albumName))
                    ) {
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
        val here = library.mapTo(HashSet()) { address(it.videoId) }
        val stale = _liked.value.values.filter { it.videoId.startsWith("webdav:") && address(it.videoId) !in here }
        if (stale.isEmpty()) return
        val byArtist = library.groupBy { OwnFileMatcher.key(it.artist.split(',', '&', '·').first().trim()) }
        val taken = _liked.value.keys.mapTo(HashSet()) { address(it) }
        var moved = 0
        for (old in stale) {
            val artistKey = OwnFileMatcher.key(old.artist.split(',', '&', '·').first().trim())
            val pool = (byArtist[artistKey].orEmpty()).ifEmpty { library }
            val folder = address(old.videoId).substringBeforeLast('/')
            val match = pool.filter { address(it.videoId) !in taken && !refuses(it.videoId, likedTime(old.videoId)) && sameSong(old, it) }
                .minByOrNull { if (address(it.videoId).substringBeforeLast('/') == folder) 0 else 1 }
                ?: continue
            val kept = carry(old, match)
            taken += address(kept.videoId)
            moved++
            TrackLog.d("BitChord", "likes: '${old.title}' moved in pCloud — the like follows it to ${address(kept.videoId).substringAfterLast('/')}")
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
        val files = songs.filter { it.videoId.startsWith("webdav:") }
        if (files.isEmpty()) return
        val here = files.mapTo(HashSet()) { address(it.videoId) }
        // The series' top folders in the library ("…/<library>/Pokémon/").
        val mark = "/" + com.music.bitchord.data.library.LibraryRoot.name + "/"
        val roots = here.mapNotNull { p ->
            val i = p.indexOf(mark, ignoreCase = true)
            if (i < 0) null else p.substring(0, p.indexOf('/', i + mark.length).takeIf { it > 0 } ?: return@mapNotNull null) + "/"
        }.toSet()
        val candidates = _liked.value.values.filter { s ->
            val d = address(s.videoId)
            s.videoId.startsWith("webdav:") && d !in here && s.videoId !in stillThere && roots.any { d.startsWith(it) }
        }
        if (candidates.isEmpty()) return
        val taken = _liked.value.keys.mapTo(HashSet()) { address(it) }
        var moved = 0
        for (old in candidates) {
            val url = WebDavConfig.fileUrlOf(old.videoId) ?: continue
            if (exists(url)) { stillThere += old.videoId; continue }
            val folder = address(old.videoId).substringBeforeLast('/')
            val match = files.filter { address(it.videoId) !in taken && !refuses(it.videoId, likedTime(old.videoId)) && sameSong(old, it) }
                .minByOrNull { if (address(it.videoId).substringBeforeLast('/') == folder) 0 else 1 } ?: continue
            val kept = carry(old, match)
            taken += address(kept.videoId)
            moved++
            TrackLog.d("BitChord", "likes: '${old.title}' renamed in pCloud — the like follows it to ${address(kept.videoId).substringAfterLast('/')}")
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
        if (old.title == song0.title && old.artist == song0.artist && (song0.albumName ?: old.albumName) == old.albumName) return
        // Only the names change: the cover, album and length it had stay.
        val song = old.copy(title = song0.title, artist = song0.artist, albumName = song0.albumName ?: old.albumName)
        keep(song, places[song.videoId], likedTime(song.videoId))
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
     * BitChord Audio: likes of your files kept with no artist but a folder's name, a number or
     * their album ("Anime", "02") get the file's own ([com.music.bitchord.data.library.LibraryNames]).
     */
    fun nameAsFiles(): Int = _liked.value.values.toList().count { s ->
        val named = com.music.bitchord.data.library.LibraryNames.named(s)
        (named.artist != s.artist || named.albumName != s.albumName).also { if (it) rewrite(named) }
    }

    private val TRACK_NO = Regex("^[0-9]{1,3}([-.][0-9]{1,3})?$")
    private val FILE_TITLE = Regex(" - .+ - (19|20)[0-9]{2}$")
    internal fun fileNamed(s: Song): Boolean =
        s.artist.isBlank() || TRACK_NO.matches(s.artist.trim()) || FILE_TITLE.containsMatchIn(s.title)

    /** BitChord Audio: as the one list of likes has it ([com.music.bitchord.data.library.LikeBook]); nobody else is told. */
    fun put(song: Song, at: Long) {
        // An old like put back goes by its date, not above every newer one.
        val recent = at == 0L || at > System.currentTimeMillis() - 24 * 60 * 60_000L
        keep(song, if (recent) newest(song.videoId) else null, at)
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
            keep(song, newest(id), System.currentTimeMillis())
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

    /**
     * The YouTube song [song] is, or null: the one the Mac's song links give it, else by its name,
     * then its Japanese names; the same artist, kind of version and length. The one search for it, whoever asks: a like made here, the
     * weekly look for the likes YouTube lacked ([LikeLinker]), and the song of a music video.
     * [thorough]: when the search doesn't give it, its artist's releases too ([YouTubeCatalogue], slow).
     */
    suspend fun findOnYouTube(song: Song, thorough: Boolean = false): Song? {
        // A video's length is its own (an intro, a longer end): it says nothing of the song's.
        val video = song.isVideo || SongVersions.looksLikeVideo(song)
        // Linked already: nothing to search for. (A file liked only here is its own heart, so
        // [youTubeOf] doesn't give the song it is linked to, and it was searched by name.)
        if (!video) {
            for (id in runCatching { com.music.bitchord.data.library.LibraryLinks.youTubeIdsOf(song.videoId) }.getOrDefault(emptyList())) {
                if (id == song.videoId) continue
                likeableOnYouTube(song, id)?.takeUnless(com.music.bitchord.data.library.LikesImport::takenAway)?.let {
                    TrackLog.d("BitChord", "likes: '${song.title}' · ${song.artist} is ${it.videoId} by the song links")
                    return it
                }
            }
        }
        val seconds = if (video) null else seconds(song)
        val title = if (video) SongVersions.songTitle(song.title) else song.title
        val artists = song.artist.split(',', '&', '·').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(song.artist) }
        // "Artist - Title": the artist's name alone is no title.
        val keys = OwnFileMatcher.titleKeys(title).let { k -> if (video && k.size > 1) k - artists.map(OwnFileMatcher::key).toSet() else k }
        fun fitting(rows: List<Song>) = rows.filter { r ->
            r.videoId != song.videoId && !com.music.bitchord.data.sources.NotSame.blocked(song.videoId, r.videoId) && !com.music.bitchord.data.library.LikesImport.takenAway(r) &&
                OwnFileMatcher.kindsOf(title, song.albumName) == OwnFileMatcher.kindsOf(r.title, r.albumName) &&
                !com.music.bitchord.data.sources.RecordingIdentity.otherNumber(title, r.title) &&
                seconds(r).let { seconds == null || it == null || kotlin.math.abs(seconds - it) <= 4 }
        }
        fun named(rows: List<Song>, wanted: Set<String> = keys, keysOf: (String) -> Set<String> = OwnFileMatcher::titleKeys) = rows.firstOrNull { r ->
            keysOf(r.title).any { it in wanted } && artists.any { OwnFileMatcher.sameArtist(it, r.artist) }
        }
        val rows = songsFor("$title ${song.artist}")
        val results = fitting(rows)
        // A video becomes a song only by its very name and artist, never by likeness.
        val found = (if (video) null else TrackMatcher.ranked(results, TrackMatcher.Target(title = title, artist = song.artist, album = song.albumName, durationSec = seconds))
            // The matcher lets an equal length stand in for the artist: enough to play a song, not
            // to like one. Another band's song of that name, or a cover as long, took the like.
            .firstOrNull { credits(song.artist, it.artist) })
            ?: named(results)
            ?: findByJapaneseNames(song, title, seconds)
            ?: if (thorough && !video && seconds != null) YouTubeCatalogue.find(song) { tracks -> named(fitting(tracks), OwnFileMatcher.allKeys(title), OwnFileMatcher::allKeys) }
                ?.also { TrackLog.d("BitChord", "likes: '${song.title}' · ${song.artist} is ${it.videoId}, on its artist's releases (the search didn't give it)") } else null
        if (found == null) TrackLog.d("BitChord", "likes: no YouTube match for '${song.title}' among ${rows.size} rows, ${results.size} as long: " +
            results.take(4).joinToString { "'${it.title}' · ${it.artist} ${it.durationText}" })
        return found
    }

    /** Whether [there], a credit on YouTube, names an artist of [here]: any of them, in any script, or one linked to it. */
    internal fun credits(here: String, there: String): Boolean {
        fun names(credit: String) = credit.split(CREDIT_PARTS).map { it.trim() }.filter { it.isNotEmpty() } + credit
        val other = names(there)
        return names(here).any { a -> other.any { b -> OwnFileMatcher.sameArtist(a, b) } } ||
            runCatching { com.music.bitchord.data.sources.ArtistLinks.linked(there, here) }.getOrDefault(false)
    }

    private val CREDIT_PARTS = Regex("[,&·:;()（）]")

    /** Whether [there] is another recording of [mine] by its name or its length ("Theme 2018" for "Theme"). */
    internal fun otherVersion(mine: Song, there: Song): Boolean {
        val a = seconds(mine)
        val b = seconds(there)
        return com.music.bitchord.data.sources.RecordingIdentity.otherNumber(mine.title, there.title) ||
            OwnFileMatcher.kindsOf(mine.title, mine.albumName) != OwnFileMatcher.kindsOf(there.title, there.albumName) ||
            (a != null && b != null && kotlin.math.abs(a - b) > 4)
    }

    @Volatile private var othersTold = false

    /**
     * Likes of your files that went to a YouTube song under another artist (before [findOnYouTube]
     * asked for the same one), or to another version of the song, told in the log once a run.
     * Nothing is changed.
     */
    fun tellLikesOfOthers() {
        if (othersTold) return
        othersTold = true
        val p = prefs ?: return
        val liked = LikedMusicCache.likedIds.value
        val held = _links.value.filter { (file, yt) -> !isYouTubeId(file) && yt in liked && p.contains(GONE + file) }.mapNotNull { (file, yt) ->
            val mine = known(file) ?: return@mapNotNull null
            val there = LikedMusicCache.songOf(yt) ?: return@mapNotNull null
            Triple(credits(mine.artist, there.artist), otherVersion(mine, there), "'${mine.title}' · ${mine.artist} ${mine.durationText ?: "?"} → '${there.title}' · ${there.artist} ${there.durationText ?: "?"} ($yt)")
        }.distinct()
        val others = held.filter { !it.first }.map { it.third }.sorted()
        val versions = held.filter { it.first && it.second }.map { it.third }.sorted()
        TrackLog.d("BitChord", "likes of your files held by a YouTube song under another artist: ${others.size}")
        others.chunked(5).forEach { TrackLog.d("BitChord", "likes under another artist: " + it.joinToString(" | ")) }
        TrackLog.d("BitChord", "likes of your files held by another version of the song on YouTube: ${versions.size}")
        versions.chunked(5).forEach { TrackLog.d("BitChord", "likes under another version: " + it.joinToString(" | ")) }
    }

    /**
     * The song [id] is on YouTube when it is [song] by YouTube's own name and length for it, else
     * null. The links can have an id on the wrong recording, and a like sent there is a like on
     * another song.
     */
    suspend fun sameOnYouTube(song: Song, id: String): Song? {
        val there = YtMusicRepository.trackLinks(id).getOrNull() ?: return null
        // Compared by ear on the Mac: that recording, whatever its name or length there.
        if (com.music.bitchord.data.library.LibraryLinks.surelySame(song.videoId, id)) return there
        val same = sameByName(song, there)
        if (!same) TrackLog.d("BitChord", "likes: $id is '${there.title}' · ${there.artist} on YouTube, not '${song.title}'; not liked for it")
        return there.takeIf { same }
    }

    private fun sameByName(song: Song, there: Song): Boolean = !com.music.bitchord.data.sources.RecordingIdentity.conflicts(
        // Not the artist: a character's song is under its singer there, and the Mac checked it.
        song.title, song.artist, song.albumName, seconds(song)?.toDouble(), there.copy(artist = song.artist), loneAlbum = false,
    )

    /**
     * BitChord Audio: the song to like on YouTube for [song], linked to [id] ([sameOnYouTube]). When
     * [id] is a music video YouTube pairs with a song, its Liked Music lists that song instead: the
     * like goes to it straight away, so it doesn't come back as a new like under an id never seen;
     * and to neither when that song is another version (an album's, a radio edit).
     */
    suspend fun likeableOnYouTube(song: Song, id: String): Song? {
        val there = sameOnYouTube(song, id) ?: return null
        val release = YtMusicRepository.songReleaseOf(there) ?: return there
        if (sameByName(song, release)) return release
        TrackLog.d("BitChord", "likes: $id is a video YouTube lists as '${release.title}' (${release.videoId}), another version of '${song.title}'; not liked for it")
        return null
    }

    private suspend fun findByJapaneseNames(song: Song, title: String, seconds: Int?): Song? {
        val names = runCatching { com.music.bitchord.data.sources.JapaneseNames.of(song) }.getOrNull()?.takeUnless { it.isEmpty } ?: return null
        fun keysOf(t: String) = OwnFileMatcher.titleKeys(t) + runCatching { OwnFileMatcher.soundKeys(t) }.getOrDefault(emptySet())
        val keys = keysOf(title)
        for (q in names.queries(song.artist).take(3)) {
            songsFor(q).firstOrNull { r ->
                val rSec = seconds(r)
                r.videoId != song.videoId && !com.music.bitchord.data.sources.NotSame.blocked(song.videoId, r.videoId) && !com.music.bitchord.data.library.LikesImport.takenAway(r) &&
                    !com.music.bitchord.data.sources.RecordingIdentity.otherNumber(title, r.title) &&
                    keysOf(r.title).any { it in keys } &&
                    (seconds == null || rSec == null || kotlin.math.abs(seconds - rSec) <= 3) &&
                    OwnFileMatcher.sameRecording(title, song.albumName, seconds, r.title, r.albumName, rSec, lengthsChecked = true) &&
                    (OwnFileMatcher.sameArtist(song.artist, r.artist) || names.artists.any { OwnFileMatcher.sameArtist(it, r.artist) })
            }?.let { return it }
            kotlinx.coroutines.delay(500)
        }
        return null
    }

    private suspend fun songsFor(query: String): List<Song> =
        YouTubeCatalogue.search(query, SearchFilter.SONGS)
            .mapNotNull { (it as? SearchResult.Track)?.song ?: (it as? SearchResult.TopTrack)?.song }
            .filterNot { it.isVideo }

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
            // BitChord Audio: likes saved with a library cover (their folder's) show the file's own.
            thumbnailUrl = str("thumb")?.let {
                val file = o.getString("id")
                if (WebDavConfig.isWebDavId(file) && com.music.bitchord.data.library.LibraryCovers.isCover(it)) {
                    com.music.bitchord.data.remote.RemoteArtworkStore.embeddedUrlFor(file, it)
                } else it
            },
            albumName = str("album"),
            durationText = str("duration"),
            sourceQuality = str("quality"),
        )
    }.getOrNull()
}
