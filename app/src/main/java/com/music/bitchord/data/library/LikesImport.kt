package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: likes reviewed on the Mac (Spotify's likes matched to the library, songs the
 * review marked liked) brought into the app's likes — `Biblioteca/.bitchord-library/likes-import.json`
 * (LIBRARY_LINK.md, «likes-import»):
 *
 * ```
 * { "version": 1, "updated": <ms>, "likes": [ {
 *     "key": "spotify:track:…",      // stable id of the like (applied once)
 *     "f": "Artist/Album/01 - ….m4a",  // the file in Biblioteca, when there is one
 *     "id": "<BITCHORD_ID>",           // optional
 *     "y": "<YouTube Music videoId>",  // the song in YouTube Music, when there is one
 *     "t": "…", "a": "…", "l": "…", "s": 186.9, "from": "spotify"
 * } ] }
 * ```
 *
 * A key `reviewer:mover:…` moves the like of the file `from` onto the file `f`, with its date and
 * its place in the list: another copy of the same recording was holding it.
 *
 * Each like is applied once: liked in YouTube Music when it has a YouTube song (one at a
 * time, 4 s apart, on Wi-Fi), with your file tied to it; a local like on your file when
 * YouTube Music hasn't the song. A song you un-liked in the app is left alone. The file is
 * read again only when pCloud's size or date for it changes.
 */
object LikesImport {

