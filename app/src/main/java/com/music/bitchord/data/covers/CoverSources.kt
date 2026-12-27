package com.music.bitchord.data.covers

import android.content.Context
import com.music.bitchord.data.Http
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.jiosaavn.JioSaavnService
import com.music.bitchord.data.lyrics.CrossScript
import com.music.bitchord.data.lyrics.LyricsRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.names.NameSources
import com.music.bitchord.data.names.OfficialNames
import com.music.bitchord.data.remote.RemoteArtworkStore
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.JapaneseNames
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.SourceMap
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * BitChord Audio: every cover a song could have, from everywhere worth asking.
 *
 * Yours first — the cover in each of your pCloud files that is this song, the
 * pictures in their folders and the one the library's mapping gives it; the
 * YouTube Music song and its album. Then the catalogues: Apple (Japanese and US
 * storefronts — the Japanese one carries most anime and J-pop releases at full
 * size), Deezer, MusicBrainz's Cover Art Archive, Discogs (with your token: the
 * old singles nobody else has), JioSaavn and NetEase. And the web's image
 * searches. Each asked by every name by itself, in romaji and in Japanese
 * ([CoverSearch]).
 */
object CoverSources {

    /**
     * A cover on offer: where it is, which place it comes from, what it is the cover of.
     * [thumb], a small copy kept by the search itself: a shop's own picture is often refused
     * to anyone but its pages. [web]: from an image search, so of anything.
     */
    data class Cover(
        val url: String,
        val source: String,
        val detail: String = "",
        val thumb: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val web: Boolean = false,
    )

    private val http by lazy { Http.client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build() }
    private val webHttp by lazy { Http.client.newBuilder().callTimeout(20, TimeUnit.SECONDS).build() }
    private const val AGENT = "BitChordAudio/1.9 (https://github.com/JuanmiRodas/Musichord)"

