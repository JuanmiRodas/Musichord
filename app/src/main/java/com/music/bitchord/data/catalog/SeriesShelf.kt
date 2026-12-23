package com.music.bitchord.data.catalog

import android.content.Context
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.library.LibraryRoot
import com.music.bitchord.data.library.LikeBook
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.ui.screens.SeriesCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/**
 * BitChord Audio: the series and games of the catalog for the Library tab — all of them by
 * name, and those with the most likes first for the row on the tab itself.
 *
 * Made from the two indexes kept on the phone, never from the pages. The likes are counted by
 * the folder of Biblioteca each liked song is in (`folders.json`, one small file), looking its
 * recording up in the song links on the phone; a YouTube Music song with no file there is
 * looked for in the catalog's `videos/`. They are counted after the row is already up, only
 * when the likes changed, and kept, so the next time the row opens in its order.
 */
object SeriesShelf {

    private const val TAG = "BitChord"
    private const val FILE = "shelf-likes.json"
    /** Long enough for the tab to be drawn before the likes are counted. */
    private const val COUNT_AFTER_MS = 1_200L

    /** [all]: by name; [top]: the same ones, the most liked first. */
    class Shelf(val all: List<SeriesCard>, val top: List<SeriesCard>)

    private val _shelf = MutableStateFlow(Shelf(emptyList(), emptyList()))
    val shelf: StateFlow<Shelf> = _shelf

    /** An index entry before its likes: [songs] breaks the ties between series liked as much. */
    private class Row(val key: String, val title: String, val image: String?, val songs: Int)

    @Volatile private var kept: File? = null
    /** "anime/pokemon" → liked songs. */
    @Volatile private var likes: Map<String, Int> = emptyMap()
    @Volatile private var countedFor: Any? = null
    private val lock = Mutex()

    fun init(context: Context) {
        kept = File(context.filesDir, "series_catalog/$FILE")
    }

