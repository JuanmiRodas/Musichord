package com.music.bitchord.data.catalog

import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteTagStore
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the series a song belongs to, for the button at the top right of the player
 * (SERIES_PAGES_SPEC.md §7, "Canción → serie"). The catalog is the only source, in this order:
 *
 * 1. A file of the library: its BITCHORD_ID (as read from its tags) in `recs/<1st char>.json`,
 *    which gives the series and where the song is listed (`in`: section, slot, season).
 * 2. Its tags not read yet: the path under Biblioteca (NFC), its sha1, and
 *    `paths/<1st hex char>.json` gives the id; then as 1.
 * 3. A YouTube Music song: `videos/<1st char>.json`.
 * 4. `folders.json` (a folder of Biblioteca → its series).
 * 5. The file of yours the library's links say it is the same recording as: as 1, 2 and 4.
 * 6. Last of all, the series page that listed it, when it was read since the app opened.
 *
 * Each of those files is small and listed in the manifest: only the one needed is fetched,
 * and fetched again only when its sha1 changes ([CatalogStore]).
 */
object SongSeries {

    /**
     * [page]: the series page to open ("series:anime/pokemon"); [title]: its name; [section],
     * [show], [slot] and [rec]: where the song is listed in it, to open the page right there.
     */
    data class Tag(
        val page: String,
        val title: String,
        val section: String? = null,
        val show: String? = null,
        val slot: String? = null,
        val rec: String? = null,
    )

    private val cache = ConcurrentHashMap<String, Tag>()

    /** [song]'s series as found already (no look-up). */
    fun cached(song: Song): Tag? = cache[song.videoId]

    /** [videoId] was put somewhere else: looked for again the next time. */
    fun forget(videoId: String) { cache.remove(videoId) }

    /** Set by the activity: closes the player and opens the page. */
    @Volatile var open: ((Tag) -> Unit)? = null

    suspend fun of(song: Song): Tag? = withContext(Dispatchers.IO) {
        if (!CatalogStore.isV3) return@withContext null
        // Put on a page here, by hand: that one, whatever the catalog says until it has it too.
        SeriesEdits.placeOf(song.videoId)?.let { (series, place) ->
            return@withContext tag(series, place.section, place.show, place.slot, place.entry.optJSONObject("song")?.optString("rec"))
        }
        cache[song.videoId]?.let { return@withContext it.copy(title = SeriesCatalog.entryOf(it.page)?.title ?: it.title) }
        val url = WebDavConfig.fileUrlOf(song.videoId)
        val tag = find(
            own = url?.let { u -> Copy(RemoteTagStore.bitchordIdOf(u), listOfNotNull(libraryPath(u))) },
            // YouTube Music's copy of a catalog song: by the catalog's index, else by a page read already.
            listed = { if (url != null) null else ytm(song.videoId) ?: CatalogSongs.recOfYtm(song.videoId)?.let { rec(it) } },
            linked = { linkedCopy(song) },
            byId = ::rec,
            idOfPath = ::idOfPath,
            byFolder = ::folder,
        ) ?: SeriesEdits.pageWith(song.videoId)?.let { (series, place) -> tag(series, place.section, place.show, place.slot, place.entry.optJSONObject("song")?.optString("rec")) }
            ?: listedBy(song.videoId)
        // Only what was found is kept: the catalog may list the song after its next sync.
        if (tag != null) {
            if (cache.size > 2000) cache.clear()
            cache[song.videoId] = tag
        }
        tag
    }

    /** A file of yours as the catalog's indexes know it: its BITCHORD_ID and every place in Biblioteca it is in. */
    internal class Copy(val id: String?, val paths: List<String>)

