package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.NightShift
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.OwnFileMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: the one list of likes ([LikeLedger]) kept up to date with everything that
 * likes or un-likes here: a tap, another device, the reviewer's import, YouTube Music.
 *
 * FOR NOW IT ONLY WATCHES. Nothing in the app reads it: the likes shown, and what YouTube,
 * pCloud and the server are told, come from where they always did ([LikedMusicCache],
 * [LocalLikes], [BitChordLikes]). Each night the two are compared and the differences named in
 * the log ("like book: …"); once they agree it takes over. The likes there were are copied into
 * it once ([begin]); none of the earlier data is touched.
 */
object LikeBook {
    private const val TAG = "BitChord"
    private const val FILE = "like_book.jsonl"
    private const val PHONE = "phone"

    // One at a time and in order: what is done here is written as it was done.
    private val line = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + line)
    @Volatile private var book: LikeLedger? = null

    fun init(context: Context) {
        val file = File(context.filesDir, FILE)
        fun open() = LikeLedger(file, ::separate, ::sameSong)
        scope.launch {
            if (!file.isFile) return@launch
            runCatching { open() }.onSuccess {
                book = it
                if (it.unreadable > 0) TrackLog.w(TAG, "like book: ${it.unreadable} line(s) cut short left out")
            }.onFailure { TrackLog.w(TAG, "like book: not read: ${it.message}") }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // The library's links and the likes read from disk, and the start left in peace.
            delay(120_000)
            LikedMusicCache.likedSongs.first { it.isNotEmpty() }
            withContext(line) {
                if (book == null && !file.isFile) runCatching {
                    val b = open()
                    begin(b)
                    // Without it on disk it isn't used: tried again on the next start.
                    if (file.isFile) book = b
                }.onFailure { TrackLog.w(TAG, "like book: the likes not copied: ${it.message}") }
            }
            while (true) {
                NightShift.work("likes compared", quiet = true) { onBook { compare(it) } }
                delay(20 * 60 * 60_000L)
            }
        }
    }

    private suspend fun onBook(block: (LikeLedger) -> Unit) {
        val b = book ?: return
        withContext(line) {
            runCatching { block(b) }.onFailure { TrackLog.w(TAG, "like book: ${it.message}") }
        }
    }

    private fun later(block: (LikeLedger) -> Unit) {
        scope.launch { book?.let { b -> runCatching { block(b) }.onFailure { TrackLog.w(TAG, "like book: ${it.message}") } } }
    }

    // ── What happens to a like ─────────────────────────────────────────────

    /** Liked or un-liked by you on this phone — whether or not YouTube can be told now. */
    fun tap(id: String, song: Song?, like: Boolean) {
        val at = System.currentTimeMillis()
        later { it.change(like, at, PHONE, idsOf(id, song), infoOf(song), LibraryLinks.referenceOf(id)) }
    }

    /** Only this copy un-liked: a duplicate cleaned. */
    fun dropCopy(id: String) {
        val at = System.currentTimeMillis()
        later { it.drop(id, at, PHONE) }
    }

    /** The like of [from] is held by [to] now; [refused]: [from] must not stay liked on YouTube. */
    fun move(from: String, to: Song, refused: Boolean = false) = later { it.move(from, to.videoId, infoOf(to), refused) }

    fun link(a: String, b: String) = later { it.link(a, b) }

    /** A like of the reviewer's import, dated [at] (0: not dated — it never undoes an un-like). */
    fun imported(song: Song, at: Long) = later { it.change(true, at, "import", idsOf(song.videoId, song), infoOf(song), LibraryLinks.referenceOf(song.videoId)) }

    /** The reviewer took [song] away, or put your file in its place: that version only. */
    fun importedAway(song: Song) {
        val at = System.currentTimeMillis()
        later { it.drop(song.videoId, at, "import", infoOf(song)) }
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
            ids += named.filter { it.isNotBlank() && !UUID.matches(it) }
            ids.firstOrNull()?.let { main -> b.change(like, at, source.removeSuffix(".jsonl"), ids + idsOf(main, null), info, LibraryLinks.referenceOf(main)) }
        }
    }

    /** What YouTube Music lists as liked, just read; [whole]: all of it, asked for at [since]. */
    fun youtubeListed(songs: List<Song>, whole: Boolean, since: Long = System.currentTimeMillis()) = later { b ->
        val r = b.youtubeListed(songs.filter { LocalLikes.isYouTubeId(it.videoId) }.map { it.videoId to infoOf(it) }, whole, since)
        if (r.likes.isNotEmpty()) TrackLog.d(TAG, "like book: ${r.likes.size} liked on YouTube Music: ${named(r.likes)}")
        if (r.unlikes.isNotEmpty()) TrackLog.d(TAG, "like book: ${r.unlikes.size} no longer liked on YouTube Music: ${named(r.unlikes)}")
        if (r.held.isNotEmpty()) TrackLog.w(TAG, "like book: ${r.held.size} missing from YouTube Music's list at once; none taken as un-liked")
    }

    // ── The likes there were ───────────────────────────────────────────────

    private fun begin(b: LikeLedger) {
        val start = System.currentTimeMillis()
        val local = LocalLikes.liked.value
        val songs = (LikedMusicCache.starred(LikedMusicCache.likedSongs.value) + local.values).distinctBy { it.videoId }
        val liked = songs.map { s ->
            val at = if (s.videoId in local) LocalLikes.likedTime(s.videoId) else LikedMusicCache.likedTime(s.videoId)
            LikeLedger.Seed(idsOf(s.videoId, s), at, infoOf(s), LibraryLinks.referenceOf(s.videoId))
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
        LikedMusicCache.starred(LikedMusicCache.likedSongs.value).mapTo(app) { it.videoId }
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
    private fun named(list: List<LikeLedger.Entry>) =
        list.take(SHOWN).joinToString { "${it.on.firstOrNull() ?: it.ids.first()} '${it.info.title}' (${it.by} at ${it.at})" }

    // ── Songs ──────────────────────────────────────────────────────────────

    private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** [id] first, then every other id its recording is known by. */
    private fun idsOf(id: String, song: Song?): List<String> =
        (listOf(id) + runCatching { LibraryLinks.membersOf(id, song) }.getOrDefault(emptySet()).filterNot(UUID::matches)).distinct()

    private fun infoOf(s: Song?): LikeLedger.Info = if (s == null) LikeLedger.Info() else LikeLedger.Info(
        s.title, s.artist, s.albumName?.takeIf { it.isNotBlank() },
        com.music.bitchord.data.sources.TrackMatcher.secondsOf(s.durationText),
        s.thumbnailUrl,
    )

    private fun songOf(id: String, i: LikeLedger.Info) = Song(
        videoId = id, title = i.title, artist = i.artist, thumbnailUrl = null, albumName = i.album,
        durationText = i.seconds?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" },
    )

    private fun separate(a: LikeLedger.Entry, b: LikeLedger.Entry): Boolean {
        if (a.ids.any { x -> b.ids.any { NotSame.blocked(x, it) } }) return true
        if (a.info.title.isBlank() || b.info.title.isBlank()) return false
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
