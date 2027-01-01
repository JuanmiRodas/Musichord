package com.music.bitchord.data.covers

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.NightShift
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.library.Gatherings
import com.music.bitchord.data.library.LibraryCovers
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.library.Releases
import com.music.bitchord.data.model.NOTIFICATION_ART_PX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.remote.RemoteArtworkStore
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: a recording is often on several releases (its single, the album, compilations),
 * each with its cover. Every time it is played it shows the next of them, everywhere, with that
 * release's name; in Liked Music it always has the single's, or the first release's ([fixedOf]).
 *
 * Which releases a recording is on is the Mac's to say (`releases/` and `song-links.json` in
 * pCloud, [AlbumAppearances.ofRecording]): only the same recording, never one of the same name.
 *
 * The turn passes once the song is left ([left]), not when it starts: the cover a list shows is
 * the one the player opens with, and nothing changes in front of the listener. The next cover is
 * loaded first, so one that can't be had is passed over.
 *
 * A cover picked by hand ([CoverOverrides]) stays: those songs take no turns.
 */
object SongCovers {

    /** The release a recording is shown with now. */
    class Turn(
        val key: String,
        /** Every id the recording goes by, those of files as [WebDavConfig.pathKey] writes them. */
        val ids: Set<String>,
        val album: String,
        val page: String?,
        val cover: String,
        /** The song's own picture, for when [cover] can't be had. */
        val own: String?,
        /** The song it was played as: what a cover picked by hand goes by. */
        val title: String,
        val artist: String,
        val songAlbum: String?,
    ) {
        /** [cover] as it is asked for. */
        val url: String = withOwn(cover, own)
    }

    private const val TAG = "BitChord"
    private const val DB = "song_covers.db"
    private const val MOST = 4000
    private const val FIXED = "liked_covers.tsv"
    private const val LEARNED = "learned"
    /** The player is still sliding or fading from one song to the other. */
    private const val SETTLE_MS = 5_000L

    private val byId = ConcurrentHashMap<String, Turn>()
    @Volatile private var fixed: Map<String, String> = emptyMap()

    private val _version = MutableStateFlow(0)
    /** Bumped on every change, for screens to draw again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile private var helper: Helper? = null
    @Volatile private var app: Context? = null
    private val lock = Mutex()
    private val fixing = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("SongCovers"))

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB, null, 1) {
        override fun onCreate(db: SQLiteDatabase) = db.execSQL("CREATE TABLE turns (k TEXT PRIMARY KEY, at INTEGER NOT NULL, json TEXT NOT NULL)")
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    @OptIn(FlowPreview::class)
    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        helper = Helper(context.applicationContext)
        scope.launch {
            runCatching {
                val db = helper!!.writableDatabase
                db.execSQL("DELETE FROM turns WHERE k NOT IN (SELECT k FROM turns ORDER BY at DESC LIMIT $MOST)")
                db.rawQuery("SELECT k, json FROM turns", null).use { c ->
                    // One made in this run is newer than the one kept.
                    while (c.moveToNext()) read(c.getString(0), JSONObject(c.getString(1)))?.let { t -> if (t.ids.none(byId::containsKey)) show(t) }
                }
                _version.value++
            }.onFailure { TrackLog.w(TAG, "song covers: ${it.message}") }
        }
        scope.launch {
            runCatching {
                val kept = HashMap<String, String>()
                File(context.filesDir, FIXED).takeIf { it.isFile }?.forEachLine { line -> line.indexOf('\t').takeIf { it > 0 }?.let { kept[line.substring(0, it)] = line.substring(it + 1) } }
                if (kept.isNotEmpty()) { fixed = kept; _version.value++ }
            }
            combine(LikedMusicCache.likedSongs, LocalLikes.liked, LibraryLinks.version) { liked, here, _ -> liked + here.values }
                .debounce(4_000)
                .collect { songs -> runCatching { fix(songs) }.onFailure { TrackLog.w(TAG, "song covers: liked: ${it.message}") } }
        }
    }

    // ── What is shown ──────────────────────────────────────────────────────

    private val pathKeys = android.util.LruCache<String, String>(4000)

    /** One kept from before a folder of loose songs was known for that is no release of the song's. */
    private fun find(id: String): Turn? = at(id)?.takeUnless { Gatherings.isPage(it.page) || Gatherings.isCover(it.cover) }

    private fun at(id: String): Turn? {
        if (byId.isEmpty()) return null
        byId[id]?.let { return it }
        if (!WebDavConfig.isWebDavId(id)) return null
        val key = pathKeys.get(id) ?: WebDavConfig.pathKey(id).also { pathKeys.put(id, it) }
        return byId[key]
    }

    /** The release [song] is shown with now; null for its own cover and album. */
    fun of(song: Song): Turn? = if (song.isVideo) null else ofId(song.videoId)?.takeIf { CoverOverrides.get(song) == null }

