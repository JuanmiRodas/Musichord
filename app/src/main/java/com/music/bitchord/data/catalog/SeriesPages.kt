package com.music.bitchord.data.catalog

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.canvas.AppleArtistArt
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

/**
 * BitChord Audio: a series, game or artist page of the catalog ([SeriesCatalog]) turned into
 * what the app's pages show: the header (background, logo, colours, an opening in a loop),
 * the shelves in the spec's order (openings, endings, movies…) and every song on them as
 * one list to play.
 *
 * A song plays from your library when the page names its file and that file is there,
 * else from YouTube Music when the page gives its id; one with neither is left out (and
 * counted in the log). Fields are read under the names CATALOG_SPEC.md uses and a few
 * likely others, since the format is still settling.
 */
object SeriesPages {

    private const val TAG = "BitChord"

    class HeroVideo(val videoId: String, val startWindowSec: IntRange?, val creditless: Boolean, val title: String?)

    class Built(
        val title: String,
        val subtitle: String,
        val description: String?,
        val art: AppleArtistArt?,
        val videos: List<HeroVideo>,
        val wifiOnly: Boolean,
        val songs: List<Song>,
        val sections: List<HomeShelf>,
    )

    /** The shelves of a series page, in the spec's order; others follow as found. */
    private val ORDER = listOf(
        "openings", "endings", "movies", "insertAndOther", "albumsAndSingles", "singles", "albums",
        "soundtracks", "characterSongs", "localizedVersions", "games", "videos",
    )

    fun build(entry: SeriesCatalog.Entry?, kind: String, slug: String, o: JSONObject, label: (String) -> String): Built {
        val title = SeriesDisplay.titleOf(slug) ?: listOf("title", "name", "displayName").firstNotNullOfOrNull { o.optString(it).takeIf(String::isNotBlank) }
            ?: entry?.title ?: slug
        val native = o.optJSONObject("names")?.let { n -> listOf("ja", "japanese", "native").firstNotNullOfOrNull { n.optString(it).takeIf(String::isNotBlank) } }
            ?: o.optString("titleJapanese").takeIf { it.isNotBlank() }
        val years = o.optString("years").ifBlank { o.optString("year") }.takeIf { it.isNotBlank() && it != "null" }
        val subtitle = listOfNotNull(native?.takeIf { it != title }, label("kind:$kind"), years).joinToString(" · ")
        val description = listOf("description", "about", "summary").firstNotNullOfOrNull { o.optString(it).takeIf(String::isNotBlank) }

        val hero = o.optJSONObject("hero")
        val art = hero?.let(::artOf)
        val rotation = hero?.optJSONObject("videoRotation")
        val videos = hero?.optJSONArray("videos").objects().mapNotNull { v ->
            val id = v.optString("videoId").ifBlank { v.optString("youtubeId") }.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val window = v.optJSONArray("startWindowSec")?.let { w ->
                if (w.length() >= 2) w.optInt(0)..maxOf(w.optInt(0), w.optInt(1)) else null
            }
            HeroVideo(id, window, v.optBoolean("isCreditless", false), v.optString("title").takeIf { it.isNotBlank() })
        }

        val shelvesRoot = o.optJSONObject("shelves") ?: o
        val keys = (ORDER + shelvesRoot.keys().asSequence().toList()).distinct()
        val library = libraryIndex()
        val sections = ArrayList<HomeShelf>()
        val songs = LinkedHashMap<String, Song>()
        var missing = 0
        for (k in keys) {
            if (k == "hero" || k == "names") continue
            val items = itemsOf(shelvesRoot.opt(k)) ?: continue
            if (items.isEmpty()) continue
            val shelfSongs = ArrayList<ShelfItem>()
            val shelfBrowse = ArrayList<ShelfItem>()
            for (it in items) {
                val browseId = it.optString("ytmBrowseId").ifBlank { it.optString("browseId") }.takeIf { b -> b.isNotBlank() }
                val song = songOf(it, title, library)
                when {
                    song != null -> {
                        songs.putIfAbsent(song.videoId, song)
                        shelfSongs += ShelfItem(song.title, song.artist, song.thumbnailUrl, song.videoId, null)
                    }
                    browseId != null -> shelfBrowse += ShelfItem(
                        it.optString("title").ifBlank { it.optString("name") }, it.optString("artist").ifBlank { it.optString("year") },
                        SeriesCatalog.assetUrl(it.optString("coverFile").ifBlank { it.optString("cover") }), null, browseId,
                    )
                    else -> missing++
                }
            }
            val name = label("shelf:$k").ifBlank { k }
            if (shelfSongs.isNotEmpty()) sections += HomeShelf(name, shelfSongs, layout = ShelfLayout.LIST)
            if (shelfBrowse.isNotEmpty()) sections += HomeShelf(if (shelfSongs.isEmpty()) name else "$name · ${label("albums")}", shelfBrowse)
        }
        TrackLog.d(TAG, "series page '$title': ${songs.size} songs on ${sections.size} shelves" +
            (if (missing > 0) ", $missing with neither a file of yours nor a YouTube Music id" else "") +
            ", ${videos.size} openings for the header")
        return Built(
            title = title,
            subtitle = subtitle,
            description = description,
            art = art,
            // Creditless first (the spec's preferCreditless); any opening when none is.
            videos = videos.filter { it.creditless }.ifEmpty { videos },
            wifiOnly = rotation?.optBoolean("wifiOnly", true) ?: true,
            songs = songs.values.toList(),
            sections = sections,
        )
    }

