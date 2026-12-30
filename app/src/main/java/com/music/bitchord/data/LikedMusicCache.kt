package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.data.library.LikeBook
import com.music.bitchord.data.model.Song
import java.io.File
import kotlinx.coroutines.launch

/**
 * BitChord Audio: the Liked Music list as it was last seen, kept on the device.
 *
 * Upstream walks every page of Liked Music each time the page is opened — for a
 * large collection that is many requests and a list that keeps growing under
 * the listener's thumb. With this, the saved list is on screen at once and only
 * the first page is fetched: Liked Music is ordered newest first, so the songs
 * liked since last time are exactly the ones in front of the first song already
 * saved. See [merge].
 *
 * One file per YouTube profile, since each has its own Liked Music. A full walk
 * still happens when the saved list is older than [FULL_REFRESH_MS], so songs
 * un-liked from another device eventually leave too.
 */
object LikedMusicCache {

    /** Both ids the app uses for Liked Music. */
    val IDS = setOf(YtMusicRepository.LIKED_MUSIC, "LM")

    /** A week: after that the whole list is fetched again rather than merged. */
    const val FULL_REFRESH_MS = 7L * 24 * 60 * 60 * 1000

    data class Saved(val songs: List<Song>, val savedAt: Long) {
        val stale: Boolean get() = resyncDue || System.currentTimeMillis() - savedAt > FULL_REFRESH_MS
    }

    @Volatile
    private var dir: File? = null

    /** BitChord Audio: the account signed in, for a read before any list was opened. */
    @Volatile
    var activeProfile: () -> String? = { null }

    fun init(context: Context) {
        dir = File(context.filesDir, "liked_music_cache").apply { mkdirs() }
        placements = context.getSharedPreferences("bitchord_liked_placements", Context.MODE_PRIVATE)
        unliked = context.getSharedPreferences(UNLIKED_PREFS, Context.MODE_PRIVATE)
        likedAt = context.getSharedPreferences(LIKED_AT_PREFS, Context.MODE_PRIVATE)
        resyncDue = (placements?.getInt(RESYNC_KEY, 0) ?: RESYNC) < RESYNC
    }

    const val UNLIKED_PREFS = "bitchord_unliked"
    const val LIKED_AT_PREFS = "bitchord_liked_at"

    /**
     * BitChord Audio: another copy of the un-likes and likes-again (pCloud's backup: an old
     * install, another phone) merged with this phone's — for each song, whichever came last
     * wins. [remoteUnliked] and [remoteLikedAt] map a song id to its time.
     * @return how many songs changed here.
     */
    fun mergeRemote(remoteUnliked: Map<String, Long>, remoteLikedAt: Map<String, Long>): Int {
        val u = unliked ?: return 0
        val l = likedAt ?: return 0
        var changed = 0
        val unlikeEdit = u.edit()
        val likeEdit = l.edit()
        val newlyUnliked = HashSet<String>()
        for (id in remoteUnliked.keys + remoteLikedAt.keys) {
            val localUn = if (u.contains(id)) u.getLong(id, 0L) else 0L
            val localLike = l.getLong(id, 0L)
            val un = maxOf(localUn, remoteUnliked[id] ?: 0L)
            val like = maxOf(localLike, remoteLikedAt[id] ?: 0L)
            if (like > localLike) likeEdit.putLong(id, like)
            if (un > like) {
                if (!u.contains(id) || un != localUn) { unlikeEdit.putLong(id, un); if (!u.contains(id)) { newlyUnliked += id; changed++ } }
            } else if (u.contains(id)) {
                unlikeEdit.remove(id); changed++
            }
        }
        unlikeEdit.apply()
        likeEdit.apply()
        dropFromSaved(newlyUnliked)
        return changed
    }

    // BitChord Audio: lists saved before un-likes were kept out of them still hold songs
    // un-liked since (SARD UNDERGROUND covers the reviewer replaced): walked once in full.
    // 2: likes kept with an upload's channel as their artist (see UploadCredits).
    private const val RESYNC = 2
    private const val RESYNC_KEY = "~resync"
    @Volatile private var resyncDue = false