    /** The same for a card that only has the song's id. */
    fun ofId(id: String): Turn? = find(id)?.takeIf { t ->
        CoverOverrides.get(Song(videoId = id, title = t.title, artist = t.artist, thumbnailUrl = null, albumName = t.songAlbum)) == null
    }

    /** The cover [song] always has in Liked Music: its single's, else its first release's. Null when it isn't known. */
    fun fixedOf(song: Song): String? = if (song.isVideo) null else fixed[song.videoId]?.ifEmpty { null }?.takeUnless(Gatherings::isCover)

    // ── The turns ──────────────────────────────────────────────────────────

    @Volatile private var current: Song? = null
    private var passing: Pair<String, Job>? = null

    /** [song] is the one playing now (main thread): the one before it is left, and its turn passes. */
    fun nowPlaying(song: Song?) {
        val before = current
        if (before?.videoId == song?.videoId) return
        current = song
        // Back to it at once: it was never really left.
        passing?.let { (id, job) -> if (id == song?.videoId) job.cancel() }
        if (before == null) return
        passing = before.videoId to scope.launch {
            delay(SETTLE_MS)
            runCatching { left(before) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else TrackLog.w(TAG, "song covers: ${it.message}") }
        }
    }

    private suspend fun left(song: Song) = lock.withLock {
        val context = app ?: return@withLock
        if (song.isVideo || CoverOverrides.get(song) != null) return@withLock
        val ids = AlbumAppearances.idsOf(song).mapTo(LinkedHashSet(), WebDavConfig::pathKey)
        // Another copy of it took over mid-song (your file for YouTube's): it is still playing.
        if (current?.let { WebDavConfig.pathKey(it.videoId) in ids } == true) return@withLock
        AlbumAppearances.refreshRecording(song)
        val all = AlbumAppearances.ofRecording(song)
        val was = find(song.videoId)
        val order = following(withCovers(all), was?.page, was?.album ?: song.albumName, was?.cover ?: LibraryCovers.ofSong(song.videoId) ?: song.thumbnailUrl)
        val next = order.take(3).firstOrNull { loads(context, it.cover!!) } ?: return@withLock
        val turn = Turn(
            key = LibraryLinks.referenceOf(song.videoId) ?: Releases.cached(song.videoId)?.key ?: WebDavConfig.pathKey(song.videoId),
            ids = ids, album = next.name, page = next.browseId, cover = next.cover!!,
            own = was?.own ?: ownOf(song),
            title = song.title, artist = song.artist, songAlbum = song.albumName,
        )
        show(turn)
        keep(turn)
        _version.value++
        TrackLog.d(TAG, "song covers: '${song.title}' next with '${turn.album}' (one of ${order.size + 1})")
    }

    /**
     * One of each cover, the first release that has it. A video's frame is no cover, and the
     * picture inside a file is the song's, not that of the release its folder is.
     */
    internal fun withCovers(albums: List<AlbumAppearances.Album>): List<AlbumAppearances.Album> = albums
        .filter { a -> !a.cover.isNullOrBlank() && "ytimg.com/vi" !in a.cover.substringBefore('#') && !a.cover.startsWith(RemoteArtworkStore.EMBEDDED) }
        .distinctBy { pictureOf(it.cover!!) }

    private fun pictureOf(cover: String) = OfflineCovers.key(cover)

    /** [albums] from the one after the one shown now, round to the one before it. */
    internal fun following(albums: List<AlbumAppearances.Album>, page: String?, album: String?, cover: String?): List<AlbumAppearances.Album> {
        val at = albums.indexOfFirst { cover != null && pictureOf(it.cover!!) == pictureOf(cover) }.takeIf { it >= 0 }
            ?: albums.indexOfFirst { page != null && it.browseId == page }.takeIf { it >= 0 }
            ?: albums.indexOfFirst { album != null && it.name.equals(album, ignoreCase = true) }
        return if (at < 0) albums else albums.drop(at + 1) + albums.take(at)
    }

    /** The release whose cover a song keeps: its single's, the first of them, else that of the first release. */
    internal fun first(albums: List<AlbumAppearances.Album>): AlbumAppearances.Album? {
        val dated = withCovers(albums).sortedBy { it.date ?: "9999" }
        return dated.firstOrNull { it.type == "single" } ?: dated.firstOrNull()
    }

    private suspend fun loads(context: Context, cover: String): Boolean {
        val request = ImageRequest.Builder(context).data(cover.artworkAt(NOTIFICATION_ART_PX)).size(NOTIFICATION_ART_PX).build()
        return SingletonImageLoader.get(context).execute(request) is SuccessResult
    }

    private fun show(turn: Turn) = turn.ids.forEach { byId[it] = turn }

