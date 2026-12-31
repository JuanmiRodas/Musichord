package com.music.bitchord.data.catalog

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: every release of the catalog a song is on — its single, the album, the
 * soundtrack, a compilation — for the player's album button and the song's "Appears on".
 *
 * "The same song" is the very same recording ([CatalogTakes]): the same work sung by somebody else,
 * recorded again, instrumental or dubbed is a song of its own. The releases of a
 * series are read from its `albums/` files once per run (each kept by [CatalogStore]).
 */
object CatalogAlbums {

    data class Release(
        /** The series page: "series:anime/pokemon". */
        val page: String,
        val id: String,
        val title: String,
        val date: String?,
        val type: String?,
        val cover: String?,
    ) {
        val browseId: String get() = "$page#album/$id"
    }

    private class Index(val byKey: Map<String, List<CatalogTakes.Take>>, val keyOfRec: Map<String, String>)

    private val indexes = ConcurrentHashMap<String, Index>()
    private val lock = Mutex()

    private val TYPE_ORDER = listOf("single", "album", "soundtrack", "compilation")

    /** [song]'s releases in the catalog, first out first; empty when it isn't a catalog song. */
    suspend fun of(song: Song): List<Release> = withContext(Dispatchers.IO) {
        val rec = CatalogSongs.recOf(song.videoId) ?: SongSeries.cached(song)?.rec ?: runCatching { SongSeries.of(song)?.rec }.getOrNull()
            ?: return@withContext emptyList()
        val tag = SongSeries.cached(song) ?: runCatching { SongSeries.of(song) }.getOrNull() ?: return@withContext emptyList()
        val page = tag.page.removePrefix(SeriesCatalog.PREFIX)
        val index = index(page) ?: return@withContext emptyList()
        val id = rec.removePrefix("bc:").lowercase()
        val key = index.keyOfRec[id] ?: return@withContext emptyList()
        CatalogTakes.releasesOf(id, index.byKey[key].orEmpty()).sortedWith(
            compareBy<Release> { it.date ?: "9999" }.thenBy { TYPE_ORDER.indexOf(it.type).let { i -> if (i < 0) 99 else i } },
        )
    }

    /** Where [song] first came out: its earliest release (a single before the album with it). */
    suspend fun originalOf(song: Song): Release? = of(song).firstOrNull()

    /** Whether [song] is known as a catalog song without asking anything. */
    fun known(song: Song): Boolean = CatalogSongs.recOf(song.videoId) != null || SongSeries.cached(song) != null

    private suspend fun index(page: String): Index? {
        indexes[page]?.let { return it }
        return lock.withLock {
            indexes[page]?.let { return@withLock it }
            val files = CatalogStore.paths("$page/albums/").filter { it.count { c -> c == '/' } == 3 }
            if (files.isEmpty()) return@withLock null
            val byKey = HashMap<String, MutableList<CatalogTakes.Take>>()
            val keyOfRec = HashMap<String, String>()
            for (file in files) {
                val o = CatalogStore.json(file) ?: continue
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
                val (title, _) = SeriesV3.names(o.optJSONObject("names"), o.optString("title").ifBlank { id })
                val release = Release(
                    SeriesCatalog.PREFIX + page, id, title,
                    o.optString("date").takeIf { it.isNotBlank() }, o.optString("type").takeIf { it.isNotBlank() },
                    SeriesCatalog.anyUrl(o.optString("cover").takeIf { it.isNotBlank() }),
                )
                val tracks = ArrayList<JSONObject>()
                o.optJSONArray("tracks").objects(tracks)
                o.optJSONArray("parts")?.let { parts ->
                    for (i in 0 until parts.length()) CatalogStore.json("$page/${parts.optString(i)}")?.optJSONArray("tracks").objects(tracks)
                }
                for (t in tracks) {
                    val work = t.optString("work").takeIf { it.isNotBlank() } ?: continue
                    val key = work + "|" + t.optString("version") + "|" + t.optString("lang")
                    val rec = t.optString("rec").takeIf { it.isNotBlank() }?.removePrefix("bc:")?.lowercase()
                    byKey.getOrPut(key) { ArrayList() } += CatalogTakes.Take(
                        key, rec, t.optJSONObject("ytm")?.optString("videoId")?.takeIf { it.isNotBlank() && it != "null" },
                        SeriesV3.names(t.optJSONObject("names"), t.optString("title")).first, SeriesV3.artistOf(t),
                        t.optDouble("seconds", 0.0).takeIf { it > 0 }, release,
                    )
                    if (rec != null) keyOfRec[rec] = key
                }
            }
            TrackLog.d("BitChord", "catalog albums of $page: ${files.size} releases, ${byKey.size} songs")
            Index(byKey, keyOfRec).also { indexes[page] = it }
        }
    }

    private fun JSONArray?.objects(into: MutableList<JSONObject>) {
        if (this == null) return
        for (i in 0 until length()) optJSONObject(i)?.let(into::add)
    }
}