    /** The whole of YouTube's Liked Music was just walked and saved. */
    fun walkedWhole() {
        resyncDue = false
        placements?.edit()?.putInt(RESYNC_KEY, RESYNC)?.putString(WALKED_KEY, System.currentTimeMillis().toString())?.apply()
    }

    private const val WALKED_KEY = "~walkedAt"

    /** Whether the whole list is due a walk: never walked, a resync asked for, or a week old. */
    fun walkDue(): Boolean {
        if (resyncDue) return true
        val at = placements?.getString(WALKED_KEY, null)?.toLongOrNull() ?: return true
        // A copy of the likes kept here ([com.music.bitchord.data.library.LikeBook]): read each night,
        // so what is done in YouTube Music's own app is known the next day.
        return System.currentTimeMillis() - at > if (LikeBook.leads) 20 * 60 * 60_000L else FULL_REFRESH_MS
    }

    @Volatile private var walkJob: kotlinx.coroutines.Job? = null

    /**
     * BitChord Audio: YouTube's whole Liked Music walked in the background — in the night
     * hours, with the app left alone, a page every few seconds — and saved. The page itself
     * never walks it any more: it shows the saved list with the newest likes merged in front.
     */
    fun walkAtNight(reason: String) {
        if (!walkDue() || walkJob?.isActive == true) return
        walkJob = scope.launch {
            TrackLog.d("BitChord", "liked music: whole list to be walked tonight ($reason)")
            NightShift.work("liked music list") { walk { kotlinx.coroutines.delay(3_000); NightShift.breathe() } }
        }
    }