    /**
     * The first answer there is: the song's [own] file, what the catalog lists it as ([listed]), and
     * the file of yours it is the same recording as ([linked]). The catalog gives a recording one
     * YouTube Music song; the others you have or play of it (another album's, a compilation's) are
     * only in the library's links, and showed no series though their file is in its folder.
     */
    internal suspend fun <T : Any> find(
        own: Copy?,
        listed: suspend () -> T?,
        linked: () -> Copy?,
        byId: suspend (String) -> T?,
        idOfPath: suspend (String) -> String?,
        byFolder: suspend (String) -> T?,
    ): T? {
        suspend fun of(c: Copy): T? = c.id?.let { byId(it) }
            ?: c.paths.firstNotNullOfOrNull { p -> idOfPath(p)?.takeIf { it != c.id }?.let { byId(it) } }
            ?: c.paths.firstNotNullOfOrNull { byFolder(it) }
        return own?.let { of(it) } ?: listed() ?: linked()?.let { of(it) }
    }

    /** The recording of yours [song] is, by the library's links: never one it is a cover or another version of. */
    private fun linkedCopy(song: Song): Copy? {
        val r = LibraryLinks.recFor(song.videoId) ?: return null
        // Asked with no name (an upload whose singer isn't known): only one heard to be the same.
        if (song.title.isBlank() && song.videoId !in r.sure && !WebDavConfig.isWebDavId(song.videoId)) return null
        if (LibraryLinks.libraryFileFor(song.videoId, song) == null) return null
        return Copy(r.id, (listOf(r.file) + r.also).map(::nfc))
    }

    /** recs/<1st char>.json: the series of the song [id] (a BITCHORD_ID) and where it's listed. */
    private suspend fun rec(id: String): Tag? {
        val bare = id.removePrefix("bc:").trim().lowercase()
        if (bare.isEmpty()) return null
        val o = shard("recs/${bare.first()}.json")?.optJSONObject(bare) ?: return null
        val series = o.optString("series").takeIf { it.isNotBlank() } ?: return null
        // BitChord Audio: only a series or a game has a page to open — an artist's song has no button.
        val kind = kindOf(o.optString("type")) ?: return null
        val ins = o.optJSONArray("in")
        val places = (0 until (ins?.length() ?: 0)).mapNotNull { ins?.optJSONObject(it) }
            .filter { it.optString("series").ifBlank { series } == series }
        // A song's own place on the page (an opening with its OP number) before the album it's on.
        val at = places.firstOrNull { it.optString("slot").isNotBlank() }
            ?: places.firstOrNull { it.optString("section") != "album" }
        return tag(
            "$kind/$series",
            section = at?.optString("section")?.takeIf { it.isNotBlank() && it != "album" },
            show = at?.optString("show")?.takeIf { it.isNotBlank() },
            slot = at?.optString("slot")?.takeIf { it.isNotBlank() },
            rec = "bc:$bare",
        )
    }

    /**
     * The song [rec] ("bc:…") is, from your library: its path in `recs/` made the file's address.
     * For a video of a series page whose song no tab read yet.
     */
    suspend fun songOfRec(rec: String): Song? = withContext(Dispatchers.IO) {
        CatalogSongs.songOfRec(rec)?.let { return@withContext it }
        val bare = rec.removePrefix("bc:").trim().lowercase()
        if (bare.isEmpty()) return@withContext null
        val path = shard("recs/${bare.first()}.json")?.optJSONObject(bare)?.optString("path")?.takeIf { it.isNotBlank() }
            ?: return@withContext null
        val url = SeriesCatalog.libraryFileUrl(path) ?: return@withContext null
        WebDavConfig.songFor(url, null)
    }

    /** paths/<1st hex char of sha1(path)>.json: the BITCHORD_ID of the file at [path]. */
    private suspend fun idOfPath(path: String): String? {
        val sha = MessageDigest.getInstance("SHA-1").digest(path.toByteArray(Charsets.UTF_8))
        val first = "%02x".format(sha[0]).first()
        return shard("paths/$first.json")?.optString(path)?.takeIf { it.isNotBlank() }
    }