    /**
     * Brings the shelf up to date: what the phone has at once, then what changed in pCloud
     * (asked at most every couple of minutes), then the likes.
     */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (_shelf.value.all.isEmpty()) likes = readKept()
            publish()
            runCatching { if (CatalogStore.isV3) SeriesCatalog.warmUp() else SeriesCatalog.refresh() }
            publish()
            delay(COUNT_AFTER_MS)
            if (count()) publish()
        }
    }

    private fun publish() {
        val rows = rows()
        if (rows.isEmpty()) return
        val next = arrange(rows.map {
            SeriesCard(
                SeriesCatalog.PREFIX + it.key, it.title, it.image, letterOf(it.title), likes[it.key] ?: 0,
                background = SeriesDisplay.backgroundUrl(it.key), logo = SeriesDisplay.logoUrl(it.key),
            )
        }, rows.map { it.songs })
        if (next.all != _shelf.value.all || next.top != _shelf.value.top) _shelf.value = next
    }

    private fun rows(): List<Row> = listOf("anime", "games").flatMap { kind ->
        val items = CatalogStore.localJson("$kind-index.json")?.optJSONArray("items") ?: return@flatMap emptyList()
        // Those made in the app, not in the catalog yet, have a page too.
        val made = SeriesEdits.created(kind)
        ((0 until items.length()).mapNotNull { items.optJSONObject(it) } + made).mapNotNull { o ->
            val id = text(o, "id") ?: return@mapNotNull null
            // Listed but with no page yet: nothing to open.
            if (o !in made && !CatalogStore.has("$kind/$id/page.json")) return@mapNotNull null
            val names = o.optJSONObject("names")
            val title = SeriesDisplay.titleOf(id) ?: names?.let { text(it, "en") ?: text(it, "canonical") } ?: id
            val counts = o.optJSONObject("counts")
            val songs = counts?.keys()?.asSequence()?.filter { it != "videos" && !it.startsWith("dubs") }?.sumOf { counts.optInt(it) } ?: 0
            Row("$kind/$id", title, SeriesDisplay.iconUrl(id) ?: SeriesCatalog.anyUrl(text(o, "cover") ?: text(o, "logo")), songs)
        }
    }.distinctBy { it.key }

    private fun text(o: JSONObject, k: String): String? = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotBlank() }

    // ── Order ──────────────────────────────────────────────────────────────

    /** [songs] goes with [cards], one for each. */
    internal fun arrange(cards: List<SeriesCard>, songs: List<Int>): Shelf {
        val collator = Collator.getInstance(Locale.ROOT).apply { strength = Collator.PRIMARY }
        val keys = cards.associate { it.browseId to collator.getCollationKey(nameKey(it.title)) }
        val byName = compareBy<SeriesCard> { it.letter != OTHER }.thenBy { it.letter }.thenBy { keys.getValue(it.browseId) }.thenBy { it.browseId }
        val size = cards.indices.associate { cards[it].browseId to songs[it] }
        val all = cards.sortedWith(byName)
        return Shelf(all, all.sortedWith(compareByDescending<SeriesCard> { it.likes }.thenByDescending { size.getValue(it.browseId) }))
    }

    internal const val OTHER = '#'

    /** The name without what comes before its first letter or number (".hack", "¡…"). */
    private fun nameKey(title: String): String = title.dropWhile { !it.isLetterOrDigit() }.ifEmpty { title }

    /** The letter [title] is filed under, without its accent; '#' for a number or another script. */
    internal fun letterOf(title: String): Char =
        Normalizer.normalize(nameKey(title).take(1), Normalizer.Form.NFKD).firstOrNull()?.uppercaseChar()?.takeIf { it in 'A'..'Z' } ?: OTHER

    // ── Likes ──────────────────────────────────────────────────────────────

    /** Counts the likes of each series again when they changed. True when it did. */
    private suspend fun count(): Boolean {
        runCatching { LikeBook.read() }
        val youTube = LikedMusicCache.likedIds.value
        val here = LocalLikes.liked.value.keys
        // Not read yet (or not signed in): the last count stays.
        if (youTube.isEmpty() && here.isEmpty()) return false
        val listed = CatalogStore.json("folders.json")?.optJSONObject("folders") ?: return false
        val now = listOf(youTube, here, LibraryLinks.version.value, listed.length(), AppSettings.meteredConnection.value == false)
        if (now == countedFor) return false
        val started = System.currentTimeMillis()
        val folders = HashMap<String, String>(listed.length() * 2)
        listed.keys().forEach { f ->
            val o = listed.optJSONObject(f) ?: return@forEach
            val id = text(o, "id") ?: return@forEach
            folders[nfc(f).trimEnd('/')] = (kindOf(o.optString("type")) ?: return@forEach) + "/" + id
        }
        val counts = HashMap<String, Int>()
        val counted = HashSet<String>()
        val elsewhere = ArrayList<String>()
        for (id in youTube + here) {
            if (!LocalLikes.hasLike(id)) continue
            val rec = LibraryLinks.recFor(id)
            // Two liked copies of one recording are one like.
            if (!counted.add(rec?.id ?: id)) continue
            val paths = if (rec != null) listOf(rec.file) + rec.also else listOfNotNull(pathOf(id))
            val series = seriesOf(paths, folders)
            series.forEach { counts.merge(it, 1, Int::plus) }
            if (series.isEmpty() && LocalLikes.isYouTubeId(id)) elsewhere += id
        }
        for ((first, ids) in elsewhere.groupBy { it.first().lowercaseChar() }) {
            val path = "videos/$first.json"
            if (!CatalogStore.has(path)) continue
            // Fetched only on Wi-Fi; on data, what the phone already has.
            val shard = (if (AppSettings.meteredConnection.value == false) CatalogStore.json(path) else CatalogStore.localJson(path)) ?: continue
            for (id in ids) {
                val e = shard.optJSONObject(id) ?: continue
                val kind = kindOf(e.optString("type").ifBlank { e.optString("kind") }) ?: continue
                counts.merge("$kind/${text(e, "series") ?: continue}", 1, Int::plus)
            }
        }
        likes = counts
        countedFor = now
        runCatching { kept?.writeText(JSONObject(counts as Map<*, *>).toString()) }
        TrackLog.d(TAG, "series shelf: ${counts.values.sum()} likes in ${counts.size} series, of ${counted.size} liked songs, in ${System.currentTimeMillis() - started} ms")
        return true
    }

    /** The series whose folder holds any of [paths] (relative to Biblioteca): the deepest folder of each. */
    internal fun seriesOf(paths: List<String>, folders: Map<String, String>): Set<String> = paths.mapNotNullTo(LinkedHashSet()) { p ->
        var dir = nfc(p).trimStart('/').substringBeforeLast('/', "")
        while (dir.isNotEmpty()) {
            folders[dir]?.let { return@mapNotNullTo it }
            dir = dir.substringBeforeLast('/', "")
        }
        null
    }

    private fun pathOf(id: String): String? =
        if (WebDavConfig.isWebDavId(id)) LibraryRoot.relative("/" + WebDavConfig.pathKey(id).removePrefix("w:")) else null

    private fun kindOf(type: String): String? = when (type.lowercase()) {
        "game", "games" -> "games"
        "anime", "series" -> "anime"
        else -> null
    }

    private fun nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)

    private fun readKept(): Map<String, Int> = runCatching {
        val o = JSONObject(kept!!.readText())
        o.keys().asSequence().associateWith { o.optInt(it) }
    }.getOrDefault(emptyMap())
}