    private fun keep(t: Turn) {
        val json = JSONObject().put("ids", JSONArray(t.ids.toList())).put("album", t.album).put("page", t.page).put("cover", t.cover)
            .put("own", t.own).put("title", t.title).put("artist", t.artist).put("songAlbum", t.songAlbum)
        val row = ContentValues().apply { put("k", t.key); put("at", System.currentTimeMillis()); put("json", json.toString()) }
        helper?.writableDatabase?.insertWithOnConflict("turns", null, row, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun read(key: String, o: JSONObject): Turn? {
        fun text(name: String) = o.optString(name).takeIf { it.isNotBlank() }
        val ids = o.optJSONArray("ids") ?: return null
        return Turn(
            key, (0 until ids.length()).mapTo(LinkedHashSet(), ids::getString), text("album") ?: return null, text("page"),
            text("cover") ?: return null, text("own"), o.optString("title"), o.optString("artist"), text("songAlbum"),
        )
    }

    // ── Liked Music ────────────────────────────────────────────────────────

    /**
     * At night, once: the releases of the liked songs fetched (whole parts of the Mac's files,
     * only those that changed), and the cover each keeps worked out again from them.
     */
    suspend fun learnLiked() {
        val file = File(app?.filesDir ?: return, FIXED)
        if (System.currentTimeMillis() - prefs().getLong(LEARNED, 0L) < 20 * 60 * 60_000L && file.isFile) return
        val liked = LikedMusicCache.likedSongs.value
        val ids = liked.map { it.videoId }.filter(LocalLikes::isYouTubeId)
        // One of each part of the Mac's list by videos, then those whose recording's part is missing.
        for (id in ids.distinctBy { it.first().lowercaseChar() }) {
            if (!NightShift.breathe()) return
            Releases.of(id)
        }
        for (id in ids) {
            if (Releases.cached(id) != null) continue
            if (!NightShift.breathe()) return
            Releases.of(id)
        }
        fix(liked + LocalLikes.liked.value.values, again = true)
        prefs().edit().putLong(LEARNED, System.currentTimeMillis()).apply()
    }

    private fun prefs() = app!!.getSharedPreferences("bitchord_song_covers", Context.MODE_PRIVATE)

    /**
     * The cover each of [songs] keeps, from what is on the phone. Only those not looked up yet
     * (a new like), unless [again]. Kept on the phone; "" for a song with none known.
     */
    private suspend fun fix(songs: List<Song>, again: Boolean = false) = fixing.withLock {
        // Nothing of the Mac's here yet: nothing would be found, and not looked for again till the night.
        if (LibraryLinks.count() == 0) return@withLock
        val out = HashMap<String, String>(songs.size * 2)
        for (song in songs) {
            if (song.isVideo) continue
            out[song.videoId] = fixed[song.videoId]?.takeUnless { again } ?: coverOfFirst(song).orEmpty()
            kotlinx.coroutines.yield()
        }
        if (out == fixed || out.isEmpty()) return@withLock
        fixed = out
        _version.value++
        val dir = app?.filesDir ?: return@withLock
        val part = File(dir, "$FIXED.part")
        part.bufferedWriter().use { w -> out.forEach { (id, cover) -> w.append(id).append('\t').append(cover).append('\n') } }
        part.renameTo(File(dir, FIXED))
        TrackLog.d(TAG, "song covers: ${out.count { it.value.isNotEmpty() }} of ${out.size} liked songs keep the cover of their single or first release")
    }

    /** The single's cover; else the one covers.json has of the first release, or the first release's here. */
    private fun coverOfFirst(song: Song): String? {
        val first = first(AlbumAppearances.ofRecording(song))
        val file = LibraryLinks.recFor(song.videoId)?.file?.let(LibraryLinks::fileIdOf) ?: song.videoId
        val cover = first?.takeIf { it.type == "single" }?.cover ?: LibraryCovers.ofSong(file) ?: first?.cover ?: return null
        return withOwn(cover, ownOf(song))
    }

    // ── A cover that can't be had ──────────────────────────────────────────

    private const val OWN = "#own:"

    /** [cover], and the song's [own] picture for when it can't be had, as one address. */
    internal fun withOwn(cover: String, own: String?): String =
        if (own.isNullOrBlank() || pictureOf(own) == pictureOf(cover)) cover else cover + OWN + own

    internal fun split(address: String): Pair<String, String?> =
        address.substringBefore(OWN) to address.substringAfter(OWN, "").ifEmpty { null }

    private fun ownOf(song: Song): String? =
        LibraryCovers.ownFirst(song) ?: song.videoId.takeIf(WebDavConfig::isWebDavId)?.let { RemoteArtworkStore.embeddedUrlFor(it) }

    /** Loads the addresses of [withOwn]: the cover, and with no connection the song's own if that is all there is. */
    class CoilInterceptor : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val data = chain.request.data as? String ?: return chain.proceed()
            if (OWN !in data) return chain.proceed()
            val (cover, own) = split(data)
            suspend fun load(url: String) = chain.withRequest(chain.request.newBuilder().data(url).build()).proceed()
            val result = load(cover)
            return if (result !is ErrorResult || own == null) result else load(own)
        }
    }
}