    private const val TAG = "BitChord"
    private const val BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** What [url] answers; throws when it doesn't, so that no answer isn't taken for nothing found. */
    private fun get(url: String, agent: String = AGENT, headers: Map<String, String> = mapOf("Accept" to "application/json")): String =
        (if (agent == BROWSER) webHttp else http).newCall(Request.Builder().url(url).header("User-Agent", agent).apply { headers.forEach { (k, v) -> header(k, v) } }.build())
            .execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else throw NoAnswer("HTTP ${r.code}") }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Your pCloud files that are [song]: itself, the one it plays from, the best match. */
    fun filesOf(song: Song): List<Song> {
        val out = LinkedHashMap<String, Song>()
        if (WebDavConfig.isWebDavId(song.videoId)) out[song.videoId] = song
        SourceMap.entry(song.videoId)?.file?.let(SourceMap::fileSong)?.let { out.putIfAbsent(it.videoId, it) }
        val sec = song.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }?.fold(0) { a, p -> a * 60 + p }?.takeIf { it > 0 }
        runCatching { OwnFileMatcher.matches(song.title, song.artist, sec, song.albumName).firstOrNull() }.getOrNull()
            ?.let { out.putIfAbsent(it.videoId, it) }
        return out.values.toList()
    }

    /**
     * The names a cover of [song] is searched by, one spelling a line: its album's, its own,
     * and the Japanese and official Latin ones known for them.
     */
    suspend fun namesOf(song: Song): CoverSearch.Names = withContext(Dispatchers.IO) {
        val ja = withTimeoutOrNull(6_000) { runCatching { JapaneseNames.of(song) }.getOrNull() } ?: JapaneseNames.Names.NONE
        val artist = OfficialNames.primaryArtist(song.artist)
        val album = song.albumName?.takeIf { it.isNotBlank() }
        fun latin(kind: OfficialNames.Kind, name: String, by: String?) =
            OfficialNames.get(kind, name, by)?.takeIf { it.source.official }?.latin
        CoverSearch.Names(
            titles = CoverSearch.distinctNames(
                listOfNotNull(album, song.title) + ja.titles.take(2) +
                    listOfNotNull(album?.let { latin(OfficialNames.Kind.ALBUM, it, artist) }, latin(OfficialNames.Kind.TITLE, song.title, artist)),
            ).take(MAX_NAMES),
            artists = CoverSearch.distinctNames(
                listOf(artist) + ja.artists.take(2) + listOfNotNull(latin(OfficialNames.Kind.ARTIST, artist, null)),
            ).take(MAX_NAMES),
        )
    }

    private const val MAX_NAMES = 6

    /** A place that couldn't be asked, or didn't answer: not the same as one with nothing. */
    private class NoAnswer(why: String) : java.io.IOException(why)

    /**
     * Covers for [song] in your files and the catalogues, by [names] or else its own ([namesOf]).
     * What each search finds is given to [onFound] as it arrives, and a place that is cut
     * short keeps what it had; [onFailed] is told the places that gave no answer at all.
     */
    suspend fun find(
        context: Context,
        song: Song,
        names: CoverSearch.Names? = null,
        onFailed: (String) -> Unit = {},
        onFound: (List<Cover>) -> Unit = {},
    ): List<Cover> = withContext(Dispatchers.IO) {
        val queries = CoverSearch.queries(names ?: namesOf(song))
        val texts = queries.map(CoverSearch::textOf)
        val online = AppSettings.meteredConnection.value != null
        val places = buildList<Pair<String, List<suspend () -> List<Cover>>>> {
            add("pCloud" to listOf(suspend { own(context, song) }))
            add("YouTube Music" to listOf(suspend { thisSong(song) }) + texts.take(4).map { q -> suspend { youtube(q) } })
            if (online) {
                add("Apple Music" to itunes(queries))
                add("Deezer" to texts.take(4).flatMap { q -> listOf(suspend { deezerAlbums(q) }, suspend { deezerSongs(q) }) })
                add("Cover Art Archive" to queries.take(3).map { q -> suspend { coverArtArchive(q) } })
                if (AppSettings.discogsToken.value.isNotBlank()) add("Discogs" to texts.take(3).map { q -> suspend { discogs(q) } })
                add("JioSaavn" to texts.take(3).map { q -> suspend { jioSaavn(q) } })
                add("NetEase" to texts.take(3).map { q -> suspend { netease(q) } })
            }
        }
        coroutineScope {
            places.map { (place, searches) -> async { ask(place, searches, 12_000, onFailed, onFound) } }
                .flatMap { it.await() }.distinctBy { it.url }
        }
    }

    /** Every search of a [place] at once, each with its own time; in the searches' order. */
    private suspend fun ask(
        place: String,
        searches: List<suspend () -> List<Cover>>,
        timeoutMs: Long,
        onFailed: (String) -> Unit,
        onFound: (List<Cover>) -> Unit,
    ): List<Cover> = coroutineScope {
        val answers = searches.map { search ->
            async {
                try {
                    val found = withTimeoutOrNull(timeoutMs) { search() } ?: throw NoAnswer("no answer in ${timeoutMs / 1000} s")
                    if (found.isNotEmpty()) onFound(found)
                    found
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    TrackLog.d(TAG, "cover search: $place: ${e.message ?: e.javaClass.simpleName}")
                    null
                }
            }
        }.map { it.await() }
        if (answers.isNotEmpty() && answers.all { it == null }) onFailed(place)
        TrackLog.d(TAG, "cover search: $place: ${answers.sumOf { it?.size ?: 0 }} from ${answers.count { it != null }} of ${answers.size} searches")
        answers.filterNotNull().flatten()
    }

    private suspend fun own(context: Context, song: Song): List<Cover> {
        val out = ArrayList<Cover>()
        val u = AppSettings.webdavUsername.value
        val p = AppSettings.webdavPassword.value
        val files = filesOf(song)
        for (f in files) {
            RemoteArtworkStore.ownPicture(context, f)?.let { out += Cover(it, "pCloud", "in the file") }
            folderCover(f)?.let { out += Cover(it, "pCloud", "folder") }
        }
        // Pictures in each file's folder: cover.jpg, folder.jpg, scans.
        for (dir in files.mapNotNull { WebDavConfig.fileUrlOf(it.videoId)?.substringBeforeLast('/')?.plus("/") }.distinct().take(2)) {
            WebDavClient.listFiles(dir, u, p).getOrNull().orEmpty()
                .filter { !it.isCollection && WebDavClient.isImageFile(it.displayName) }
                .take(12).forEach { out += Cover(it.url, "pCloud", it.displayName) }
        }
        // The cover the library's mapping gives it.
        for (f in files.ifEmpty { listOf(song) }) {
            com.music.bitchord.data.library.LibraryCovers.coverFor(f.videoId)?.let { out += Cover(it, "pCloud", "library") }
        }
        // The YouTube song a file of yours stands in for.
        LocalLikes.youTubeOf(song.videoId)?.let { yt ->
            LikedMusicCache.load(LikedMusicCache.lastProfile)?.songs?.firstOrNull { it.videoId == yt }
        }?.thumbnailUrl?.let { out += Cover(it.artworkAt(1200) ?: it, "YouTube Music", "liked song") }
        return out
    }

    /** The cover beside [file], not the one inside it. */
    private fun folderCover(file: Song): String? =
        file.thumbnailUrl?.let { if (it.startsWith(RemoteArtworkStore.EMBEDDED)) RemoteArtworkStore.embeddedFallback(it) else it }

    private fun thisSong(song: Song): List<Cover> =
        listOfNotNull(song.thumbnailUrl?.takeIf { !WebDavConfig.isWebDavId(song.videoId) }?.let { Cover(it.artworkAt(1200) ?: it, "YouTube Music", "this song") })

    private suspend fun youtube(q: String): List<Cover> =
        YtMusicRepository.search(q, SearchFilter.ALBUMS).getOrThrow().take(6).mapNotNull { r ->
            val item = (r as? SearchResult.Browse)?.item
            item?.thumbnailUrl?.let { Cover(it.artworkAt(1200) ?: it, "YouTube Music", item.title) }
        }

    private suspend fun jioSaavn(q: String): List<Cover> {
        fun big(url: String) = url.replace(Regex("""\d{2,3}x\d{2,3}"""), "500x500")
        return JioSaavnService.searchAlbums(q).take(5).filter { it.image.isNotBlank() }.map { Cover(big(it.image), "JioSaavn", it.title) } +
            JioSaavnService.searchSongs(q).take(5).filter { it.image.isNotBlank() }.map { Cover(big(it.image), "JioSaavn", it.title) }
    }

    /** Few and well chosen: Apple refuses an address that asks more than some 20 times a minute. */
    private fun itunes(queries: List<LyricsRepository.Spelling>): List<suspend () -> List<Cover>> {
        val latin = queries.firstOrNull { !CrossScript.hasJapanese(it.title) }
        return queries.take(4).flatMap { q -> listOf(Triple(q, "JP", "album"), Triple(q, "JP", "song")) }
            .plus(listOfNotNull(latin ?: queries.firstOrNull()).flatMap { q -> listOf(Triple(q, "US", "album"), Triple(q, "US", "song")) })
            .map { (q, country, entity) -> suspend { itunes(CoverSearch.textOf(q), country, entity) } }
    }

    private fun itunes(q: String, country: String, entity: String): List<Cover> =
        rows(get("https://itunes.apple.com/search?term=${enc(q)}&country=$country&media=music&entity=$entity&limit=8"), "results").mapNotNull { r ->
            r.optString("artworkUrl100").takeIf { it.isNotBlank() }?.let {
                Cover(it.replace(Regex("""\d+x\d+bb"""), "1400x1400bb"), "Apple Music $country", r.optString("collectionName"))
            }
        }

    private fun deezerAlbums(q: String): List<Cover> =
        rows(get("https://api.deezer.com/search/album?q=${enc(q)}&limit=8"), "data").mapNotNull { r ->
            r.optString("cover_xl").takeIf { it.isNotBlank() }?.let { Cover(it, "Deezer", r.optString("title")) }
        }

    private fun deezerSongs(q: String): List<Cover> =
        rows(get("https://api.deezer.com/search?q=${enc(q)}&limit=6"), "data").mapNotNull { r ->
            val a = r.optJSONObject("album") ?: return@mapNotNull null
            a.optString("cover_xl").takeIf { it.isNotBlank() }?.let { Cover(it, "Deezer", a.optString("title")) }
        }

    private fun rows(body: String, name: String): List<JSONObject> {
        val list = JSONObject(body).optJSONArray(name) ?: return emptyList()
        return (0 until list.length()).mapNotNull(list::optJSONObject)
    }

    /**
     * MusicBrainz's releases by that name, and those a song of that name is on, whose front
     * the Cover Art Archive has. (Asked in turn with the rest of the app: one a second.)
     */
    private suspend fun coverArtArchive(q: LyricsRepository.Spelling): List<Cover> {
        val name = "\"${NameSources.lucene(q.title)}\""
        val by = q.artist.takeIf { it.isNotBlank() }?.let { " AND artist:(${NameSources.lucene(it)})" }.orEmpty()
        val found = NameSources.getJson(NameSources.mb("release/", "query" to "(release:$name OR recording:$name)$by", "limit" to "10"), musicBrainz = true)
            ?: throw NoAnswer("no answer from MusicBrainz")
        val releases = found.optJSONArray("releases") ?: return emptyList()
        return (0 until releases.length()).mapNotNull(releases::optJSONObject)
            .filter { it.optString("id").isNotBlank() && it.optJSONObject("cover-art-archive")?.optBoolean("front") != false }
            .map { r ->
                val front = "https://coverartarchive.org/release/${r.optString("id")}/front"
                Cover("$front-1200", "Cover Art Archive", listOf(r.optString("title"), r.optString("date").take(4)).filter { it.isNotBlank() }.joinToString(" · "), thumb = "$front-500")
            }
    }

    private fun discogs(q: String): List<Cover> {
        val token = AppSettings.discogsToken.value.trim()
        val body = get("https://api.discogs.com/database/search?q=${enc(q)}&type=release&per_page=10", headers = mapOf("Authorization" to "Discogs token=$token"))
        return rows(body, "results").mapNotNull { r ->
            r.optString("cover_image").takeIf { it.startsWith("http") && "spacer.gif" !in it }
                ?.let { Cover(it, "Discogs", listOf(r.optString("title"), r.optString("year")).filter { t -> t.isNotBlank() }.joinToString(" · ")) }
        }
    }

    private fun netease(q: String): List<Cover> {
        val body = get("https://music.163.com/api/search/get?s=${enc(q)}&type=10&limit=6&offset=0")
        val albums = JSONObject(body).optJSONObject("result")?.optJSONArray("albums") ?: return emptyList()
        return (0 until albums.length()).mapNotNull(albums::optJSONObject).mapNotNull { a ->
            a.optString("picUrl").takeIf { it.isNotBlank() }?.let { Cover("$it?param=1200y1200", "NetEase", a.optString("name")) }
        }
    }

    // ── BitChord Audio: the album's other files, the web, and what each picture is ──

    /** The covers inside (and beside) the other files of the album: each song's own picture. */
    suspend fun fromAlbumFiles(context: Context, mates: List<Song>): List<Cover> = withContext(Dispatchers.IO) {
        val out = ArrayList<Cover>()
        for (m in mates.take(30)) {
            val files = runCatching { filesOf(m) }.getOrDefault(emptyList()).take(1)
            for (f in files) {
                runCatching { RemoteArtworkStore.ownPicture(context, f) }.getOrNull()
                    ?.let { out += Cover(it, "Album file", m.title) }
                folderCover(f)?.let { out += Cover(it, "Album file", m.title) }
            }
            if (files.isEmpty()) m.thumbnailUrl?.let { out += Cover(it.artworkAt(1200) ?: it, "Album song", m.title) }
        }
        out.distinctBy { it.url }
    }

    /**
     * Pictures from the web's image searches for [names], each name searched by itself and
     * their answers in turns. Bing's list alone is asked for, a third of its whole page (which
     * had to arrive within a few seconds or counted as nothing); then the page, then DuckDuckGo.
     */
    suspend fun fromWeb(names: CoverSearch.Names, onFailed: (String) -> Unit = {}): List<Cover> = withContext(Dispatchers.IO) {
        if (AppSettings.meteredConnection.value == null) { onFailed("Web"); return@withContext emptyList() }
        val texts = CoverSearch.queries(names, 3).map(CoverSearch::textOf)
        val answers = coroutineScope { texts.map { q -> async { web(q) } }.map { it.await() } }
        if (answers.isNotEmpty() && answers.all { it == null }) onFailed("Web")
        CoverSearch.interleave(answers.filterNotNull()).distinctBy { it.url }.take(60)
    }

    /** The first of the image searches with pictures for [q]; null when none of them answered. */
    private suspend fun web(q: String): List<Cover>? {
        val page = mapOf("Accept-Language" to "es-ES,es;q=0.9,en;q=0.8")
        val engines = listOf<Pair<String, () -> List<Cover>?>>(
            "Bing" to { CoverSearch.bing(get("https://www.bing.com/images/async?q=${enc(q)}&first=1&count=35&mmasync=1", BROWSER, page)) },
            "Bing (page)" to { CoverSearch.bing(get("https://www.bing.com/images/search?q=${enc(q)}&form=HDRSC2&first=1", BROWSER, page)) },
            "DuckDuckGo" to {
                CoverSearch.duckKey(get("https://duckduckgo.com/?q=${enc(q)}&iax=images&ia=images", BROWSER, page))?.let { key ->
                    CoverSearch.duck(get("https://duckduckgo.com/i.js?l=wt-wt&o=json&q=${enc(q)}&vqd=$key&f=,,,,,&p=1", BROWSER, page + ("Referer" to "https://duckduckgo.com/")))
                }
            },
        )
        var answered = false
        for ((engine, search) in engines) {
            val found = try {
                kotlinx.coroutines.runInterruptible { search() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.d(TAG, "cover search: $engine: ${e.message ?: e.javaClass.simpleName}")
                continue
            }
            TrackLog.d(TAG, "cover search: $engine: " + (found?.let { "${it.size} pictures" } ?: "a page with no pictures to read"))
            if (found == null) continue
            answered = true
            if (found.isNotEmpty()) return found
        }
        return if (answered) emptyList() else null
    }

    /** What a picture is: its width × height and its size in bytes (either may be unknown). */
    data class Probe(val width: Int?, val height: Int?, val bytes: Long?)

    /** Reads the start of the picture at [url] — its header holds its size — and its length. */
    suspend fun probe(url: String): Probe? = withContext(Dispatchers.IO) {
        if (!url.startsWith("http")) return@withContext null
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", AGENT).header("Range", "bytes=0-65535")
                .apply {
                    if (url.contains("webdav", ignoreCase = true)) {
                        WebDavConfig.basicAuthHeader(AppSettings.webdavUsername.value, AppSettings.webdavPassword.value)?.let { header("Authorization", it) }
                    }
                }.build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                    ?: r.body?.contentLength()?.takeIf { it > 0 && r.code == 200 }
                val head = r.body?.byteStream()?.use { input ->
                    val buf = ByteArray(65536)
                    var n = 0
                    while (n < buf.size) { val k = input.read(buf, n, buf.size - n); if (k < 0) break; n += k }
                    buf.copyOf(n)
                } ?: ByteArray(0)
                val dims = dimensions(head)
                Probe(dims?.first, dims?.second, total)
            }
        }.getOrNull()
    }

    private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
    private fun le16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun le24(b: ByteArray, i: Int) = le16(b, i) or ((b[i + 2].toInt() and 0xFF) shl 16)

    /** Width and height from a JPEG, PNG, WebP or GIF header. */
    private fun dimensions(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 30) return null
        // PNG
        if (b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte()) {
            val w = (u16(b, 16) shl 16) or u16(b, 18); val h = (u16(b, 20) shl 16) or u16(b, 22)
            return w to h
        }
        // GIF
        if (b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte()) return le16(b, 6) to le16(b, 8)
        // WebP
        if (b[0] == 'R'.code.toByte() && b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte()) {
            val kind = String(b, 12, 4, Charsets.US_ASCII)
            return when (kind) {
                "VP8 " -> (le16(b, 26) and 0x3FFF) to (le16(b, 28) and 0x3FFF)
                "VP8L" -> {
                    val v = (b[21].toInt() and 0xFF) or ((b[22].toInt() and 0xFF) shl 8) or ((b[23].toInt() and 0xFF) shl 16) or ((b[24].toInt() and 0xFF) shl 24)
                    ((v and 0x3FFF) + 1) to (((v shr 14) and 0x3FFF) + 1)
                }
                "VP8X" -> (le24(b, 24) + 1) to (le24(b, 27) + 1)
                else -> null
            }
        }
        // JPEG: walk the markers to the frame header.
        if (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) {
            var i = 2
            while (i + 9 < b.size) {
                if (b[i] != 0xFF.toByte()) { i++; continue }
                val marker = b[i + 1].toInt() and 0xFF
                if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7 || marker == 0xFF) { i++; continue }
                val len = u16(b, i + 2)
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    return u16(b, i + 7) to u16(b, i + 5)
                }
                i += 2 + len
            }
        }
        return null
    }
}
