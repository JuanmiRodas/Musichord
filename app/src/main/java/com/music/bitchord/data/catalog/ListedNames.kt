package com.music.bitchord.data.catalog

import android.content.Context
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: what the mapping calls the songs YouTube Music lists by their upload. In the
 * account's history and on Home the "artist" of an upload is the channel that put it up and its
 * title whatever they typed; the series pages have the song's own names. Rows of those lists are
 * shown (and played) under them.
 *
 * Only a row whose artist is somebody else than the song's is renamed: a catalogue song keeps
 * YouTube Music's own names. What was found is kept on the phone, so a list never waits for it.
 */
object ListedNames {

    private const val TAG = "BitChord"
    private const val FILE = "listed-names.json"
    private const val MAX = 1500
    private const val DAY_MS = 86_400_000L

    /** [artist] "" when the mapping doesn't have the song. */
    internal class Names(val title: String, val artist: String, val cover: String?, val at: Long)

    private val known = ConcurrentHashMap<String, Names>()
    private val _version = MutableStateFlow(0)

    /** Bumped when songs got their names, for lists to be drawn again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile private var file: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("ListedNames"))
    private val one = Mutex()

    fun init(context: Context) {
        if (file != null) return
        val f = File(context.filesDir, FILE).also { file = it }
        com.music.bitchord.data.model.UploadCredits.mapped = ::mapped
        scope.launch {
            runCatching {
                val o = JSONObject(f.takeIf { it.isFile }?.readText() ?: return@launch)
                o.keys().forEach { id ->
                    val e = o.getJSONObject(id)
                    known.putIfAbsent(id, Names(e.optString("t"), e.optString("a"), e.optString("c").ifBlank { null }, e.optLong("at")))
                }
                _version.value++
            }
        }
    }

    // ── Shown ──────────────────────────────────────────────────────────────

    /** [names] when [credit], the row's own line, is not the song's artist. */
    internal fun better(names: Names?, credit: String): Names? =
        names?.takeIf { it.artist.isNotBlank() && it.title.isNotBlank() && !OwnFileMatcher.sameArtist(it.artist, credit) }

    internal fun named(item: ShelfItem, names: Names?): ShelfItem {
        val n = better(names, item.subtitle) ?: return item
        return item.copy(title = n.title, subtitle = n.artist, thumbnailUrl = n.cover ?: item.thumbnailUrl)
    }

    internal fun named(song: Song, names: Names?): Song {
        val n = better(names, song.artist) ?: return song
        // The channel's page is not the artist's.
        return song.copy(title = n.title, artist = n.artist, artistId = null, artists = emptyList(), thumbnailUrl = n.cover ?: song.thumbnailUrl)
    }

    fun shelves(shelves: List<HomeShelf>): List<HomeShelf> = if (known.isEmpty()) shelves else shelves.map { shelf ->
        val items = shelf.items.map { i -> i.videoId?.let { named(i, known[it]) } ?: i }
        if (items == shelf.items) shelf else shelf.copy(items = items)
    }

    fun songs(songs: List<Song>): List<Song> = if (known.isEmpty()) songs else songs.map { named(it, known[it.videoId]) }

    /** What the mapping calls the upload [id], from what is on the phone: nothing is waited for. */
    private fun mapped(id: String): Pair<String, String>? =
        known[id]?.takeIf { it.artist.isNotBlank() }?.let { it.title to it.artist }
            ?: runCatching { LibraryLinks.recFor(id) }.getOrNull()?.takeIf { id in it.sure && it.artist.isNotBlank() }?.let { it.title to it.artist }
            // What the mapping hasn't yet: as the assistant found it or you put it right.
            ?: com.music.bitchord.data.edits.MetadataEdits.namesOf(id)

    /** [songs] with the uploads nobody was known to sing by the names found since. */
    fun uploads(songs: List<Song>): List<Song> {
        if (songs.none(::nameless)) return songs
        return songs.map { s -> if (nameless(s)) mapped(s.videoId)?.let { (t, a) -> s.copy(title = t, artist = a) } ?: s else s }
    }

    fun nameless(song: Song): Boolean = song.upload != null && com.music.bitchord.data.model.UploadCredits.isNobody(song.artist)

    // ── Looked up ──────────────────────────────────────────────────────────

    /** Looks up, behind the list, the songs among [ids] nothing is known of yet. */
    fun lookUp(ids: List<String>) {
        if (file == null) return
        scope.launch {
            one.withLock {
                val now = System.currentTimeMillis()
                // Again after a day when it wasn't there, after a week when it was: the mapping grows and is put right.
                val wanted = ids.distinct().filter { id ->
                    id.length == 11 && ':' !in id && known[id].let { it == null || now - it.at > if (it.artist.isEmpty()) DAY_MS else 7 * DAY_MS }
                }
                if (wanted.isEmpty()) return@withLock
                // Home can be there before the catalog's index is read.
                withTimeoutOrNull(90_000) { while (!CatalogStore.isV3) delay(2_000) } ?: return@withLock
                var found = 0
                for (id in wanted) {
                    val n = runCatching { find(id, now) }
                        .onFailure { TrackLog.w(TAG, "listed names: $id not looked up (${it.message})") }.getOrNull() ?: continue
                    if (n.artist.isNotEmpty()) found++
                    known[id] = n
                }
                save()
                if (found > 0) _version.value++
                TrackLog.d(TAG, "listed names: $found of ${wanted.size} songs are in the mapping")
            }
        }
    }

    /** The title and artist the mapping has for the upload [id], asked now; null when it hasn't it. */
    suspend fun find(id: String): Pair<String, String>? {
        mapped(id)?.let { return it }
        if (!CatalogStore.isV3) return null
        val n = find(id, System.currentTimeMillis())
        known[id] = n
        if (n.artist.isBlank()) return null
        save()
        _version.value++
        return n.title to n.artist
    }

    private suspend fun find(id: String, now: Long): Names {
        val tag = SongSeries.of(Song(videoId = id, title = "", artist = "", thumbnailUrl = null))
        tag?.let { SeriesV3.namesOf(it.page, it.rec, id, it.section) }?.let { (title, artist, cover) ->
            if (artist.isNotBlank()) return Names(title, artist, cover, now)
        }
        // A song of the library: only one heard to be the same recording.
        LibraryLinks.recFor(id)?.takeIf { id in it.sure && it.artist.isNotBlank() }?.let { return Names(it.title, it.artist, null, now) }
        return Names("", "", null, now)
    }

    private fun save() {
        val f = file ?: return
        if (known.size > MAX) known.entries.sortedBy { it.value.at }.take(known.size - MAX).forEach { known.remove(it.key) }
        val o = JSONObject()
        known.forEach { (id, n) -> o.put(id, JSONObject().put("t", n.title).put("a", n.artist).put("at", n.at).apply { n.cover?.let { put("c", it) } }) }
        val part = File(f.path + ".part")
        runCatching { part.writeText(o.toString()); part.renameTo(f) }
    }
}