    /** videos/<1st char>.json: a YouTube Music song the catalog lists. */
    private suspend fun ytm(id: String): Tag? {
        if (id.length != 11 || ':' in id) return null
        val e = shard("videos/${id.first().lowercaseChar()}.json")?.optJSONObject(id) ?: return null
        val series = e.optString("series").takeIf { it.isNotBlank() } ?: return null
        // The song it stands for, when the catalog has it: the page opens right on it.
        val section = e.optString("section").takeIf { it.isNotBlank() && it != "album" }
        // `recs/` has the songs of the library only. One that is just on YouTube Music isn't in it:
        // this entry is all there is about it, and says its series itself.
        val rec = e.optString("rec").takeIf { it.isNotBlank() }
        if (rec != null && isLibraryRec(rec)) {
            rec(rec)?.let { return if (it.section == null) it.copy(section = section) else it }
        }
        val kind = kindOf(e.optString("type").ifBlank { e.optString("kind") }) ?: return null
        // An artist's song (discography) has no series page.
        if (!CatalogStore.has("$kind/$series/page.json")) return null
        return tag("$kind/$series", section = section, rec = rec?.let { pageRec(it, id) })
    }

    /** Whether [rec] is a file of the library ("bc:…"), not a song only YouTube Music has ("ytm:…", "y:…"). */
    internal fun isLibraryRec(rec: String): Boolean = rec.substringBefore(':', "bc").trim().lowercase() == "bc"

    /** [rec] as the pages write it: `videos/` shortens "ytm:…" to "y:…" in places. [id]: YouTube's id. */
    internal fun pageRec(rec: String, id: String): String = if (isLibraryRec(rec)) rec else "ytm:$id"

    /** The series page that listed [mediaId], for a song the indexes don't have (yet). */
    private fun listedBy(mediaId: String): Tag? =
        CatalogSongs.pageOf(mediaId)?.let { tag(it, rec = CatalogSongs.recOf(mediaId)) }

    /** folders.json, last of all: the deepest folder of Biblioteca holding [path]. */
    private suspend fun folder(path: String): Tag? {
        val folders = shard("folders.json")?.optJSONObject("folders") ?: return null
        var best: String? = null
        folders.keys().forEach { f ->
            val k = nfc(f).trimEnd('/')
            if (path.startsWith("$k/") && (best == null || k.length > best!!.length)) best = f
        }
        val o = best?.let { folders.optJSONObject(it) } ?: return null
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        return tag("${kindOf(o.optString("type")) ?: return null}/$id")
    }

    /** The folders of Biblioteca that hold the series page [page]'s music, the uppermost first. */
    suspend fun foldersOf(page: String): List<String> = withContext(Dispatchers.IO) {
        val folders = shard("folders.json")?.optJSONObject("folders") ?: return@withContext emptyList()
        folders.keys().asSequence().filter { f ->
            val o = folders.optJSONObject(f)
            o != null && SeriesCatalog.PREFIX + kindOf(o.optString("type")) + "/" + o.optString("id") == page
        }.map { nfc(it).trim('/') }.sortedBy { f -> f.count { it == '/' } }.toList()
    }

    /** The page [key] ("anime/one-piece") and no place in it. */
    internal fun page(key: String): Tag = tag(key)

    private fun tag(key: String, section: String? = null, show: String? = null, slot: String? = null, rec: String? = null): Tag {
        val page = SeriesCatalog.PREFIX + key
        return Tag(page, SeriesCatalog.entryOf(page)?.title ?: key.substringAfter('/'), section, show, slot, rec)
    }

    private suspend fun shard(path: String): JSONObject? =
        if (CatalogStore.has(path)) CatalogStore.json(path) else null

    /** The file's path under Biblioteca, in NFC ("Pokémon/Singles/…/01 - ….m4a"). */
    private fun libraryPath(url: String): String? {
        val root = SeriesCatalog.libraryUrl()?.let(::pathOf) ?: return null
        val path = pathOf(url)?.takeIf { it.startsWith(root) } ?: return null
        return path.removePrefix(root).trimStart('/').takeIf { it.isNotBlank() }
    }

    private fun pathOf(url: String): String? =
        runCatching { android.net.Uri.decode(java.net.URI(url.replace(" ", "%20")).rawPath) }.getOrNull()?.let(::nfc)

    private fun nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)

    /** The page kind of a catalog type; null for an artist (or anything that isn't a series or a game). */
    private fun kindOf(type: String): String? = when (type.lowercase()) {
        "game", "games" -> "games"
        "anime", "series", "" -> "anime"
        else -> null
    }
}