    private fun artOf(h: JSONObject): AppleArtistArt? {
        val background = SeriesCatalog.assetUrl(h.optString("backgroundFile")) ?: h.optString("heroUrl").takeIf { it.isNotBlank() }
            ?: SeriesCatalog.assetUrl(h.optString("posterFile")) ?: return null
        val logo = SeriesCatalog.assetUrl(h.optString("logoFile")) ?: h.optString("logoUrl").takeIf { it.isNotBlank() }
        val colors = h.optJSONObject("colors")
        val bg = colors?.optInt("background", 0xFF000000.toInt()) ?: 0xFF000000.toInt()
        val accent = colors?.optInt("accent", 0) ?: 0
        val keyColor = colors?.takeIf { it.has("keyColor") }?.optInt("keyColor")
        return AppleArtistArt(
            heroUrl = background,
            logoUrl = logo,
            logoAspect = h.optDouble("logoAspect", 2.5).toFloat().takeIf { it > 0f } ?: 2.5f,
            videoUrl = null,
            background = bg,
            accent = accent,
            keyColor = keyColor,
            keyed = colors != null,
        )
    }

    /** A shelf's items: a list, or an object holding one ("items", "tracks"), or groups of them. */
    private fun itemsOf(node: Any?): List<JSONObject>? = when (node) {
        is JSONArray -> {
            val objs = node.objects()
            // A list of groups ({"title": "Season 1", "items": [...]}) is flattened in order.
            if (objs.isNotEmpty() && objs.all { g -> g.optJSONArray("items") != null || g.optJSONArray("tracks") != null }) {
                objs.flatMap { g -> (g.optJSONArray("items") ?: g.optJSONArray("tracks")).objects() }
            } else objs.takeIf { it.isNotEmpty() && it.any(::looksLikeSong) }
        }
        is JSONObject -> (node.optJSONArray("items") ?: node.optJSONArray("tracks"))?.let(::itemsOf)
        else -> null
    }

    private fun looksLikeSong(o: JSONObject) = o.has("title") || o.has("path") || o.has("ytmVideoId") || o.has("videoId") || o.has("name")

    private fun songOf(o: JSONObject, series: String, library: Map<String, Song>): Song? {
        val title = o.optString("title").ifBlank { o.optString("titleRomaji") }.ifBlank { o.optString("name") }.takeIf { it.isNotBlank() } ?: return null
        val artist = o.optString("artist").ifBlank { o.optString("artistRomaji") }.ifBlank { o.optString("seiyuu") }
        val cover = SeriesCatalog.assetUrl(o.optString("coverFile").ifBlank { o.optString("cover") }.ifBlank { o.optString("coverPoster") })
        val path = o.optString("path").ifBlank { o.optString("file") }.takeIf { it.isNotBlank() }
        val album = o.optString("album").takeIf { it.isNotBlank() } ?: series
        if (path != null) {
            library[pathKey(path)]?.let { return it.copy(title = title, artist = artist.ifBlank { it.artist }, albumName = it.albumName ?: album) }
        }
        val yt = o.optString("ytmVideoId").ifBlank { o.optString("ytm_video_id") }.ifBlank { o.optString("videoId") }.takeIf { it.length == 11 }
        if (yt != null) {
            return Song(videoId = yt, title = title, artist = artist, thumbnailUrl = cover ?: "https://i.ytimg.com/vi/$yt/hqdefault.jpg", albumName = album)
        }
        // A file of yours the library hasn't listed yet: played from its address.
        if (path != null) {
            val url = SeriesCatalog.libraryFileUrl(path) ?: return null
            return WebDavConfig.songFor(url, album).copy(title = title, artist = artist, thumbnailUrl = cover)
        }
        return null
    }

    /** Your pCloud files by their path inside the library ("Pokémon/Openings/…"), names compared in NFC. */
    private fun libraryIndex(): Map<String, Song> {
        val root = SeriesCatalog.libraryUrl() ?: return emptyMap()
        val rootPath = runCatching { java.net.URI(root.replace(" ", "%20")).path }.getOrNull() ?: return emptyMap()
        val out = HashMap<String, Song>()
        for (s in runCatching { WebDavRepository.library() }.getOrDefault(emptyList())) {
            val url = WebDavConfig.fileUrlOf(s.videoId) ?: continue
            val path = runCatching { android.net.Uri.decode(java.net.URI(url.replace(" ", "%20")).rawPath) }.getOrNull() ?: continue
            if (!path.startsWith(android.net.Uri.decode(rootPath))) continue
            out[pathKey(path.removePrefix(android.net.Uri.decode(rootPath)))] = s
        }
        return out
    }

    private fun pathKey(p: String) = Normalizer.normalize(p.trim().trimStart('/'), Normalizer.Form.NFC).lowercase()

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
}
