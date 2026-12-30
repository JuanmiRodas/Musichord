package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.NightShift
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.RecordingIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: the one list of likes ([LikeLedger]), fed by everything that likes or un-likes:
 * a tap, another device, the reviewer's import, YouTube Music.
 *
 * It leads: what it says goes to the rest, never the other way round.
 * - The lists the app shows ([LikedMusicCache], [LocalLikes]) are put right from it ([settle]).
 * - YouTube Music is told what it lacks, and told again until it takes it ([tellYouTube]).
 * - The sync server keeps all of it, an entry per song (document "likes").
 * - Each change made here goes to the Mac as before ([BitChordLikes]: pCloud and the server).
 *
 * The likes there were are copied once ([begin]); their stores stay where they were and go on
 * being written, so [LEADS] false is the way back.
 */
object LikeBook {
    private const val TAG = "BitChord"
    private const val FILE = "like_book_2.jsonl"
    private const val PREFS = "bitchord_like_book"
    private const val PROFILE = "profile"
    private const val COUNT = "liked"
    private const val DOC = "likes"
    private const val PHONE = "phone"
    private const val LEADS = true
    private const val YOUTUBE = "youtube"
    private const val IMPORT = "import"

    // One at a time and in order: what is done here is written as it was done.
    private val line = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + line + com.music.bitchord.data.JobCost("LikeBook"))
    private val outside = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("LikeBook"))
    @Volatile private var book: LikeLedger? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null

    /** Whether the app goes by this list: once the likes are in it, and for the YouTube profile they are of. */
    val leads: Boolean get() = LEADS && book != null && unlikedIds != null && mine()

    /** Whether the sync server has it. */
    val onServer: Boolean get() = CloudDocs.active(DOC)

    /** Every id un-liked here (or kept off YouTube) and since when; null while it doesn't lead. */
    val unliked: Map<String, Long>? get() = if (leads) unlikedIds else null
    @Volatile private var unlikedIds: Map<String, Long>? = null

    /**
     * Every copy that holds a like and since when, worked out at each change: what the stars and
     * lists read, without waiting for the book while it is being written.
     */
    @Volatile private var likedIds: Map<String, Long> = emptyMap()

    /** Goes up at each change of the book. */
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Whether [id] itself is liked, as the book has it; null when it doesn't know it or doesn't lead. */
    fun saysOf(id: String): Boolean? = when {
        !leads -> null
        id in likedIds -> true
        unlikedIds?.containsKey(id) == true -> false
        else -> null
    }

    /** When [id]'s like was made, 0 when not known; and since when likes are dated here (0: they aren't). */
    fun likedAt(id: String): Long = likedIds[id] ?: 0L
    @Volatile var since: Long = 0L
        private set

    /** Whether [id]'s like was given outside the app, on YouTube Music, after [since]; true while the list doesn't lead. */
    fun likedOutside(id: String, since: Long): Boolean = !leads || book?.likedThere(id, since, YOUTUBE) != false

    /** Whether [id] itself holds a like here, whatever YouTube lists. */
    fun holds(id: String): Boolean = id in likedIds

    /** BitChord Audio: your files (not YouTube songs) that hold the like of [id]'s recording. */
    fun likedFilesWith(id: String): Set<String> =
        book?.entryOf(id)?.takeIf { it.liked }?.on?.filterTo(HashSet()) { !LocalLikes.isYouTubeId(it) && it !in (book?.entryOf(id)?.off ?: emptySet()) }.orEmpty()

    private fun mine(): Boolean {
        val now = LikedMusicCache.lastProfile ?: return true // Not read yet.
        return now == (prefs?.getString(PROFILE, null) ?: return true)
    }

    fun init(context: Context) {
        val file = File(context.filesDir, FILE)
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        File(context.filesDir, "like_book.jsonl").delete() // The first version's, which only watched.
        good = File(context.filesDir, "like_book_good.jsonl")
        fun open() = LikeLedger(file, ::separate, ::sameSong, ::kin)
        YtMusicRepository.onRated = { id, status -> later(settle = false) { it.youtubeTold(id, status == LikeStatus.LIKE) } }
        reading = scope.launch {
            if (!file.isFile) return@launch
            // As it was (both lists: what you like here and what YouTube listed) before entries are put apart ([putApart]).
            val copy = File(context.filesDir, "like_book_before_apart.jsonl")
            if (!copy.exists()) runCatching { file.copyTo(copy) }
            runCatching { open() }.onSuccess {
                runCatching { mend(it, file) }.onFailure { e -> TrackLog.w(TAG, "like book: its copy: ${e.message}") }
                started(it)
                if (it.unreadable > 0) TrackLog.w(TAG, "like book: ${it.unreadable} line(s) cut short left out")
            }.onFailure { TrackLog.w(TAG, "like book: not read: ${it.message}") }
        }
        outside.launch {
            // The library's links and the likes read from disk, and the start left in peace.
            delay(60_000)
            LikedMusicCache.likedSongs.first { it.isNotEmpty() }
            withContext(line) {
                if (book == null && !file.isFile) runCatching {
                    val b = open()
                    begin(b)
                    // Without it on disk it isn't used: tried again on the next start.
                    if (file.isFile) started(b)
                }.onFailure { TrackLog.w(TAG, "like book: the likes not copied: ${it.message}") }
            }
            val b = book ?: return@launch
            // Now, and each time the Mac's links change.
            outside.launch {
                LibraryLinks.version.collect {
                    withContext(line) { runCatching { putApart(b); ownIds(b) }.onFailure { e -> TrackLog.w(TAG, "like book: ${e.message}") } }
                }
            }
            CloudDocs.register(DOC, object : CloudDocs.Store {
                override val dated get() = true
                override fun snapshot() = b.document()
                override fun apply(changes: Map<String, String?>) {
                    b.takeDocument(changes.values.filterNotNull())
                    after(b)
                }
            })
            // What YouTube has, read once in full now: until then it isn't known what it lacks.
            while (b.walkedAt == 0L) {
                val read = mine() && AppSettings.meteredConnection.value == false &&
                    runCatching { LikedMusicCache.walk { delay(3_000); true } }.getOrDefault(false)
                delay(20_000)
                // Read whole and still not believed: too much was missing. Not asked again at once.
                if (b.walkedAt == 0L) delay(if (read) 12 * 60 * 60_000L else 30 * 60_000L)
            }
        }
        // Connected again: what YouTube wasn't told.
        outside.launch { AppSettings.meteredConnection.collect { if (it != null) tellSoon(10_000) } }
        outside.launch {
            delay(180_000)
            while (true) {
                LikedMusicCache.walkAtNight("a copy of your likes")
                NightShift.work("likes compared", quiet = true) {
                    book?.let { b -> withContext(line) { runCatching { compare(b) } } }
                    tellYouTube(all = true)
                }
                delay(60 * 60_000L)
            }
        }
    }

    /**
     * Entries that hold two recordings, by what the Mac's links say now: made one by an id that was
     * on the wrong one of them, and put right since. Each gets its own again, with its like. Two
     * records of one song (its other releases) stay together: only what shares no star is put apart.
     */
    private fun putApart(b: LikeLedger) {
        val apart = ArrayList<String>()
        for (e in b.all()) {
            if (e.ids.size < 2) continue
            val recs = e.ids.mapNotNull { id -> LibraryLinks.recFor(id)?.let { it to id } }.groupBy({ it.first.id }, { it })
            if (recs.size < 2) continue
            // What YouTube lists, else what holds the like, is what the entry is.
            fun weight(ids: List<Pair<LibraryLinks.Rec, String>>) = ids.maxOf { (_, id) -> if (id in e.seen) 3 else if (id in e.on) 2 else 1 }
            val main = recs.values.maxBy(::weight)
            val rec = main.first().first
            for (others in recs.values) {
                if (others === main) continue
                val other = others.first().first
                val song = LibraryLinks.songFor("id:" + other.id) ?: continue
                if (!RecordingIdentity.conflicts(rec.title, rec.artist, rec.album, rec.seconds, song, loneAlbum = false, folder = LibraryLinks.folderOf(rec))) continue
                b.split(main.first().second, others.mapTo(HashSet()) { it.second }, infoOf(song), infoOf(LibraryLinks.songFor("id:" + rec.id)))
                apart += "'${rec.title}' / '${other.title}'"
            }
        }
        if (apart.isEmpty()) return
        TrackLog.d(TAG, "like book: ${apart.size} pairs of recordings that were one entry put apart: " + apart.take(SHOWN).joinToString())
        after(b)
    }

    @Volatile private var good: File? = null
    @Volatile private var reading: Job? = null

    /** Waits until the book is read, when there is one: whoever goes by [leads] at the start. */
    suspend fun read() { reading?.join() }

    /**
     * As many likes as when it was last written? If the file lost some (a damaged disk), they come
     * back from its copy of the day before, each by its date: nothing un-liked since returns.
     */
    private fun mend(b: LikeLedger, file: File) {
        val copy = good ?: return
        val had = prefs?.getInt(COUNT, -1) ?: -1
        val before = b.all().count { it.liked }
        if ((before < had || b.unreadable > 1) && copy.isFile) {
            b.takeDocument(LikeLedger(copy).document().values)
            TrackLog.w(TAG, "like book: $before songs liked of the $had there were; ${b.all().count { it.liked }} with its copy")
        }
        val all = b.all()
        val liked = all.count { it.liked }
        TrackLog.d(TAG, "like book: $liked songs liked, ${all.size - liked} not; $had liked when last written")
        if (liked >= had && System.currentTimeMillis() - copy.lastModified() > DAY_MS) {
            val tmp = File(copy.parentFile, copy.name + ".tmp")
            file.copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(copy)) tmp.delete()
        }
    }

    /**
     * Each like under its recording's own id in the library ([LikeLedger.called]), and a like of a
     * file that is gone (renamed, and its old address told nowhere) on the file that recording has
     * now. Only when names and length agree, and never when the file is still in the library.
     */
    private fun ownIds(b: LikeLedger) {
        var named = 0
        val moved = ArrayList<String>()
        for (e in b.all()) {
            if (!LibraryLinks.isReference(e.key)) {
                val sure = (e.on + e.ids).firstOrNull { LibraryLinks.membersOf(it, songOf(it, e.info)).isNotEmpty() } ?: continue
                val ref = LibraryLinks.referenceOf(sure) ?: continue
                if (LibraryLinks.isReference(ref) && b.called(e.ids.first(), ref)) named++
                continue
            }
            if (!e.liked || e.on.isEmpty() || e.on.any(LocalLikes::isYouTubeId)) continue
            if (e.on.any { LibraryLinks.recFor(it) != null || com.music.bitchord.data.webdav.WebDavRepository.song(it) != null }) continue
            val from = e.on.firstOrNull(com.music.bitchord.data.webdav.WebDavConfig::isWebDavId) ?: continue
            val rec = LibraryLinks.recFor("id:" + e.key) ?: continue
            val now = LibraryLinks.songFor("id:" + e.key) ?: continue
            if (com.music.bitchord.data.webdav.WebDavRepository.song(now.videoId) == null || b.entryOf(now.videoId)?.let { it.key != e.key } == true) continue
            if (e.info.title.isBlank() || RecordingIdentity.conflicts(rec.title, rec.artist, rec.album, rec.seconds, songOf(from, e.info), loneAlbum = false, folder = LibraryLinks.folderOf(rec))) continue
            if (!LocalLikes.moveLike(from, now, "the file its recording has now")) b.move(from, now.videoId, infoOf(now))
            moved += "'${e.info.title}'"
        }
        if (named + moved.size == 0) return
        TrackLog.d(TAG, "like book: $named likes under their recording's own id, ${moved.size} on its renamed file" + moved.take(SHOWN).joinToString(prefix = ": "))
        after(b)
    }

    private fun started(b: LikeLedger) {
        book = b
        after(b)
    }

    private fun later(settle: Boolean = true, block: (LikeLedger) -> Unit): Job? {
        if (!mine()) return null
        return scope.launch {
            val b = book ?: return@launch
            runCatching { block(b); if (settle) after(b) }.onFailure { TrackLog.w(TAG, "like book: ${it.message}") }
        }
    }

    // ── What follows a change ──────────────────────────────────────────────

    private var settling: Job? = null
    private var telling: Job? = null

    /** The app's lists, YouTube and the server follow; several changes together. */
    @Synchronized
    private fun after(b: LikeLedger) {
        val gone = HashMap<String, Long>()
        val held = HashMap<String, Long>()
        since = b.all().maxOfOrNull { if (it.by == LikeLedger.BEFORE) it.at else 0L } ?: 0L
        for (e in b.all()) if (!e.liked) e.ids.forEach { gone[it] = e.at } else {
            e.off.forEach { gone[it] = Long.MAX_VALUE }
            for (id in e.on) if (id !in e.off) held[id] = e.at
        }
        val same = held == likedIds && gone == unlikedIds
        likedIds = held
        unlikedIds = gone
        prefs?.edit()?.putInt(COUNT, b.all().count { it.liked })?.apply()
        if (!same) version.value++
        if (!LEADS) return
        settling?.cancel()
        settling = scope.launch {
            delay(1_500)
            if (leads) runCatching { settle(b) }.onFailure { TrackLog.w(TAG, "like book: not settled: ${it.message}") }
        }
        CloudDocs.changed(DOC)
        tellSoon(15_000)
    }

    @Synchronized
    private fun tellSoon(ms: Long) {
        telling?.cancel()
        telling = outside.launch { delay(ms); tellYouTube(all = false) }
    }

    /** The lists the app shows, as the book has them. */
    private fun settle(b: LikeLedger) {
        val listed = LikedMusicCache.likedSongs.value.associateBy { it.videoId }
        if (listed.isEmpty()) return // Not read yet, or signed out.
        val local = LocalLikes.liked.value
        val add = ArrayList<Song>()
        val drop = HashSet<String>()
        val take = HashSet<String>()
        var here = 0
        for (id in listed.keys + local.keys) if (b.entryOf(id) == null) {
            // Liked some way that didn't say so: kept, never lost.
            val s = listed[id] ?: local.getValue(id)
            b.change(true, maxOf(LikedMusicCache.likedTime(id), LocalLikes.likedTime(id)), "app", idsOf(id, s), infoOf(s))
        }
        for (e in b.all()) {
            val l = e.ids.filter(listed::containsKey)
            val m = e.ids.filter(local::containsKey)
            if (!e.liked) { drop += l; take += m; continue }
            drop += l.filter { it in e.off }
            val stays = l.filter { it !in e.off }
            when {
                stays.isNotEmpty() -> m.forEach { id ->
                    // One row for the song: YouTube's, which your file plays for.
                    LocalLikes.link(local.getValue(id), listed.getValue(stays.first()))
                    take += id
                }
                m.size > 1 -> take += m.sortedByDescending { LocalLikes.rank(local.getValue(it)) }.drop(1)
                m.isEmpty() -> {
                    val id = e.on.lastOrNull { LocalLikes.isYouTubeId(it) && it !in e.off }
                        ?: e.on.firstOrNull { !LibraryLinks.isReference(it) } ?: continue
                    val song = LocalLikes.songFor(id) ?: songOf(id, e.info)
                    if (song.title.isBlank()) continue
                    if (LocalLikes.isYouTubeId(id)) add += song else { LocalLikes.put(song, e.at); here++ }
                    if (id in LikeState.overrides.value) LikeState.set(id, LikeStatus.LIKE)
                }
            }
        }
        val unliked = (drop + take).count { !b.isLiked(it) }
        if (unliked > MOST_TAKEN) {
            TrackLog.w(TAG, "like book: $unliked songs to take out of your likes at once; left as they are")
            return
        }
        for (id in drop + take) if (b.isLiked(id).not() && LikeState.overrides.value[id] == LikeStatus.LIKE) LikeState.set(id, LikeStatus.INDIFFERENT)
        LocalLikes.take(take)
        LikedMusicCache.dropFromSaved(drop)
        LikedMusicCache.add(add)
        if (add.size + here + drop.size + take.size > 0) TrackLog.d(
            TAG,
            "like book: lists put right — ${add.size} added to Liked Music, $here of your files; ${drop.size} and ${take.size} taken out" +
                (add.map { it.title } + (drop + take).mapNotNull { (listed[it] ?: local[it])?.title }).take(SHOWN).joinToString(prefix = ": ") { "'$it'" },
        )
    }

    private const val MOST_TAKEN = 150

    private val tellLock = Mutex()
    /**
     * Songs left alone for a day: those YouTube refused, and those it was told of once already
     * (its list goes on showing some it took the un-like of, and it was told over and over).
     */
    private val leftAlone = java.util.concurrent.ConcurrentHashMap<Pair<String, Boolean>, Long>()

    /**
     * YouTube Music told what it lacks. What you just did goes at once; many together (the
     * likes that were only here, the first time) wait for the night and Wi-Fi ([all]).
     */
    private suspend fun tellYouTube(all: Boolean) = tellLock.withLock {
        val b = book ?: return@withLock
        if (!leads || AppSettings.meteredConnection.value == null) return@withLock
        val now = System.currentTimeMillis()
        val waiting = b.forYouTube(LocalLikes::isYouTubeId).filter { (id, like) -> now - (leftAlone[id to like] ?: 0L) > DAY_MS }
        // Un-likes in bulk from the copy of the old likes would be a mistake of it, not yours.
        val old = waiting.filter { (id, like) -> !like && b.entryOf(id)?.by == LikeLedger.BEFORE }
        if (old.size > LikeLedger.MOST_AT_ONCE) TrackLog.w(TAG, "like book: ${old.size} old un-likes YouTube still lists; not touched")
        val due = if (old.size > LikeLedger.MOST_AT_ONCE) waiting - old.keys else waiting
        if (due.isEmpty()) return@withLock
        // The newest first; at once only what was just done, however many older ones wait.
        val byDate = due.entries.sortedByDescending { b.entryOf(it.key)?.at ?: 0L }
        val todo = if (all || due.size <= AT_ONCE) byDate else byDate.filter { now - (b.entryOf(it.key)?.at ?: 0L) < DAY_MS }.take(AT_ONCE)
        if (todo.size < due.size) TrackLog.d(TAG, "like book: ${due.size - todo.size} songs to tell YouTube Music about, tonight")
        if (todo.isEmpty()) return@withLock
        var likes = 0; var unlikes = 0; var inARow = 0
        val failed = ArrayList<String>()
        for ((id, like) in todo) {
            if (all && (AppSettings.meteredConnection.value != false || !NightShift.breathe())) break
            // Changed its mind meanwhile.
            if (b.isLiked(id) != like && id !in b.entryOf(id)?.off.orEmpty()) continue
            // An id only the links give, never tapped nor listed: asked what it is before liking it.
            if (like) b.entryOf(id)?.takeIf { id !in it.on }?.let { e ->
                if (LocalLikes.sameOnYouTube(songOf(e.on.firstOrNull() ?: id, e.info), id) == null) { leftAlone[id to true] = now; continue }
            }
            val told = YtMusicRepository.rate(id, if (like) LikeStatus.LIKE else LikeStatus.INDIFFERENT)
            if (told.isSuccess) {
                b.youtubeTold(id, like)
                leftAlone[id to like] = now
                leftAlone.remove(id to !like)
                if (like) likes++ else unlikes++
                inARow = 0
            } else {
                // A song it won't take says nothing of the next; YouTube not answering does.
                if (NOT_A_SONG.containsMatchIn(told.exceptionOrNull()?.message.orEmpty())) leftAlone[id to like] = now
                else if (++inARow >= 3) { failed += id; break }
                failed += id
                delay(2_000)
                if (AppSettings.meteredConnection.value == null) break
            }
            delay(YT_PAUSE_MS)
        }
        TrackLog.d(TAG, "like book: YouTube Music told of $likes likes and $unlikes un-likes" + if (failed.isNotEmpty()) "; ${failed.size} not taken, tried again later" else "")
        if (failed.isNotEmpty() && !all) tellSoon(30 * 60_000L)
    }

    private const val AT_ONCE = 10
    private const val YT_PAUSE_MS = 4_000L
    private const val DAY_MS = 24 * 60 * 60_000L
    private val NOT_A_SONG = Regex("invalid: 40[04]")

    /** A change made here, told to the Mac. */
    private fun share(e: LikeLedger.Entry?, id: String, song: Song?) {
        if (e == null || !leads) return
        BitChordLikes.record(song?.takeIf { it.title.isNotBlank() } ?: songOf(id, e.info), e.liked)
    }

    // ── What happens to a like ─────────────────────────────────────────────

    /** Liked or un-liked by you on this phone — whether or not YouTube can be told now. */
    fun tap(id: String, song: Song?, like: Boolean) {
        val at = System.currentTimeMillis()
        // Into your library in pCloud too, once it is downloaded.
        if (like) StarredToLibrary.starred(id, song) else StarredToLibrary.unstarred(id)
        leftAlone.remove(id to like)
        later { b ->
            val was = b.isLiked(id)
            val e = b.change(like, at, PHONE, idsOf(id, song), infoOf(song), LibraryLinks.referenceOf(id))
            if (was != like) share(e, id, song)
        }
    }

    /** Only this copy un-liked: a duplicate cleaned. */
    fun dropCopy(id: String) {
        val at = System.currentTimeMillis()
        later { b -> share(b.drop(id, at, PHONE), id, null) }
    }

    /** The like of [from] is held by [to] now; [refused]: [from] must not stay liked on YouTube. */
    fun move(from: String, to: Song, refused: Boolean = false) = later { it.move(from, to.videoId, infoOf(to), refused) }

    /** [id] was replaced by another version and is put back: it may be liked again. */
    suspend fun allow(id: String) = withContext(line) { book?.let { it.allow(id); after(it) } }

    /** [a] and [b] are the same recording. */
    fun link(a: String, b: String) = later { it.link(a, b) }

    /** A like of the reviewer's import, dated [at] (0: not dated — it never undoes an un-like). */
    fun imported(song: Song, at: Long) = later { b ->
        val was = b.isLiked(song.videoId)
        val e = b.change(true, at, IMPORT, idsOf(song.videoId, song), infoOf(song), LibraryLinks.referenceOf(song.videoId))
        // As before: only what lives on the phone; the Mac likes the others on YouTube itself.
        if (!was && !LocalLikes.isYouTubeId(song.videoId)) share(e, song.videoId, song)
    }

    /** The reviewer took [song] away, or put your file in its place: that version only. */
    fun importedAway(song: Song) {
        val at = System.currentTimeMillis()
        later { it.drop(song.videoId, at, IMPORT, infoOf(song)) }
    }

    /** A change made on another device (see [BitChordLikes.applyOther]). */
    fun other(o: JSONObject, at: Long, source: String) {
        // Only YouTube's list as the Mac read it: this phone reads it itself.
        if (o.optString("via") == "ytm") return
        val like = when (o.optString("op")) { "like" -> true; "unlike" -> false; else -> return }
        val ids = LinkedHashSet<String>()
        o.optString("y").takeIf { it.length == 11 }?.let(ids::add)
        val path = o.optString("f")
        val info = LikeLedger.Info(o.optString("t"), o.optString("a"), o.optString("l").takeIf { it.isNotBlank() })
        val named = o.optJSONArray("ids")?.let { a -> (0 until a.length()).map { i -> a.optString(i) } }.orEmpty()
        later { b ->
            if (path.isNotBlank()) LibraryLinks.fileIdOf(path)?.let(ids::add)
            ids += named.filter { it.isNotBlank() && !LibraryLinks.isReference(it) }
            ids.firstOrNull()?.let { main ->
                val was = b.isLiked(main)
                val e = b.change(like, at, source.removeSuffix(".jsonl"), ids + idsOf(main, null), info, LibraryLinks.referenceOf(main))
                if (e != null && was != like) LikeHistory.add(
                    if (like) LikeHistory.Op.LIKE else LikeHistory.Op.UNLIKE, e.info.title, e.info.artist, LikeHistory.From.of(o.optString("via"), source),
                )
            }
        }
    }

    /** Songs missing from YouTube's first page once: un-liked there when it says so again a minute later. */
    private val doubted = HashMap<String, Long>()

    /**
     * What YouTube Music lists as liked, just read; [whole]: all of it, asked for at [since];
     * [missing]: the songs its first page should have and hasn't ([LikedMusicCache.merge]).
     */
    fun youtubeListed(songs: List<Song>, whole: Boolean, since: Long = System.currentTimeMillis(), missing: Set<String> = emptySet()): Job? = later { b ->
        val sure = if (whole) emptySet() else {
            // Only those it had listed: one it was just told of may take a while to show.
            val out = missing.filterTo(HashSet()) { id -> b.entryOf(id)?.let { it.liked && it.seen.isNotEmpty() } == true }
            doubted.keys.retainAll(out)
            val fresh = out.filter { doubted.putIfAbsent(it, since) == null }
            if (fresh.isNotEmpty() && out.size <= LikeLedger.MOST_ON_A_PAGE) outside.launch { delay(ASK_AGAIN_MS); LikedMusicCache.refreshNewest() }
            out.filterTo(HashSet()) { since - doubted.getValue(it) >= ASK_AGAIN_MS - 5_000 }
        }
        val r = b.youtubeListed(songs.filter { LocalLikes.isYouTubeId(it.videoId) }.map { it.videoId to infoOf(it) }, whole, since, YOUTUBE, sure)
        r.unlikes.forEach { LikeHistory.add(LikeHistory.Op.UNLIKE, it.info.title, it.info.artist, LikeHistory.From.YOUTUBE) }
        if (r.likes.isNotEmpty()) TrackLog.d(TAG, "like book: ${r.likes.size} liked on YouTube Music: ${named(r.likes)}")
        if (r.unlikes.isNotEmpty()) TrackLog.d(TAG, "like book: ${r.unlikes.size} no longer liked on YouTube Music: ${named(r.unlikes)}")
        if (r.held.isNotEmpty()) TrackLog.w(TAG, "like book: ${r.held.size} missing from YouTube Music's list at once; none taken as un-liked")
    }

    // ── The likes there were ───────────────────────────────────────────────

    private fun begin(b: LikeLedger) {
        val start = System.currentTimeMillis()
        LikedMusicCache.lastProfile?.let { prefs?.edit()?.putString(PROFILE, it)?.apply() }
        val local = LocalLikes.liked.value
        val songs = (LikedMusicCache.starred(LikedMusicCache.likedSongs.value) + local.values).distinctBy { it.videoId }
        val liked = songs.map { s ->
            val at = if (s.videoId in local) LocalLikes.likedTime(s.videoId) else LikedMusicCache.likedTime(s.videoId)
            LikeLedger.Seed(idsOf(s.videoId, s), at, infoOf(s), LibraryLinks.referenceOf(s.videoId), listed = s.videoId !in local)
        }
        val here = songs.mapTo(HashSet()) { it.videoId }
        val unliked = (LikedMusicCache.unlikes().toList() + LocalLikes.unlikes().toList())
            .filter { it.first !in here }
            .groupBy({ it.first }, { it.second })
            // "For good" has no date: as of now, so only a like from now on undoes it.
            .map { (id, times) -> LikeLedger.Seed(idsOf(id, LocalLikes.seenSong(id)), minOf(times.max(), start), LikeLedger.Info(), LibraryLinks.referenceOf(id)) }
        b.begin(liked, unliked)
        val all = b.all()
        TrackLog.d(
            TAG,
            "like book: begun with ${songs.size} likes (${local.size} only here) and ${unliked.size} un-likes: " +
                "${all.count { it.liked }} songs liked, ${all.count { !it.liked }} not, in ${System.currentTimeMillis() - start} ms",
        )
        compare(b)
    }

    // ── Compared with what the app goes by ─────────────────────────────────

    private fun compare(b: LikeLedger) {
        val app = LinkedHashSet<String>()
        LikedMusicCache.likedSongs.value.mapTo(app) { it.videoId }
        app += LocalLikes.liked.value.keys
        if (app.isEmpty()) return
        val all = b.all()
        val onlyApp = app.filter { !b.isLiked(it) }
        val onlyBook = all.filter { e -> e.liked && e.ids.none(app::contains) }
        val twice = all.filter { e -> e.liked && e.ids.count(app::contains) > 1 }
        val waiting = b.forYouTube(LocalLikes::isYouTubeId)
        TrackLog.d(
            TAG,
            "like book: compared — ${app.size} likes in the app, ${all.count { it.liked }} songs in the book; " +
                "${onlyApp.size} only in the app, ${onlyBook.size} only in the book, ${twice.size} liked in several copies; " +
                "YouTube to be told: ${waiting.count { it.value }} likes, ${waiting.count { !it.value }} un-likes",
        )
        if (onlyApp.isNotEmpty()) TrackLog.d(TAG, "like book: only in the app: " + onlyApp.take(SHOWN).joinToString { id ->
            val e = b.entryOf(id)
            "$id '${LikedMusicCache.titleOf(id) ?: LocalLikes.liked.value[id]?.title ?: "?"}' (${if (e == null) "not in the book" else "un-liked by ${e.by} at ${e.at}"})"
        })
        if (onlyBook.isNotEmpty()) TrackLog.d(TAG, "like book: only in the book: ${named(onlyBook)}")
        if (twice.isNotEmpty()) TrackLog.d(TAG, "like book: in several copies: ${named(twice)}")
    }

    private const val SHOWN = 15
    private const val ASK_AGAIN_MS = 60_000L
    private fun named(list: List<LikeLedger.Entry>) =
        list.take(SHOWN).joinToString { "${it.on.firstOrNull() ?: it.ids.first()} '${it.info.title}' (${it.by} at ${it.at})" }

    // ── Songs ──────────────────────────────────────────────────────────────

    /** [id] first, then every other id its recording is known by. */
    private fun idsOf(id: String, song: Song?): List<String> =
        (listOf(id) + runCatching { LibraryLinks.membersOf(id, song) }.getOrDefault(emptySet()).filterNot(LibraryLinks::isReference)).distinct()

    private fun infoOf(s: Song?): LikeLedger.Info = if (s == null) LikeLedger.Info() else LikeLedger.Info(
        s.title, s.artist, s.albumName?.takeIf { it.isNotBlank() },
        com.music.bitchord.data.sources.TrackMatcher.secondsOf(s.durationText),
        s.thumbnailUrl,
    )

    private fun songOf(id: String, i: LikeLedger.Info) = Song(
        videoId = id, title = i.title, artist = i.artist, thumbnailUrl = i.thumb, albumName = i.album,
        durationText = i.seconds?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" },
    )

    /** The ids the links give the recording YouTube lists as [id], when it is that recording by its name too. */
    private fun kin(id: String, i: LikeLedger.Info): Collection<String> =
        runCatching { LibraryLinks.membersOf(id, songOf(id, i)) }.getOrDefault(emptySet()).filter { it != id && !LibraryLinks.isReference(it) }

    private fun separate(a: LikeLedger.Entry, b: LikeLedger.Entry): Boolean {
        if (a.ids.any { x -> b.ids.any { NotSame.blocked(x, it) } }) return true
        if (a.info.title.isBlank() || b.info.title.isBlank()) return false
        if (RecordingIdentity.otherNumber(a.info.title, b.info.title)) return true
        val albums = a.info.album != null && b.info.album != null
        return OwnFileMatcher.kindsOf(a.info.title, a.info.album.takeIf { albums }) != OwnFileMatcher.kindsOf(b.info.title, b.info.album.takeIf { albums })
    }

    /** Both lengths known and alike first: comparing names in every script is the slow part. */
    private fun sameSong(e: LikeLedger.Entry, i: LikeLedger.Info): Boolean {
        val x = e.info.seconds ?: return false
        val y = i.seconds ?: return false
        if (kotlin.math.abs(x - y) > 3 || e.info.title.isBlank() || i.title.isBlank()) return false
        return LocalLikes.sameSong(songOf("a", e.info), songOf("b", i))
    }
}
