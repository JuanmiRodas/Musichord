package com.music.bitchord.data.catalog

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteTagStore
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * BitChord Audio: the songs each series' mapping links to it —
 * `Biblioteca/<Series>/00 - <Series> Bitchord Mapping.json`, every track with its path,
 * BITCHORD_ID and YouTube Music video — so the player knows which series a song is from.
 *
 * A mapping is several MB: it is downloaded only when pCloud lists it with another size or
 * date, read as a stream (never whole in memory) and kept here as a small index of
 * "kind<TAB>key<TAB>page" lines. The series are those of `anime-index.json` whose cover lies
 * in their own folder of Biblioteca.
 */
object SeriesMappings {

    private const val TAG = "BitChord"
    private const val EVERY_MS = 6L * 60 * 60 * 1000

    @Volatile private var dir: File? = null
    /** "y:<videoId>", "b:<BITCHORD_ID>", "p:<path in Biblioteca, NFC, lower case>" → "anime/pokemon". */
    @Volatile private var index: Map<String, String>? = null
    @Volatile private var checkedAt = 0L
    private val lock = Mutex()

    fun init(context: Context) {
        dir = File(context.filesDir, "series_catalog/mappings").apply { mkdirs() }
    }

    /** The page ("anime/pokemon") a mapping links [song] to, or null. */
    fun seriesOf(song: Song): String? {
        val map = loaded()
        if (map.isEmpty()) return null
        map["y:${song.videoId}"]?.let { return it }
        val url = WebDavConfig.fileUrlOf(song.videoId) ?: return null
        RemoteTagStore.bitchordIdOf(url)?.let { id -> map["b:$id"]?.let { return it } }
        val root = SeriesCatalog.libraryUrl()?.let(::pathOf) ?: return null
        val path = pathOf(url)?.takeIf { it.startsWith(root) } ?: return null
        return map["p:" + key(path.removePrefix(root))]
    }

    /** Asks pCloud whether a mapping changed (every few hours) and reads again those that did. */
    suspend fun refresh(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!force && checkedAt != 0L && System.currentTimeMillis() - checkedAt < EVERY_MS) return@withContext
        lock.withLock {
            val d = dir ?: return@withLock
            if (!CatalogStore.isV3) return@withLock
            checkedAt = System.currentTimeMillis()
            val user = AppSettings.webdavUsername.value
            val pass = AppSettings.webdavPassword.value
            var changed = 0
            for ((folder, page) in seriesFolders()) {
                val name = "00 - $folder Bitchord Mapping.json"
                val folderUrl = SeriesCatalog.libraryFileUrl("$folder/") ?: continue
                val entry = WebDavClient.listFiles(folderUrl, user, pass).getOrNull()
                    ?.firstOrNull { !it.isCollection && nfc(it.displayName) == nfc(name) } ?: continue
                val stamp = "${entry.size}|${entry.modified}"
                val out = File(d, page.replace('/', '_') + ".tsv")
                if (out.isFile && out.useLines { it.firstOrNull() } == "#$stamp") continue
                val tmp = File(d, "download.tmp")
                val got = WebDavClient.download(entry.url, user, pass, tmp)
                if (got.isFailure) { tmp.delete(); TrackLog.d(TAG, "series mapping: $folder couldn't be read (${got.exceptionOrNull()?.message})"); continue }
                val lines = runCatching { read(tmp, folder, page) }.getOrNull()
                tmp.delete()
                if (lines == null) { TrackLog.d(TAG, "series mapping: $folder isn't readable"); continue }
                val part = File(d, out.name + ".tmp")
                part.bufferedWriter().use { w -> w.write("#$stamp\n"); lines.forEach { w.write(it); w.write("\n") } }
                if (!part.renameTo(out)) { out.delete(); part.renameTo(out) }
                changed++
                TrackLog.d(TAG, "series mapping: $folder → $page, ${lines.size} keys")
            }
            if (changed > 0) index = null
        }
    }

    private fun loaded(): Map<String, String> {
        index?.let { return it }
        val d = dir ?: return emptyMap()
        val out = HashMap<String, String>()
        d.listFiles { f -> f.name.endsWith(".tsv") }?.forEach { f ->
            runCatching {
                f.forEachLine { line ->
                    if (line.startsWith("#")) return@forEachLine
                    val tab = line.lastIndexOf('\t')
                    if (tab > 0) out.putIfAbsent(line.substring(0, tab), line.substring(tab + 1))
                }
            }
        }
        index = out
        return out
    }

    /** The mapping's tracks as index lines, read as a stream. */
    private fun read(file: File, folder: String, page: String): List<String> {
        val out = ArrayList<String>()
        JsonReader(file.bufferedReader()).use { r ->
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() != "tracks" || r.peek() != JsonToken.BEGIN_ARRAY) { r.skipValue(); continue }
                r.beginArray()
                while (r.hasNext()) {
                    if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                    r.beginObject()
                    while (r.hasNext()) {
                        val field = r.nextName()
                        if (r.peek() != JsonToken.STRING) { r.skipValue(); continue }
                        val v = r.nextString().trim()
                        if (v.isEmpty()) continue
                        when (field) {
                            "path" -> out += "p:" + key("$folder/${v.trimStart('/')}") + "\t" + page
                            "bitchord_id" -> out += "b:$v\t$page"
                            "ytm_video_id" -> out += "y:$v\t$page"
                        }
                    }
                    r.endObject()
                }
                r.endArray()
            }
            r.endObject()
        }
        return out
    }

    /** Biblioteca's folder of each series ("Pokémon") and its page ("anime/pokemon"). */
    private fun seriesFolders(): List<Pair<String, String>> {
        val items = CatalogStore.localJson("anime-index.json")?.optJSONArray("items") ?: return emptyList()
        val out = LinkedHashMap<String, String>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            val cover = item.optString("cover")
            if (cover.isBlank() || cover.startsWith("covers/") || cover.startsWith("assets/") || '/' !in cover) continue
            out.putIfAbsent(cover.substringBefore('/'), "anime/$id")
        }
        return out.toList()
    }

    private fun pathOf(url: String): String? =
        runCatching { android.net.Uri.decode(java.net.URI(url.replace(" ", "%20")).rawPath) }.getOrNull()?.let(::nfc)

    private fun nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)
    private fun key(s: String) = nfc(s.trim().trimStart('/')).lowercase(Locale.ROOT)
}