    private const val TAG = "BitChord"
    private const val PATH = ".bitchord-library/likes-import.json"
    private const val PREFS = "bitchord_likes_import"
    private const val YT_PAUSE_MS = 4_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("LikesImport"))
    private val lock = Mutex()
    @Volatile private var prefs: android.content.SharedPreferences? = null

    /**
     * BitChord Audio: the songs the reviewer replaced or took away, by name (letters of title
     * and artist, as their keys name them). The liked page leaves out any YouTube song so named,
     * whichever of its ids (song, video, another upload) YouTube lists.
     */
    @Volatile private var hidden: Set<String> = emptySet()

    fun hides(song: Song): Boolean = hidden.isNotEmpty() && (letters(song.title + song.artist) in hidden ||
        // An upload is named there as YouTube lists it, by its channel.
        song.upload?.let { letters(it.title + it.channel) in hidden } == true)

    /**
     * Whether you took [song] away (in the reviewer, by its id or its name, or un-liked for good) and
     * haven't liked it since: no like of another song is passed to it. Your own like of it wins.
     */
    fun takenAway(song: Song): Boolean = song.videoId !in LikedMusicCache.likedIds.value &&
        (LikedMusicCache.replaced(song.videoId) || song.videoId in hidden || hides(song))

    /** The file that took the place of each song the reviewer replaced, by that song's id, or its name where the entry has no id. */
    @Volatile private var replacedBy: Map<String, String> = emptyMap()

    /** The songs whose like you decided yourself to take away or give to a file of yours (`decided`): never kept for want of another copy. */
    @Volatile private var decided: Set<String> = emptySet()
    fun youDecided(id: String): Boolean = id in decided

    /** The file in Biblioteca the reviewer put in the place of the YouTube song [id], called [title] by [artist]. */
    fun fileInPlaceOf(id: String, title: String, artist: String): String? = replacedBy[id] ?: replacedBy[letters(title + artist)]

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        hidden = prefs?.getStringSet("hidden", null)?.toSet().orEmpty()
        decided = prefs?.getStringSet("decided", null)?.toSet().orEmpty()
        replacedBy = prefs?.getStringSet("replacedBy", null).orEmpty().associate { it.substringBefore('|') to it.substringAfter('|') }
        // Un-likes made before (the reviewer's, yours) stay un-liked for good: a list saved
        // before them brought them back once their half hour had passed. Once.
        if (prefs?.getBoolean("forgood1", false) == false) {
            LikedMusicCache.makeUnlikesLast()
            prefs?.edit()?.putBoolean("forgood1", true)?.apply()
        }
        scope.launch {
            delay(90_000)
            while (true) {
                if (AppSettings.meteredConnection.value == false) runCatching { run() }
                delay(30 * 60_000L)
            }
        }
    }

    /** Reads the file when pCloud has a new one, and applies the likes not applied yet. */
    suspend fun run(force: Boolean = false) = lock.withLock {
        val p = prefs ?: return@withLock
        val lib = SeriesCatalog.libraryUrl() ?: return@withLock
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val folder = lib + SeriesCatalog.encodePath(PATH.substringBeforeLast('/')) + "/"
        val entry = WebDavClient.listFiles(folder, user, pass).getOrNull()
            ?.firstOrNull { it.displayName == PATH.substringAfterLast('/') } ?: return@withLock
        val stamp = "${entry.size}|${entry.modified}"
        if (!force && p.getString("stamp", null) == stamp && p.getBoolean("done", false) && p.getBoolean("replacements6", false) && p.getBoolean("names2", false) && p.getBoolean("names3", false) && p.contains("replacedBy") && p.contains("decided")) return@withLock
        val text = WebDavClient.readText(lib + SeriesCatalog.encodePath(PATH), user, pass, 8 * 1024 * 1024)
            .onFailure { TrackLog.w(TAG, "likes import: reading it failed: ${it.message}") }
            .getOrNull() ?: return@withLock
        val likes = runCatching { JSONObject(text).optJSONArray("likes") }.getOrNull() ?: run {
            TrackLog.w(TAG, "likes import: not readable (${text.length} chars)")
            return@withLock
        }
        p.edit().putString("stamp", stamp).putBoolean("done", false).apply()
        run {
            val names = HashSet<String>()
            val files = HashMap<String, String>()
            val yours = HashSet<String>()
            for (i in 0 until likes.length()) {
                val o = likes.optJSONObject(i) ?: continue
                val k = o.optString("key")
                if (o.optLong("decided", 0L) > 0L && (k.startsWith(REPLACE) || k.startsWith(REMOVE))) o.optString("y").takeIf { it.length == 11 }?.let(yours::add)
                when {
                    k.startsWith(REPLACE) -> {
                        names += k.removePrefix(REPLACE)
                        o.optString("f").takeIf { it.isNotBlank() }?.let { files[o.optString("y").takeIf { y -> y.length == 11 } ?: k.removePrefix(REPLACE)] = it }
                    }
                    k.startsWith(REMOVE) -> names += k.removePrefix(REMOVE)
                }
            }
            names.removeAll { it.length < 4 }
            hidden = names
            replacedBy = files
            decided = yours
            p.edit().putStringSet("hidden", names).putStringSet("decided", yours).putStringSet("replacedBy", files.mapTo(HashSet()) { "${it.key}|${it.value}" }).apply()
        }
        // BitChord Audio: likes here renamed from file names by 1.9.449 ("OP01 - …" as titles):
        // named as the library has them again, once.
        // And a «sustituir» file tied to the version it replaces (a cover by another artist)
        // is untied: that version no longer shares the file's heart.
        if (!p.getBoolean("names2", false) && LikedMusicCache.likedSongs.value.isNotEmpty()) {
            val likedSongs = LikedMusicCache.likedSongs.value.associateBy { it.videoId }
            var untied = 0
            for (i in 0 until likes.length()) {
                val o = likes.optJSONObject(i) ?: continue
                val key = o.optString("key")
                if (!key.startsWith(REPLACE)) continue
                runCatching {
                    val file = fileSongOf(o) ?: return@runCatching
                    LocalLikes.rewrite(file)
                    val to = LocalLikes.links.value[file.videoId] ?: return@runCatching
                    val y = o.optString("y").takeIf { it.length == 11 }
                    val other = likedSongs[to]?.let { !com.music.bitchord.data.sources.OwnFileMatcher.sameArtist(file.artist, it.artist) } ?: false
                    val named = likedSongs[to]?.let { letters(it.title + it.artist) == key.removePrefix(REPLACE) } == true
                    if (to == y || other || named) {
                        LocalLikes.unlink(file.videoId, to)
                        untied++
                    }
                }
            }
            if (untied > 0) TrackLog.d(TAG, "likes import: $untied files untied from the version they replace")
            p.edit().putBoolean("names2", true).apply()
        }
        // BitChord Audio: every like here from the reviewer goes by the artist the reviewer named
        // (the library's names put the series or "Anime" there for many), and any like still
        // named from a file name ("01" as the artist) is named as the library has it. Once.
        if (!p.getBoolean("names3", false)) {
            var renamed = 0
            for (i in 0 until likes.length()) {
                val o = likes.optJSONObject(i) ?: continue
                val k = o.optString("key")
                if (k.startsWith(REMOVE) || k.startsWith(MOVE)) continue
                runCatching {
                    val file = fileSongOf(o) ?: return@runCatching
                    val mine = LocalLikes.liked.value[file.videoId] ?: return@runCatching
                    // A «sustituir» names the version it replaces (another artist): the file's own names.
                    val named = if (k.startsWith(REPLACE)) file else plainNamed(o, file)
                    if (mine.title != named.title || mine.artist != named.artist) { LocalLikes.rewrite(named); renamed++ }
                }
            }
            val repaired = LocalLikes.repairNames { id ->
                LibraryLinks.songFor(id) ?: com.music.bitchord.data.webdav.WebDavRepository.song(id)
            }
            val left = LocalLikes.liked.value.values.count { LocalLikes.fileNamed(it) }
            TrackLog.d(TAG, "likes import: $renamed likes here named as the reviewer named them, $repaired named from the library, $left still named from a file name")
            p.edit().putBoolean("names3", true).apply()
        }
        var onYouTube = 0; var local = 0; var already = 0; var unliked = 0; var nowhere = 0; var failed = 0; var replaced = 0; var removed = 0
        val liked = LikedMusicCache.likedIds.value
        for (i in 0 until likes.length()) {
            val o = likes.optJSONObject(i) ?: continue
            val key = o.optString("key").ifBlank { o.optString("f").ifBlank { o.optString("y") } }.takeIf { it.isNotBlank() } ?: continue
            if (key.startsWith(MOVE)) {
                if (!p.getBoolean("m:$key", false) && moveToFile(o)) p.edit().putBoolean("m:$key", true).apply()
                continue
            }
            // BitChord Audio: a song the reviewer replaced (a cover, a TV size… liked on YouTube
            // Music) by the library's file — applied as a replacement, also when it was once
            // applied as a plain like.
            // BitChord Audio: a like the reviewer said to take away (no file stands for it).
            if (key.startsWith(REMOVE)) {
                if (p.getBoolean("q:$key", false)) continue
                when (remove(o, key.removePrefix(REMOVE))) {
                    Outcome.WAIT -> return@withLock
                    Outcome.FAILED -> { failed++; delay(YT_PAUSE_MS); continue }
                    Outcome.REPLACED -> { removed++; delay(YT_PAUSE_MS) }
                    Outcome.KEPT -> {}
                }
                p.edit().putBoolean("q:$key", true).apply()
                continue
            }
            if (key.startsWith(REPLACE)) {
                // Entries without `y` (the reviewer named the YouTube song by title and artist
                // only) were once taken as plain likes: they are looked up in Liked Music now.
                // r3: once more for all, now that a cover song-links tied to your file is replaced too.
                val done = doneKey(key, o)
                if (p.getBoolean(done, false)) continue
                when (replace(o, liked, key.removePrefix(REPLACE))) {
                    Outcome.WAIT -> return@withLock
                    Outcome.FAILED -> { failed++; delay(YT_PAUSE_MS); continue }
                    Outcome.REPLACED -> { replaced++; delay(YT_PAUSE_MS) }
                    Outcome.KEPT -> already++
                }
                p.edit().putBoolean(done, true).putBoolean("k:$key", true).apply()
                continue
            }
            if (p.getBoolean("k:$key", false)) continue
            val file = fileSongOf(o)
            val yt = o.optString("y").takeIf { it.length == 11 }
                ?: file?.let { ownSong(it, liked) }
            when {
                // BitChord Audio: a song you un-liked comes back from an import only when the
                // reviewer's like is dated (`at`) later than your un-like; undated, never.
                !mayLikeAgain(listOfNotNull(yt, file?.videoId), o) -> unliked++
                yt != null && yt in liked -> {
                    already++
                    file?.let { LocalLikes.link(it, songOf(o, yt)) }
                }
                yt != null -> {
                    // Wi-Fi only, one at a time: a request per like to YouTube.
                    if (AppSettings.meteredConnection.value != false) return@withLock
                    val ok = YtMusicRepository.rate(yt, LikeStatus.LIKE).isSuccess
                    if (!ok) { failed++; delay(YT_PAUSE_MS); continue }
                    onYouTube++
                    LikeBook.imported(songOf(o, yt), o.optLong("at", 0L))
                    LikeHistory.add(LikeHistory.Op.LIKE, o.optString("t"), o.optString("a"), LikeHistory.From.IMPORT, o.optString("from").takeIf { it.isNotBlank() })
                    file?.let { LocalLikes.link(it, songOf(o, yt)) }
                    delay(YT_PAUSE_MS)
                }
                file != null -> {
                    if (LocalLikes.liked.value.containsKey(file.videoId)) already++ else {
                        LocalLikes.setLocal(plainNamed(o, file), true); local++
                        LikeBook.imported(plainNamed(o, file), o.optLong("at", 0L))
                        LikeHistory.add(LikeHistory.Op.LIKE, o.optString("t"), o.optString("a"), LikeHistory.From.IMPORT, o.optString("from").takeIf { it.isNotBlank() })
                    }
                }
                else -> nowhere++
            }
            p.edit().putBoolean("k:$key", true).apply()
        }
        p.edit().putBoolean("done", true).putBoolean("replacements6", true).apply()
        TrackLog.d(
            TAG,
            "likes import: $onYouTube liked in YouTube Music, $local liked here (your files), $already liked already, " +
                "$unliked left alone (you un-liked them), $nowhere with neither a file nor a YouTube song, $replaced replaced by your file, $removed taken away, $failed failed (tried again later)",
        )
        runCatching { check(likes) }
    }

    /**
     * BitChord Audio: after a run, whether the reviewer's likes are in place — each file liked
     * (here or through its own YouTube song), each replaced or removed version no longer liked —
     * with the ones that aren't named in the log.
     */
    private fun check(likes: org.json.JSONArray) {
        val liked = LikedMusicCache.likedIds.value
        val local = LocalLikes.liked.value
        var inPlace = 0; var total = 0; var retry = 0
        val notLiked = ArrayList<String>(); val stillLiked = ArrayList<String>()
        for (i in 0 until likes.length()) {
            val o = likes.optJSONObject(i) ?: continue
            val key = o.optString("key")
            if (key.startsWith(MOVE)) continue
            val name = "'${o.optString("t")}' · ${o.optString("a")}"
            if (key.startsWith(REMOVE)) {
                total++
                val old = o.optString("y").takeIf { it.length == 11 } ?: likedMatch(o, key.removePrefix(REMOVE), emptyList())
                if (old != null && old in liked && !LikedMusicCache.wasUnliked(old)) stillLiked += name else inPlace++
                continue
            }
            val file = fileSongOf(o) ?: continue
            total++
            if (LikedMusicCache.wasUnliked(file.videoId)) { inPlace++; continue }
            val own = LibraryLinks.youTubeIdsOf(file.videoId)
            // Liked: the file here, one of its own YouTube songs, the liked song `y` itself (a plain
            // like), or the song the file's heart is tied to.
            val y = o.optString("y").takeIf { it.length == 11 }
            var ok = local.containsKey(file.videoId) || own.any { it in liked } ||
                (!key.startsWith(REPLACE) && y != null && y in liked) ||
                LocalLikes.youTubeOf(file.videoId)?.let { it in liked || local.containsKey(it) } == true
            if (!ok) {
                notLiked += name
                // Applied again on the next run (twice at most): a like that didn't take.
                val p = prefs
                val tries = p?.getInt("t:$key", 0) ?: 2
                if (tries < 2 && (y == null || !LikedMusicCache.wasUnliked(y))) {
                    p?.edit()?.putInt("t:$key", tries + 1)?.remove("k:$key")?.remove(doneKey(key, o))?.putBoolean("done", false)?.apply()
                    retry++
                }
            }
            if (key.startsWith(REPLACE)) {
                val old = o.optString("y").takeIf { it.length == 11 } ?: likedMatch(o, key.removePrefix(REPLACE), own)
                val same = old != null && old in own && com.music.bitchord.data.sources.OwnFileMatcher.sameArtist(file.artist, o.optString("a"))
                if (old != null && !same && old in liked && !LikedMusicCache.wasUnliked(old)) {
                    stillLiked += name
                    // Taken away again on the next run, like a like that didn't take.
                    if (ok) {
                        val p = prefs
                        val tries = p?.getInt("t:$key", 0) ?: 2
                        if (tries < 2) {
                            p?.edit()?.putInt("t:$key", tries + 1)?.remove("k:$key")?.remove(doneKey(key, o))?.putBoolean("done", false)?.apply()
                            retry++
                        }
                    }
                    ok = false
                }
            }
            if (ok) inPlace++
        }
        TrackLog.d(
            TAG,
            "likes check: $inPlace of $total reviewer likes in place" +
                (if (notLiked.isEmpty()) "" else "; ${notLiked.size} files not liked: ${notLiked.take(15).joinToString()}") +
                (if (stillLiked.isEmpty()) "" else "; ${stillLiked.size} earlier versions still liked: ${stillLiked.take(15).joinToString()}") +
                (if (retry == 0) "" else "; $retry applied again on the next run"),
        )
    }

    /**
     * BitChord Audio: whether a like from the import may be made on [ids]: none of them
     * un-liked here, or the entry dated (`at`, ms) later than every un-like among them — those
     * are then brought back ([LikedMusicCache.likedLaterAt]). An entry without a date never
     * undoes an un-like: the Mac rewrites the file (and its `updated`) for any change.
     */
    private fun mayLikeAgain(ids: Collection<String>, o: JSONObject): Boolean {
        val un = ids.filter(LikedMusicCache::wasUnliked)
        if (un.isEmpty()) return true
        val at = o.optLong("at", 0L).takeIf { it > 0L } ?: return false
        return LikedMusicCache.likedLaterAt(un, at, "likes import").size == un.size
    }

    /**
     * BitChord Audio: when the like a «sustituir» gives back to [ids] is dated: [since], or right
     * after their last un-like when that is later and you [decided] on it later still (moving a like
     * to a YouTube song left its file as un-liked). Null when the un-like stands.
     */
    private fun putBackAt(ids: Collection<String>, since: Long, decided: Long): Long? {
        val un = ids.filter(LikedMusicCache::wasUnliked)
        val last = un.maxOfOrNull { LikedMusicCache.unlikedAt(it) ?: 0L } ?: return since
        val at = if (since > last) since else if (decided > last) last + 1 else return null
        return at.takeIf { LikedMusicCache.likedLaterAt(un, at, "likes import").size == un.size }
    }

    /** The YouTube song a like of [file] goes to: one of its own already liked, else the first that can be. */
    private suspend fun ownSong(file: Song, liked: Set<String>, except: String? = null): String? {
        val own = LibraryLinks.youTubeIdsOf(file.videoId).filter { it != except }
        return own.firstOrNull { it in liked } ?: own.firstNotNullOfOrNull { LocalLikes.likeableOnYouTube(file, it)?.videoId }
    }

    /** What marks a «sustituir» as applied: one decided again (`decided`) is applied again. */
    private fun doneKey(key: String, o: JSONObject): String =
        "r3:$key" + (o.optLong("decided", 0L).takeIf { it > 0L }?.let { ":$it" } ?: "")

    private const val REPLACE = "reviewer:sustituir:"
    private const val REMOVE = "reviewer:quitar:"
    private const val MOVE = "reviewer:mover:"

    /**
     * The like kept here of the file `from` moved onto the file `f`. True when there is nothing
     * left to do; false while the library listed here hasn't the file, to be tried on a later run.
     */
    private fun moveToFile(o: JSONObject): Boolean {
        val from = o.optString("from").takeIf { it.isNotBlank() }?.let(LibraryLinks::fileIdOf) ?: return true
        val held = LocalLikes.likedAs(from) ?: return true
        val to = o.optString("f").takeIf { it.isNotBlank() }?.let(LibraryLinks::fileIdOf) ?: return true
        val file = com.music.bitchord.data.webdav.WebDavRepository.song(to) ?: run {
            TrackLog.d(TAG, "likes import: '${o.optString("t")}' not moved yet — its file isn't in the library listed here")
            return false
        }
        LocalLikes.moveLike(held, file, "the file the reviewer names")
        return true
    }

    /**
     * BitChord Audio: the reviewer's «quitar»: the liked song (`y`, or named by the key as
     * «sustituir» names it) is un-liked in YouTube Music, here and in BitChord Likes.
     */
    private suspend fun remove(o: JSONObject, named: String): Outcome {
        if (LikedMusicCache.likedSongs.value.isEmpty() && o.optString("y").length != 11) return Outcome.WAIT
        val old = o.optString("y").takeIf { it.length == 11 } ?: likedMatch(o, named, emptyList())
        // A like kept only here (a file, a download) under that name.
        val mine = LocalLikes.liked.value.values.filter { named.isNotEmpty() && letters(it.title + it.artist) == named }
        mine.forEach { LocalLikes.setLocal(it, false); LikeBook.importedAway(it) }
        if (old == null) {
            TrackLog.d(TAG, "likes import: '${o.optString("t")}' · ${o.optString("a")} to take away" + if (mine.isEmpty()) " isn't liked" else " un-liked here")
            return if (mine.isEmpty()) Outcome.KEPT else Outcome.REPLACED
        }
        if (AppSettings.meteredConnection.value != false) return Outcome.WAIT
        if (old in LikedMusicCache.likedIds.value || !LikedMusicCache.wasUnliked(old)) {
            if (YtMusicRepository.rate(old, LikeStatus.INDIFFERENT).isFailure) return Outcome.FAILED
        }
        LikedMusicCache.markReplaced(listOf(old))
        LikeBook.importedAway(songOf(o, old))
        LocalLikes.liked.value[old]?.let { LocalLikes.setLocal(it, false) }
        runCatching { BitChordLikes.record(songOf(o, old), false) }
        TrackLog.d(TAG, "likes import: '${o.optString("t")}' · ${o.optString("a")} ($old) taken away")
        return Outcome.REPLACED
    }

    private enum class Outcome { REPLACED, KEPT, WAIT, FAILED }

    /**
     * BitChord Audio: the reviewer's «sustituir»: YouTube Music's song `y` (another version —
     * a cover, a TV size) is not the one you like; the library's file `f` is. The like moves
     * to the file: onto its own YouTube Music song when it has one (liked there, the file tied
     * to it), else a like here on the file; `y` is un-liked. When `y` is already the file's own
     * YouTube song, nothing moves (the file plays for it).
     */
    private suspend fun replace(o: JSONObject, liked: Set<String>, named: String): Outcome {
        val file = fileSongOf(o) ?: return Outcome.KEPT
        // Liked here once under the other version's name: shown as your file now.
        LocalLikes.rewrite(file)
        val own = LibraryLinks.youTubeIdsOf(file.videoId)
        val old = o.optString("y").takeIf { it.length == 11 } ?: run {
            // No `y`: the key names the song (title and artist, letters and digits only).
            // Until Liked Music has been read there is nothing to look it up in.
            if (LikedMusicCache.likedSongs.value.isEmpty()) return Outcome.WAIT
            likedMatch(o, named, own)
        }
        // `y` among the file's own YouTube songs is that same recording — unless its artist is
        // another one (a cover tied to your file by mistake): then it is replaced all the same.
        val sameRecording = old != null && old in own &&
            com.music.bitchord.data.sources.OwnFileMatcher.sameArtist(file.artist, o.optString("a"))
        if (old == null || sameRecording) {
            if (old != null) LocalLikes.link(file, songOf(o, old))
            else if (!LocalLikes.liked.value.containsKey(file.videoId)) { LocalLikes.setLocal(file, true); LikeBook.imported(file, o.optLong("at", 0L)) }
            return Outcome.KEPT
        }
        // BitChord Audio: the YouTube song stands for a file of yours you liked yourself (a
        // like tapped on your file, which the app also gave its YouTube copy): that file is the
        // version you like, not the one the reviewer names. Nothing moves; the reviewer is told
        // in the log.
        // (Another copy of the named file is that same version.)
        val tapped = LikeBook.likedFilesWith(old) - file.videoId - LibraryLinks.membersOf(file.videoId)
        if (tapped.isNotEmpty()) {
            TrackLog.d(TAG, "likes import: '${o.optString("t")}' ($old) left as it is — it stands for your liked file ${tapped.first().substringAfterLast('/')}, not '${file.title}'")
            return Outcome.KEPT
        }
        if (AppSettings.meteredConnection.value != false) return Outcome.WAIT
        val target = ownSong(file, liked, except = old)
        // The like goes back to your file as old as it was: the entry's date, else the one `y` holds.
        val since = o.optLong("at", 0L).takeIf { it > 0L } ?: LikeBook.likedAt(old)
        // BitChord Audio: the file or its own song un-liked by you stays un-liked (unless the
        // reviewer's decision is later than your un-like), and then `y` keeps its like: none is lost.
        val at = putBackAt(listOfNotNull(target, file.videoId), since, o.optLong("decided", 0L)) ?: run {
            TrackLog.d(TAG, "likes import: '${o.optString("t")}' ($old) left as it is — your file '${file.title}' was un-liked later")
            return Outcome.KEPT
        }
        if (target != null) {
            if (target !in liked && YtMusicRepository.rate(target, LikeStatus.LIKE).isFailure) return Outcome.FAILED
            LocalLikes.link(file, Song(videoId = target, title = file.title, artist = file.artist, thumbnailUrl = "https://i.ytimg.com/vi/$target/hqdefault.jpg", albumName = file.albumName))
        } else if (!LocalLikes.liked.value.containsKey(file.videoId)) {
            if (at > 0L) LocalLikes.put(file, at) else LocalLikes.setLocal(file, true)
        }
        LikeBook.imported(if (target == null) file else file.copy(videoId = target), at)
        if (target != null) LikeBook.link(file.videoId, target)
        if (old in liked || !LikedMusicCache.wasUnliked(old)) {
            if (YtMusicRepository.rate(old, LikeStatus.INDIFFERENT).isFailure) return Outcome.FAILED
        }
        LikedMusicCache.markReplaced(listOf(old))
        LikeBook.importedAway(songOf(o, old))
        // The file's heart no longer goes by the version it was passed to.
        LocalLikes.unlink(file.videoId, old)
        runCatching { BitChordLikes.record(songOf(o, old), false) }
        TrackLog.d(TAG, "likes import: '${o.optString("t")}' ($old) replaced by your file '${file.title}'" + (target?.let { " (liked as $it)" } ?: " (liked here)"))
        return Outcome.REPLACED
    }

    private fun letters(s: String) = buildString { s.lowercase().forEach { if (it.isLetterOrDigit()) append(it) } }

    private fun seconds(text: String?): Double? = text?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.takeIf { it.isNotEmpty() }?.fold(0) { acc, n -> acc * 60 + n }?.toDouble()

    /**
     * BitChord Audio: the song in Liked Music the reviewer named by title and artist: the
     * same letters as the key, else the same title within 4 s of the reviewer's length.
     * Never one of the file's own YouTube songs.
     */
    private fun likedMatch(o: JSONObject, named: String, own: Collection<String>): String? {
        val all = LikedMusicCache.likedSongs.value.filter { it.videoId.length == 11 }
        val songs = all.filter { it.videoId !in own }
        val title = letters(o.optString("t"))
        val length = o.optDouble("s").takeIf { !it.isNaN() && it > 0 }
        // The very title and artist named: that song, even when song-links tied it to your file.
        return all.firstOrNull { named.isNotEmpty() && letters(it.title + it.artist) == named }?.videoId
            ?: songs.firstOrNull { s ->
                title.isNotEmpty() && letters(s.title) == title && length != null &&
                    seconds(s.durationText)?.let { kotlin.math.abs(it - length) <= 4 } == true
            }?.videoId
    }

    /**
     * BitChord Audio: the library's file as the song links name it (the Mac's reading of its
     * tags), else as the phone's listing of the library has it. Never the liked version's `t` and `a` (for a «sustituir»,
     * the other version's: SARD UNDERGROUND on ZARD's file), nor names guessed from the file
     * name ("OP01 - Cagayake! GIRLS - …" as a title).
     */
    private fun fileSongOf(o: JSONObject): Song? {
        val path = o.optString("f").takeIf { it.isNotBlank() }
        // The song links' entry first: its id is the one likes and links use for the file, and
        // its title and artist are the file's tags as the Mac read them.
        val linked = o.optString("id").takeIf { it.isNotBlank() }?.let { LibraryLinks.songFor("id:$it") }
            ?: path?.let { LibraryLinks.fileIdOf(it) }?.let { LibraryLinks.songFor(it) }
        if (linked != null) return linked
        val url = path?.let { SeriesCatalog.libraryFileUrl(it) } ?: return null
        com.music.bitchord.data.webdav.WebDavRepository.song(WebDavConfig.idFor(url))?.let { return it }
        // Neither: the liked song's title, and its artist when the file's path names it, else
        // the one the file's name gives.
        val song = WebDavConfig.songFor(url, o.optString("l").takeIf { it.isNotBlank() })
        val f = path.orEmpty()
        val a = o.optString("a").takeIf { it.isNotBlank() && LibraryLinks.artistInPath(it, f) } ?: song.artist
        return song.copy(title = o.optString("t").ifBlank { f.substringAfterLast('/').substringBeforeLast('.') }, artist = a)
    }

    /** BitChord Audio: a plain like's file under the artist the reviewer named for it. */
    private fun plainNamed(o: JSONObject, file: Song): Song {
        val a = o.optString("a").split(';').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
        return if (a.isBlank()) file else file.copy(artist = a)
    }

    private fun songOf(o: JSONObject, yt: String) = Song(
        videoId = yt,
        title = o.optString("t"),
        artist = o.optString("a"),
        thumbnailUrl = "https://i.ytimg.com/vi/$yt/hqdefault.jpg",
        albumName = o.optString("l").takeIf { it.isNotBlank() },
    )
}