    /** All of it, a page at a time, while [goOn] (asked before each) says so. True when read to its end. */
    suspend fun walk(goOn: suspend () -> Boolean): Boolean {
        // At night the app may not have been opened: its saved list is read first, or the likes
        // YouTube takes and doesn't list would drop out of it and be put back on top.
        val profile = lastProfile ?: activeProfile()
        load(profile)
        val since = System.currentTimeMillis()
        val first = YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC).getOrNull() ?: return false
        val seen = HashSet<String>()
        val all = ArrayList<Song>(4500)
        first.songs.filterTo(all) { seen.add(it.videoId) }
        val tokens = HashSet<String>()
        var next = first.continuation
        while (next != null && tokens.add(next)) {
            if (!goOn()) return false
            val page = YtMusicRepository.moreSongs(next).getOrNull() ?: return false
            page.songs.filterTo(all) { seen.add(it.videoId) }
            next = page.continuation
        }
        saysTotal(first, all.size)
        val twoIds = all.mapNotNull { s -> com.music.bitchord.data.innertube.RowIds.of(s.videoId).takeIf { it.isNotEmpty() }?.let { "${s.videoId} '${s.title}' ← ${it.joinToString("/")}" } }
        if (twoIds.isNotEmpty()) TrackLog.d("BitChord", "liked music: ${twoIds.size} rows kept under another id than the one shown: " + twoIds.take(40).joinToString())
        val noted = LikeBook.youtubeListed(all, whole = true, since = since)
        val here = alive(all)
        val kept = withHeld(here, load(profile)?.songs.orEmpty())
        save(profile, kept)
        walkedWhole()
        TrackLog.d("BitChord", "liked music: whole list walked — ${kept.size} songs saved (${all.size - kept.size} un-liked here left out)")
        noted?.join() // Which of them are new is asked of the list of likes.
        onWalked?.invoke(here)
        return true
    }

    /** How many songs YouTube says it has, beside how many it lists: whether that number can be gone by. */
    private fun saysTotal(page: YtMusicRepository.SongPage, listed: Int?) {
        TrackLog.d("BitChord", "liked music: YouTube says '${page.header?.stats.orEmpty()}'" + (listed?.let { "; its whole list has $it songs" } ?: "") + "; ${_likedSongs.value.size} in the saved one")
    }

    /** Told that likes made outside the app were found on opening it. */
    @Volatile
    var onNew: (() -> Unit)? = null

    /**
     * BitChord Audio: the likes made on YouTube Music since: its list from the newest one down to
     * the first already saved — a page nearly always. False when it didn't answer.
     */
    suspend fun readNew(): Boolean {
        val profile = lastProfile ?: activeProfile()
        val saved = load(profile)?.songs?.takeIf { it.isNotEmpty() } ?: return false
        val first = YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC).getOrNull() ?: return false
        saysTotal(first, null)
        var fresh = first.songs.distinctBy { it.videoId }
        var next = first.continuation
        var pages = 1
        var merged = merge(fresh, saved)
        while (merged == null && next != null && pages < MOST_NEW_PAGES) {
            kotlinx.coroutines.delay(3_000)
            val page = YtMusicRepository.moreSongs(next).getOrNull() ?: return false
            fresh = (fresh + page.songs).distinctBy { it.videoId }
            next = page.continuation
            pages++
            merged = merge(fresh, saved)
        }
        val list = merged ?: return true // Too many at once: the whole read finds them.
        val known = saved.mapTo(HashSet(saved.size * 2)) { it.videoId }
        val new = alive(fresh).filter { it.videoId !in known }
        save(profile, list)
        TrackLog.d("BitChord", "liked music: newest read on opening the app — $pages page(s), ${new.size} new: " + new.take(10).joinToString { "'${it.title}'" })
        if (new.isNotEmpty()) onNew?.invoke()
        return true
    }
    private const val MOST_NEW_PAGES = 10

    // ── BitChord Audio: un-likes that stay un-liked ──────────────────────
    // An un-like is remembered (for [UNLIKE_DAYS]); a song un-liked is kept out of
    // Liked Music wherever the list comes from — YouTube's pages, the saved list,
    // the song-version swap — and if YouTube still lists it, it is un-liked there again.

    private var unliked: android.content.SharedPreferences? = null

    /**
     * BitChord Audio: when each song was last liked again in the app (or by a later like in
     * BitChord Likes) — beside [unliked], so a backup merge can tell which of the two came
     * last ([mergeRemote]).
     */
    private var likedAt: android.content.SharedPreferences? = null

    /** BitChord Audio: told the songs of YouTube's whole list, each time it was read to its end. */
    @Volatile
    var onWalked: ((List<Song>) -> Unit)? = null

    /** Told when YouTube still lists songs un-liked here, so they are un-liked there again. */
    @Volatile
    var onStillLiked: ((List<Song>) -> Unit)? = null

    /**
     * BitChord Audio: un-liked here — kept for good (no catch-up window any more): only a like
     * in the app ([clearUnliked]) or a later like in BitChord Likes ([likedLaterAt]) brings the
     * song back. A window of 30 minutes let any copy YouTube still listed bring it back.
     */
    fun markUnliked(ids: Collection<String>) = markUnlikedAt(ids, System.currentTimeMillis())

    /** [markUnliked] at [at] (an un-like from another device, by its own time). */
    fun markUnlikedAt(ids: Collection<String>, at: Long) {
        if (ids.isEmpty()) return
        unliked?.edit()?.apply {
            ids.forEach { id -> if (unliked?.getLong(id, 0L) != FOR_GOOD) putLong(id, maxOf(at, unliked?.getLong(id, 0L) ?: 0L)) }
        }?.apply()
        com.music.bitchord.data.CloudBackup.soon(UNLIKED_PREFS)
        // BitChord Audio: out of every saved list at once. Left in, the saved list "listed" the
        // song again once the catch-up window passed, which cleared the un-like and brought
        // the song back to the page with an empty star.
        dropFromSaved(ids.toSet())
    }

    /**
     * BitChord Audio: songs the reviewer replaced by your file or took away («sustituir»,
     * «quitar»): un-liked for good. They never come back to the list from YouTube's pages,
     * and if YouTube still lists one it is un-liked there again (once a run). Only liking it
     * again in the app brings it back.
     */
    fun markReplaced(ids: Collection<String>) {
        if (ids.isEmpty()) return
        unliked?.edit()?.apply { ids.forEach { putLong(it, FOR_GOOD) } }?.apply()
        dropFromSaved(ids.toSet())
    }

    private const val FOR_GOOD = Long.MAX_VALUE

    /** Every un-like remembered now is kept for good (see [markReplaced]). */
    fun makeUnlikesLast() {
        val all = unliked?.all ?: return
        if (all.isEmpty()) return
        unliked?.edit()?.apply { all.keys.forEach { putLong(it, FOR_GOOD) } }?.apply()
        dropFromSaved(all.keys)
        TrackLog.d("BitChord", "liked music: ${all.size} un-likes kept for good")
    }
    fun replaced(id: String): Boolean = unliked?.getLong(id, 0L) == FOR_GOOD

    /**
     * BitChord Audio: when [id] was un-liked here (Long.MAX_VALUE for a «sustituir»/«quitar» of
     * the reviewer and for un-likes from before times were kept), or null when it isn't.
     */
    fun unlikedAt(id: String): Long? = LikeBook.unliked?.let { return it[id] } ?: unliked?.getLong(id, 0L)?.takeIf { it > 0L && unliked?.contains(id) == true }

    /**
     * BitChord Audio: a like made at [at] somewhere else (BitChord Likes, a reviewer's import
     * with its own date): brings [ids] back only where it is later than their un-like.
     * @return the ids it brought back.
     */
    fun likedLaterAt(ids: Collection<String>, at: Long, why: String): Set<String> {
        val back = ids.filterTo(HashSet()) { id -> unlikedAt(id)?.let { at > it } == true }
        if (back.isEmpty()) return back
        unliked?.edit()?.apply { back.forEach { remove(it) } }?.apply()
        likedAt?.edit()?.apply { back.forEach { putLong(it, at) } }?.apply()
        com.music.bitchord.data.CloudBackup.soon(UNLIKED_PREFS)
        com.music.bitchord.data.CloudBackup.soon(LIKED_AT_PREFS)
        TrackLog.d("BitChord", "liked music: ${back.joinToString()} liked again ($why), later than their un-like")
        return back
    }

    /** When [id] was last liked in the app, 0 when not known; and every un-like with its time (for [com.music.bitchord.data.library.LikeBook]). */
    fun likedTime(id: String): Long = likedAt?.getLong(id, 0L) ?: 0L
    fun unlikes(): Map<String, Long> = unliked?.all.orEmpty().mapNotNull { (k, v) -> (v as? Long)?.let { k to it } }.toMap()
    fun titleOf(id: String): String? = songOf(id)?.title

    /** BitChord Audio: the song [id] is in Liked Music, and all of them by id: worked out once per version of the list. */
    fun songOf(id: String): Song? = byId()[id]
    internal fun byId(): Map<String, Song> {
        val list = _likedSongs.value
        indexed?.takeIf { it.first === list }?.let { return it.second }
        return list.associateBy { it.videoId }.also { indexed = list to it }
    }
    @Volatile private var indexed: Pair<List<Song>, Map<String, Song>>? = null

    private val unlikedAgain = java.util.Collections.synchronizedSet(HashSet<String>())
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO + JobCost("LikedMusicCache"))

    /**
     * BitChord Audio: songs un-liked here that YouTube still lists: un-liked there again, once
     * per run each, 4 s apart. Before, only the reviewer's were; any other one YouTube still
     * listed after 30 minutes was taken as liked again elsewhere and came back.
     */
    private fun unlikeAgain(songs: List<Song>) {
        val todo = songs.map { it.videoId }.filter { LocalLikes.isYouTubeId(it) && unlikedAgain.add(it) }
        if (todo.isEmpty()) return
        val byId = songs.associateBy { it.videoId }
        scope.launch {
            for (id in todo) {
                if (YtMusicRepository.rate(id, com.music.bitchord.data.model.LikeStatus.INDIFFERENT).isSuccess) {
                    byId[id]?.let { com.music.bitchord.data.library.LikeHistory.add(com.music.bitchord.data.library.LikeHistory.Op.UNLIKE, it, com.music.bitchord.data.library.LikeHistory.From.UNLIKED_AGAIN) }
                }
                kotlinx.coroutines.delay(4_000)
            }
            TrackLog.d("BitChord", "liked music: ${todo.size} songs un-liked here that YouTube still listed, un-liked there again: ${todo.joinToString()}")
        }
    }

    /** BitChord Audio: [songs] liked elsewhere, on top until YouTube lists them itself. */
    fun add(songs: List<Song>) {
        if (songs.isEmpty() || _likedSongs.value.isEmpty()) return
        save(lastProfile, songs + _likedSongs.value)
    }

    internal fun dropFromSaved(ids: Set<String>) {
        if (ids.isEmpty()) return
        val cur = _likedSongs.value
        if (cur.any { it.videoId in ids }) {
            publish(cur.filterNot { it.videoId in ids })
        }
        scope.launch {
            val files = dir?.listFiles { f -> f.name.startsWith("liked_") && f.name.endsWith(".json") } ?: return@launch
            for (f in files) {
                val saved = runCatching { SongListStore.load(f) }.getOrNull() ?: continue
                val left = saved.songs.filterNot { it.videoId in ids }
                if (left.size == saved.songs.size) continue
                runCatching { SongListStore.save(f, left) }
            }
        }
    }

    /** A like in the app: the un-like is gone, and when it was liked is kept (see [likedAt]). */
    fun clearUnliked(id: String) {
        if (unliked?.contains(id) == true) {
            unliked?.edit()?.remove(id)?.apply()
            com.music.bitchord.data.CloudBackup.soon(UNLIKED_PREFS)
        }
        likedAt?.edit()?.putLong(id, System.currentTimeMillis())?.apply()
        com.music.bitchord.data.CloudBackup.soon(LIKED_AT_PREFS)
    }

    /** BitChord Audio: un-liked here and not liked again since — for good (see [markUnliked]). */
    fun isUnliked(id: String): Boolean = LikeBook.unliked?.containsKey(id) ?: (unliked?.contains(id) == true)

    /**
     * BitChord Audio: un-liked here at some point and not liked again since — kept until a
     * like in the app clears it, or a later like in BitChord Likes ([likedLaterAt]). What the
     * heart of a Liked Music queue song goes by: a list saved before the un-like still holds
     * the song, and showed it liked again.
     */
    fun wasUnliked(id: String): Boolean = isUnliked(id)

    /**
     * [songs] — a list YouTube itself just returned — without the ones un-liked here; those
     * still listed are reported and un-liked on YouTube again. YouTube listing one is no longer
     * taken as a like made elsewhere: that is what brought un-liked songs back.
     */
    fun alive(songs: List<Song>): List<Song> {
        if (LikeBook.unliked?.isEmpty() ?: unliked?.all.isNullOrEmpty()) return songs
        val (gone, kept) = songs.partition { isUnliked(it.videoId) }
        if (gone.isNotEmpty()) { onStillLiked?.invoke(gone); if (!LikeBook.leads) unlikeAgain(gone) }
        return kept
    }

    /** BitChord Audio: [songs] without any song un-liked here and not liked again since. */
    fun starred(songs: List<Song>): List<Song> {
        if (LikeBook.unliked?.isEmpty() ?: unliked?.all.isNullOrEmpty()) return songs
        return songs.filterNot { wasUnliked(it.videoId) }
    }

    private var placements: android.content.SharedPreferences? = null

    /**
     * BitChord Audio: a song liked in place of its music video — YouTube files
     * the new like at the top; here it stays where the video was, just before
     * the likes that followed the video ([place], see [LikePlaces]).
     */
    fun place(songId: String, place: String?) {
        placements?.edit()?.putString(songId, place ?: "")?.apply()
    }

    /** [songs] with each placed song moved back to where its video was. */
    fun placed(songs: List<Song>): List<Song> {
        val all = placements?.all?.takeIf { it.isNotEmpty() } ?: return songs
        // BitChord Audio: each placement names the likes that followed it ("a,b,c"): the first
        // still liked holds the place — an older one naming only one is kept as it was.
        val present = songs.mapTo(HashSet()) { it.videoId }
        val wanted = all.mapNotNull { (k, v) ->
            val place = v as? String
            (LikePlaces.holder(place, present - k) ?: LikePlaces.named(place).firstOrNull { it != k })?.let { k to it }
        }.toMap()
        if (wanted.isEmpty()) return songs
        val moving = songs.filter { it.videoId in wanted }
        if (moving.isEmpty()) return songs
        val out = songs.filterNot { it.videoId in wanted }.toMutableList()
        // Placed one after another, so a song placed before another placed song lands right.
        var pending = moving
        repeat(3) {
            val left = mutableListOf<Song>()
            for (song in pending) {
                val at = out.indexOfFirst { it.videoId == wanted[song.videoId] }
                if (at >= 0) out.add(at, song) else left += song
            }
            pending = left
            if (pending.isEmpty()) return out
        }
        // Whatever it followed is gone: the placement is forgotten (it was pinning the song to
        // the top for good) and the song keeps the place YouTube gives it.
        pending.forEach { placements?.edit()?.remove(it.videoId)?.apply() }
        val fresh = songs.map { it.videoId }
        val back = out.toMutableList()
        for (song in pending) {
            val i = fresh.indexOf(song.videoId).coerceAtMost(back.size)
            back.add(i, song)
        }
        return back
    }

    private fun file(profile: String?): File? {
        val base = dir ?: return null
        val key = (profile ?: "default").hashCode().toUInt().toString(16)
        return File(base, "liked_$key.json")
    }

    @Volatile private var cachedProfileKey: String? = null
    @Volatile private var cachedSavedAt: Long = 0L

    fun load(profile: String?): Saved? {
        val profileKey = profile ?: "default"
        val inMemory = _likedSongs.value
        if (inMemory.isNotEmpty() && cachedProfileKey == profileKey) {
            return Saved(inMemory, cachedSavedAt)
        }
        val f = file(profile) ?: return null
        val saved = SongListStore.load(f) ?: return null
        return Saved(starred(saved.songs.distinctBy { it.videoId }), saved.savedAt).takeIf { it.songs.isNotEmpty() }
            ?.also {
                // The first list read this run is the account's, until one is saved.
                if (lastProfile == null) lastProfile = profile
                if (profile == lastProfile || _likedIds.value.isEmpty()) {
                    cachedProfileKey = profileKey
                    cachedSavedAt = it.savedAt
                    publish(it.songs)
                }
            }
    }

    private val _likedIds = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())

    /**
     * Every song in the saved Liked Music — the whole list, not just the first
     * page the Library fetches — so a song liked long ago still shows its
     * heart when it plays.
     */
    val likedIds: kotlinx.coroutines.flow.StateFlow<Set<String>> = _likedIds

    private fun publish(songs: List<Song>) {
        val nextIds = songs.mapTo(HashSet(songs.size * 2)) { it.videoId }
        if (_likedIds.value != nextIds) _likedIds.value = nextIds
        if (_likedSongs.value != songs) _likedSongs.value = songs
    }

    private val _likedSongs = kotlinx.coroutines.flow.MutableStateFlow<List<Song>>(emptyList())

    /** BitChord Audio: the saved Liked Music itself (albums included), for [AlbumAppearances]. */
    val likedSongs: kotlinx.coroutines.flow.StateFlow<List<Song>> = _likedSongs

    /** The profile Liked Music was last saved for — whose list an export takes. */
    @Volatile
    var lastProfile: String? = null
        private set

    fun save(profile: String?, songs0: List<Song>) {
        // BitChord Audio: one row per liked song, whatever the pages said.
        // BitChord Audio: YouTube's list only — songs liked just here (a file of yours YouTube
        // hasn't) are drawn in on the page, never saved into it: saved, the next merge with
        // YouTube's page dropped them, and they came and went.
        val localOnly = runCatching {
            LocalLikes.liked.value.keys.filterTo(HashSet()) { !LocalLikes.isYouTubeId(it) }
        }.getOrDefault(emptySet<String>())
        val songs = placed(starred(songs0.distinctBy { it.videoId }.filterNot { it.videoId in localOnly }))
        if (songs.isEmpty()) return
        lastProfile = profile
        cachedProfileKey = profile ?: "default"
        cachedSavedAt = System.currentTimeMillis()
        publish(songs)
        val f = file(profile) ?: return
        SongListStore.save(f, songs)
    }

    /** Takes [videoId] out of the saved list — an un-like made inside the app. */
    fun remove(profile: String?, videoId: String) {
        val profileKey = profile ?: "default"
        val current = _likedSongs.value
        if (current.isNotEmpty() && cachedProfileKey == profileKey) {
            val left = current.filterNot { it.videoId == videoId }
            if (left.size != current.size) {
                cachedSavedAt = System.currentTimeMillis()
                publish(left)
                val f = file(profile) ?: return
                scope.launch { runCatching { SongListStore.save(f, left) } }
            }
            return
        }
        scope.launch {
            val saved = load(profile) ?: return@launch
            val left = saved.songs.filterNot { it.videoId == videoId }
            if (left.size != saved.songs.size) save(profile, left)
        }
    }

    /**
     * The fresh first page in front of the saved songs that come after it, or
     * null when the two don't overlap — more was liked since last time than one
     * page holds, and the whole list has to be walked instead.
     *
     * The anchor is the last song of the fresh page that the saved list also
     * has: everything the saved list holds up to it is replaced by the fresh
     * page (which takes care of songs un-liked near the top), and everything
     * after it is kept as it was.
     */
    fun merge(fresh0: List<Song>, saved: List<Song>): List<Song>? {
        val fresh = alive(fresh0)
        if (fresh.isEmpty()) { LikeBook.youtubeListed(fresh0, whole = false); return null }
        val savedIndex = HashMap<String, Int>(saved.size * 2)
        saved.forEachIndexed { i, s -> savedIndex.putIfAbsent(s.videoId, i) }
        // A song re-liked since sits on the fresh page but deep in the saved list; anchoring on
        // it would drop everything above it. Only an anchor near the top is believed.
        val reach = fresh.size + 50
        val anchor = fresh.asReversed().firstNotNullOfOrNull { savedIndex[it.videoId]?.takeIf { i -> i < reach } }
        val inFresh = fresh.mapTo(HashSet()) { it.videoId }
        // BitChord Audio: saved above that song and not on the page: un-liked on YouTube, unless
        // it hasn't listed them yet, which the book knows. Seen now, not on the nightly read.
        LikeBook.youtubeListed(fresh0, whole = false, missing = if (anchor == null) emptySet() else goneFrom(saved.take(anchor), inFresh))
        if (anchor == null) return null
        val merged = (fresh + starred(saved.drop(anchor + 1)).filterNot { it.videoId in inFresh }).distinctBy { it.videoId }
        return placed(withHeld(merged, saved.take(anchor + 1)))
    }

    /** [above]'s songs that aren't in [fresh]; one placed by hand says nothing, its row isn't where YouTube has it. */
    private fun goneFrom(above: List<Song>, fresh: Set<String>): Set<String> {
        val byHand = placements?.all.orEmpty()
        return above.mapNotNullTo(LinkedHashSet()) { s -> s.videoId.takeIf { it !in fresh && it !in byHand } }
    }

    /**
     * BitChord Audio: YouTube's newest likes read again and merged into the saved list.
     * @return what YouTube lists, or null when it didn't answer.
     */
    suspend fun refreshNewest(profile: String? = lastProfile): List<Song>? {
        val fresh = YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC).getOrNull()?.songs ?: return null
        merge(fresh, load(profile)?.songs.orEmpty())?.let { save(profile, it) }
        return fresh
    }

    /**
     * BitChord Audio: [list] — what YouTube gives — with the songs of [saved] it doesn't, while
     * BitChord's own list has them as liked: some YouTube takes the like of and never lists, or
     * lists much later. Each stays in front of the song it was in front of.
     */
    private fun withHeld(list: List<Song>, saved: List<Song>): List<Song> = if (LikeBook.leads) held(list, saved) { LikeBook.holds(it) } else list

    internal fun held(list: List<Song>, saved: List<Song>, liked: (String) -> Boolean): List<Song> {
        val there = list.mapTo(HashSet(list.size * 2)) { it.videoId }
        val before = HashMap<String?, ArrayList<Song>>()
        var next: String? = null
        for (s in saved.asReversed()) {
            if (s.videoId in there) next = s.videoId
            else if (liked(s.videoId)) before.getOrPut(next) { ArrayList() }.add(0, s)
        }
        if (before.isEmpty()) return list
        val out = ArrayList<Song>(list.size + before.size)
        for (s in list) {
            before.remove(s.videoId)?.let(out::addAll)
            out += s
        }
        before.values.forEach(out::addAll) // At the very end of the saved list.
        return out.distinctBy { it.videoId }
    }
}
