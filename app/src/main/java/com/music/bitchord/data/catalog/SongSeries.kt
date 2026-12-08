package com.music.bitchord.data.catalog

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the series a song belongs to, for the button at the top right of the player.
 *
 * First the series' own mapping ([SeriesMappings]: by YouTube Music video, BITCHORD_ID or
 * path). When it doesn't list the song: a song read from a series page ([CatalogSongs]); a YouTube Music song
 * listed in the catalog's `videos/<first letter>.json`; a file of your library inside a
 * series' own folder of Biblioteca ("Pokémon/…"), as the series' cover in `anime-index.json`
 * names it.
 */
object SongSeries {

    /** [page]: the series page to open ("series:anime/pokemon"); [title]: its name. */
    data class Tag(val page: String, val title: String)

    private class Box(val tag: Tag?)
    private val cache = ConcurrentHashMap<String, Box>()
    @Volatile private var folders: Map<String, String>? = null
    @Volatile private var foldersOf: Int = 0

    /** Set by the activity: closes the player and opens the page. */
    @Volatile var open: ((Tag) -> Unit)? = null
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    suspend fun of(song: Song): Tag? = withContext(Dispatchers.IO) {
        if (!CatalogStore.isV3) return@withContext null
        cache[song.videoId]?.let { return@withContext it.tag }
        scope.launch { runCatching { SeriesMappings.refresh() } }
        val key = SeriesMappings.seriesOf(song)
            ?: CatalogSongs.seriesOf(song.videoId) ?: ytm(song.videoId) ?: folder(song.videoId)
        val tag = key?.let { k ->
            val page = SeriesCatalog.PREFIX + k
            Tag(page, SeriesCatalog.entryOf(page)?.title ?: k.substringAfter('/'))
        }
        // Only what was found is kept: a song not known yet may be read from a page later.
        if (tag != null) {
            if (cache.size > 2000) cache.clear()
            cache[song.videoId] = Box(tag)
        }
        tag
    }

    private suspend fun ytm(id: String): String? {
        if (id.length != 11 || ':' in id) return null
        val path = "videos/${id.first().lowercaseChar()}.json"
        if (!CatalogStore.has(path)) return null
        val e = CatalogStore.json(path)?.optJSONObject(id) ?: return null
        val series = e.optString("series").takeIf { it.isNotBlank() } ?: return null
        val kind = when (e.optString("kind").ifBlank { e.optString("type") }) {
            "game", "games" -> "games"
            else -> "anime"
        }
        return "$kind/$series"
    }

    private fun folder(id: String): String? {
        val url = WebDavConfig.fileUrlOf(id) ?: return null
        val root = SeriesCatalog.libraryUrl() ?: return null
        val rootPath = pathOf(root) ?: return null
        val path = pathOf(url) ?: return null
        if (!path.startsWith(rootPath)) return null
        val top = path.removePrefix(rootPath).trimStart('/').substringBefore('/').takeIf { it.isNotBlank() } ?: return null
        return folderMap()[key(top)]
    }

    /** A series' top folder in Biblioteca → "anime/<id>", from where each series' cover is. */
    private fun folderMap(): Map<String, String> {
        val index = CatalogStore.localJson("anime-index.json") ?: return emptyMap()
        val items = index.optJSONArray("items") ?: return emptyMap()
        folders?.takeIf { foldersOf == items.length() }?.let { return it }
        val out = HashMap<String, String>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            val cover = item.optString("cover")
            if (cover.isBlank() || cover.startsWith("covers/") || cover.startsWith("assets/") || '/' !in cover) continue
            out.putIfAbsent(key(cover.substringBefore('/')), "anime/$id")
        }
        folders = out
        foldersOf = items.length()
        return out
    }

    private fun pathOf(url: String): String? =
        runCatching { android.net.Uri.decode(java.net.URI(url.replace(" ", "%20")).rawPath) }.getOrNull()
            ?.let { Normalizer.normalize(it, Normalizer.Form.NFC) }

    private fun key(s: String) = Normalizer.normalize(s.trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)
}
