package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * BitChord Audio: ranks an artist's "Top songs" using external popularity charts
 * (Last.fm → ListenBrainz → Deezer → iTunes JP/US) for artists whose discography is
 * mostly absent from YouTube Music (e.g. Tatsuro Yamashita, local-only or laid-out artists).
 *
 * Disk-cached for 14 days in `artist_top_tracks.json` with a bounded in-memory LRU cache
 * so startup costs 0 ms and heap usage stays minimal.
 */
object ArtistTopTracks {

    private const val TAG = "BitChord"
    private const val UA = "BitChordAudio/1.0 (https://github.com/JuanmiRodas/Musichord)"
    private const val FILE_NAME = "artist_top_tracks.json"
    private const val TTL_MS = 14L * 24 * 60 * 60 * 1000
    private const val MAX_MEM_ENTRIES = 200
    private const val MIN_GOOD_TRACKS = 8

    private data class CachedEntry(val at: Long, val src: String, val tracks: List<String>)

    @Volatile private var cacheFile: File? = null
    @Volatile private var diskLoaded = false
    private val lock = Any()
    private val diskEntries = LinkedHashMap<String, CachedEntry>()
    private val memCache = object : LinkedHashMap<String, CachedEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>): Boolean =
            size > MAX_MEM_ENTRIES
    }

    private val http by lazy {
        Http.client.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val PARENS_TAIL = Regex("""\s*[(\uff08]([^)\uff09]+)[)\uff09]\s*$""")
    private val VERSION_SUFFIX = Regex(
        """(?i)\s*(?:[-–—]\s*(?:\d{4}\s+)?(?:remaster(?:ed)?|single|album|radio|edit|ver(?:sion)?|mix|mono|stereo|live|acoustic|demo|instrumental)\b.*|\((?:\d{4}\s+)?(?:remaster(?:ed)?|single\s+version|album\s+version|radio\s+edit|edit|mono|stereo)\))\s*$"""
    )
    private val JUNK_KIND = Regex("""(?i)(?:^|\b)(karaoke|instrumental|off[\s_-]*vocal|minus[\s_-]*one|backing\s*track|music\s*box|orgel)(?:\b|$)|カラオケ|インスト|オルゴール|オフボーカル""")
    private val LIVE_KIND = Regex("""(?i)(?:^|\b)(live|concert|tour)(?:\b|$)|ライブ|ライヴ""")
    private val REMIX_KIND = Regex("""(?i)(?:^|\b)(remix|re-?mix|dj\s*mix|megamix)(?:\b|$)|リミックス""")
    private val INTERLUDE_TITLE = Regex("""(?i)\b(interlude|overture|intro|outro|prelude|postlude|prologue|epilogue|mc|talk|skit)\b|インタールード|トーク""")

    fun init(context: Context) {
        if (cacheFile != null) return
        cacheFile = File(context.applicationContext.filesDir, FILE_NAME)
    }

    // ── Activation & naming helpers ────────────────────────────────────────

    /**
     * Extracts queryable artist name variants from bilingual tags such as
     * `"Tatsuro Yamashita (山下達郎)"` → `["Tatsuro Yamashita", "山下達郎"]`.
     */
    internal fun nameVariants(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val match = PARENS_TAIL.find(trimmed)
        if (match == null) return listOf(trimmed)
        val main = trimmed.substring(0, match.range.first).trim()
        val inner = match.groupValues[1].trim()
        return listOf(main, inner).filter { it.isNotEmpty() }.distinct()
    }

    /**
     * Returns true when an artist's "Top songs" should be ranked by external popularity
     * charts rather than relying solely on YouTube Music's own song shelf.
     */
    internal fun needsExternalTopTracks(
        ytSongCount: Int,
        ytReleaseCount: Int,
        ownReleaseCount: Int,
        ownSongCount: Int,
        isLocalArtist: Boolean,
    ): Boolean = when {
        isLocalArtist -> true
        ytSongCount < 5 && (ownSongCount > 0 || ownReleaseCount > 0) -> true
        ownReleaseCount > ytReleaseCount && (ownSongCount >= 5 || ownReleaseCount >= 2) -> true
        else -> false
    }

    // ── Cache helpers ──────────────────────────────────────────────────────

    private fun cacheKey(artist: String): String =
        nameVariants(artist).firstOrNull()?.lowercase(Locale.ROOT)?.trim().orEmpty()

    private fun ensureDiskLoaded() {
        if (diskLoaded) return
        synchronized(lock) {
            if (diskLoaded) return
            diskLoaded = true
            val f = cacheFile?.takeIf { it.isFile } ?: return
            runCatching {
                val root = JSONObject(f.readText())
                val keys = root.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val o = root.optJSONObject(k) ?: continue
                    val at = o.optLong("at", 0L)
                    val src = o.optString("src")
                    val arr = o.optJSONArray("tracks") ?: continue
                    val tracks = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                    if (tracks.isNotEmpty()) {
                        diskEntries[k] = CachedEntry(at, src, tracks)
                    }
                }
            }.onFailure {
                TrackLog.w(TAG, "top tracks cache unreadable: ${it.message}")
            }
        }
    }

    private fun getCached(artist: String, now: Long = System.currentTimeMillis()): CachedEntry? {
        val k = cacheKey(artist)
        if (k.isEmpty()) return null
        ensureDiskLoaded()
        synchronized(lock) {
            val e = memCache[k] ?: diskEntries[k]?.also { memCache[k] = it } ?: return null
            return if (now - e.at < TTL_MS && e.tracks.isNotEmpty()) e else null
        }
    }

    private fun putCached(artist: String, src: String, tracks: List<String>, now: Long = System.currentTimeMillis()) {
        val k = cacheKey(artist)
        if (k.isEmpty() || tracks.isEmpty()) return
        ensureDiskLoaded()
        val entry = CachedEntry(now, src, tracks)
        synchronized(lock) {
            memCache[k] = entry
            diskEntries[k] = entry
            val f = cacheFile ?: return
            runCatching {
                val root = JSONObject()
                for ((ck, ce) in diskEntries) {
                    val o = JSONObject()
                    o.put("at", ce.at)
                    o.put("src", ce.src)
                    o.put("tracks", JSONArray(ce.tracks))
                    root.put(ck, o)
                }
                val tmp = File(f.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(root.toString())
                tmp.renameTo(f)
            }.onFailure {
                TrackLog.w(TAG, "top tracks cache write failed: ${it.message}")
            }
        }
    }

    // ── Network parsers & fetchers ─────────────────────────────────────────

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun getBody(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", UA).apply {
            for ((k, v) in headers) header(k, v)
        }.build()
        http.newCall(req).execute().use { r ->
            if (r.isSuccessful) r.body?.string() else null
        }
    }.getOrNull()

    /** Parses Last.fm `artist.gettoptracks` JSON into `(title, score)` pairs sorted descending. */
    internal fun parseLastFmTopTracks(json: String): List<Pair<String, Long>> = runCatching {
        val root = JSONObject(json)
        val top = root.optJSONObject("toptracks") ?: return emptyList()
        val raw = top.opt("track") ?: return emptyList()
        val items = when (raw) {
            is JSONArray -> (0 until raw.length()).mapNotNull { raw.optJSONObject(it) }
            is JSONObject -> listOf(raw)
            else -> emptyList()
        }
        items.mapNotNull { o ->
            val name = o.optString("name").trim()
            if (name.isEmpty() || name.equals("[unknown]", ignoreCase = true)) return@mapNotNull null
            val listeners = o.optString("listeners").toLongOrNull() ?: o.optLong("listeners", 0L)
            val playcount = o.optString("playcount").toLongOrNull() ?: o.optLong("playcount", 0L)
            val score = if (listeners > 0L) listeners else playcount
            name to score
        }.sortedByDescending { it.second }
    }.getOrDefault(emptyList())

    private fun fetchFromLastFm(variants: List<String>): List<String> {
        val key = AppSettings.lastfmApiKey.value.trim()
        if (key.isEmpty()) return emptyList()
        val scores = LinkedHashMap<String, Pair<String, Long>>()
        for (q in variants.take(2)) {
            val url = "https://ws.audioscrobbler.com/2.0/?method=artist.gettoptracks&artist=${enc(q)}&autocorrect=1&limit=40&api_key=${enc(key)}&format=json"
            val body = getBody(url) ?: continue
            for ((title, score) in parseLastFmTopTracks(body)) {
                val ck = OwnFileMatcher.key(stripVersionSuffix(title))
                if (ck.isEmpty()) continue
                val existing = scores[ck]
                if (existing == null || score > existing.second) scores[ck] = title to score
            }
            if (scores.size >= MIN_GOOD_TRACKS) break
        }
        return scores.values.sortedByDescending { it.second }.map { it.first }
    }

    private fun fetchFromListenBrainz(variants: List<String>): List<String> {
        val token = AppSettings.listenBrainzToken.value.trim()
        if (token.isEmpty()) return emptyList()
        val q = variants.firstOrNull() ?: return emptyList()
        val mbBody = getBody("https://musicbrainz.org/ws/2/artist/?query=${enc("artist:\"$q\"")}&fmt=json&limit=3") ?: return emptyList()
        val mbid = runCatching {
            val arr = JSONObject(mbBody).optJSONArray("artists") ?: return@runCatching null
            arr.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: return emptyList()
        val lbBody = getBody(
            "https://api.listenbrainz.org/1/popularity/top-recordings-for-artist/$mbid",
            headers = mapOf("Authorization" to "Token $token"),
        ) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(lbBody)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("recording_name").trim()
                if (name.isEmpty()) return@mapNotNull null
                name to o.optLong("total_listen_count", 0L)
            }.sortedByDescending { it.second }.map { it.first }
        }.getOrDefault(emptyList())
    }

    private fun fetchFromDeezer(artist: String, variants: List<String>): List<String> {
        val q = variants.firstOrNull() ?: return emptyList()
        val sBody = getBody("https://api.deezer.com/search/artist?q=${enc(q)}&limit=5") ?: return emptyList()
        val artistId = runCatching {
            val arr = JSONObject(sBody).optJSONArray("data") ?: return@runCatching null
            (0 until arr.length()).firstNotNullOfOrNull { i ->
                val o = arr.optJSONObject(i) ?: return@firstNotNullOfOrNull null
                val name = o.optString("name")
                if (OwnFileMatcher.sameArtist(artist, name)) o.optLong("id").takeIf { it > 0L } else null
            }
        }.getOrNull() ?: return emptyList()
        val tBody = getBody("https://api.deezer.com/artist/$artistId/top?limit=30") ?: return emptyList()
        return runCatching {
            val arr = JSONObject(tBody).optJSONArray("data") ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val title = o.optString("title").trim()
                if (title.isEmpty()) return@mapNotNull null
                title to o.optLong("rank", 0L)
            }.sortedByDescending { it.second }.map { it.first }
        }.getOrDefault(emptyList())
    }

    private fun fetchFromItunes(artist: String, variants: List<String>): List<String> {
        val out = LinkedHashMap<String, String>()
        val queries = variants.take(2)
        for (country in listOf("jp", "us")) {
            for (q in queries) {
                val url = "https://itunes.apple.com/search?term=${enc(q)}&entity=song&limit=30&country=$country"
                val body = getBody(url) ?: continue
                runCatching {
                    val arr = JSONObject(body).optJSONArray("results") ?: return@runCatching
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val aName = o.optString("artistName")
                        if (!OwnFileMatcher.sameArtist(artist, aName)) continue
                        val title = o.optString("trackName").trim()
                        val ck = OwnFileMatcher.key(stripVersionSuffix(title))
                        if (title.isNotEmpty() && ck.isNotEmpty()) out.putIfAbsent(ck, title)
                    }
                }
                if (out.size >= MIN_GOOD_TRACKS) break
            }
            if (out.size >= 5) break
        }
        return out.values.toList()
    }

    /** Fetches top track titles for [artist] (cached 14 days), trying Last.fm → ListenBrainz → Deezer → iTunes. */
    suspend fun fetchTopTitles(artist: String): Pair<String, List<String>>? {
        val variants = nameVariants(artist)
        if (variants.isEmpty()) return null
        getCached(artist)?.let { return it.src to it.tracks }
        return withTimeoutOrNull(10_000L) {
            withContext(Dispatchers.IO) {
                val merged = LinkedHashMap<String, String>()
                val sources = ArrayList<String>(4)
                fun addAll(src: String, titles: List<String>) {
                    val before = merged.size
                    for (t in titles) {
                        val ck = OwnFileMatcher.key(stripVersionSuffix(t))
                        if (ck.isNotEmpty() && ck !in merged) merged[ck] = t
                    }
                    if (merged.size > before) sources += src
                }

                addAll("lastfm", fetchFromLastFm(variants))
                if (merged.size < MIN_GOOD_TRACKS) addAll("listenbrainz", fetchFromListenBrainz(variants))
                if (merged.size < MIN_GOOD_TRACKS) addAll("deezer", fetchFromDeezer(artist, variants))
                if (merged.size < MIN_GOOD_TRACKS) addAll("itunes", fetchFromItunes(artist, variants))

                val titles = merged.values.toList()
                if (titles.isEmpty()) return@withContext null
                val srcLabel = sources.joinToString("+")
                putCached(artist, srcLabel, titles)
                TrackLog.d(TAG, "top tracks: '$artist' -> ${titles.size} from $srcLabel")
                srcLabel to titles
            }
        }
    }

    // ── Matching & ranking ─────────────────────────────────────────────────

    internal fun stripVersionSuffix(title: String): String {
        var cur = title.trim()
        while (true) {
            val next = cur.replace(VERSION_SUFFIX, "").trim()
            if (next == cur || next.isEmpty()) break
            cur = next
        }
        return cur
    }

    private fun durationSec(song: Song): Int? {
        val parts = song.durationText?.trim()?.split(':')?.mapNotNull { it.trim().toIntOrNull() } ?: return null
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun titleKeysFor(title: String): Set<String> {
        val stripped = stripVersionSuffix(title)
        val keys = LinkedHashSet<String>()
        keys += OwnFileMatcher.allKeys(title)
        if (stripped != title) keys += OwnFileMatcher.allKeys(stripped)
        OwnFileMatcher.key(stripped).takeIf { it.isNotEmpty() }?.let(keys::add)
        return keys.filterTo(LinkedHashSet()) { it.isNotEmpty() }
    }

    private fun canonicalKey(title: String): String {
        val stripped = stripVersionSuffix(title)
        // Prefer the first bilingual part ("Koukiatsu Girl (高気圧ガール)" -> "koukiatsugirl")
        val base = nameVariants(stripped).firstOrNull() ?: stripped
        return OwnFileMatcher.key(base).ifEmpty { OwnFileMatcher.key(stripped) }
    }

    private fun preferenceScore(
        song: Song,
        queryTitle: String,
        isLiked: (Song) -> Boolean,
        isPcloud: (Song) -> Boolean,
    ): Int {
        val t = song.title
        val alb = song.albumName.orEmpty()
        val combined = "$t $alb"
        val wantLive = LIVE_KIND.containsMatchIn(queryTitle)
        val wantRemix = REMIX_KIND.containsMatchIn(queryTitle)
        val wantJunk = JUNK_KIND.containsMatchIn(queryTitle)
        var score = 0
        if (!wantJunk && JUNK_KIND.containsMatchIn(t)) score -= 100
        if (INTERLUDE_TITLE.containsMatchIn(t) || (durationSec(song)?.let { it in 1..60 } == true)) score -= 60
        if (Regex("""(?i)come\s*along""").containsMatchIn(alb) && !Regex("""(?i)come\s*along""").containsMatchIn(queryTitle)) {
            score -= 60 // Avoid DJ-narrated medley tracks when studio original exists
        }
        val isLive = LIVE_KIND.containsMatchIn(t) || OwnFileMatcher.isLiveRelease(alb)
        val isRemix = REMIX_KIND.containsMatchIn(t)
        if (!wantLive && !isLive && !wantRemix && !isRemix) score += 40
        else if (wantLive && isLive) score += 30
        else if (wantRemix && isRemix) score += 30
        if (isPcloud(song)) score += 15
        if (isLiked(song)) score += 5
        return score
    }

    /**
     * Pure ranking function: orders playable songs from [pool] by [popularTitles], deduplicates
     * by canonical title, prefers studio pCloud recordings over live/karaoke, and fills any
     * remaining slots up to [limit] with non-junk liked/studio songs.
     */
    internal fun rankSongs(
        pool: List<Song>,
        popularTitles: List<String>,
        isLiked: (Song) -> Boolean,
        isPcloud: (Song) -> Boolean,
        limit: Int = 20,
    ): List<Song> {
        val playable = pool.filterNot(AlbumReference::isMissing)
        if (playable.isEmpty() || limit <= 0) return emptyList()

        // Index playable songs by all title keys (romaji, kanji, kana, English, stripped)
        val index = HashMap<String, MutableList<Song>>()
        val songKeys = HashMap<String, Set<String>>(playable.size)
        for (s in playable) {
            val keys = titleKeysFor(s.title)
            songKeys[s.videoId] = keys
            for (k in keys) index.getOrPut(k) { ArrayList(2) } += s
        }

        val chosen = ArrayList<Song>(minOf(limit, playable.size))
        val usedIds = HashSet<String>()
        val usedCanonical = HashSet<String>()

        for (pop in popularTitles) {
            if (chosen.size >= limit) break
            val qKeys = titleKeysFor(pop)
            if (qKeys.isEmpty()) continue
            val cands = qKeys.flatMapTo(LinkedHashSet()) { index[it].orEmpty() }
                .filter { it.videoId !in usedIds }
            if (cands.isEmpty()) continue
            val best = cands.maxByOrNull { preferenceScore(it, pop, isLiked, isPcloud) } ?: continue
            val ck = canonicalKey(best.title)
            if (ck.isNotEmpty() && ck in usedCanonical) continue
            chosen += best
            usedIds += best.videoId
            if (ck.isNotEmpty()) usedCanonical += ck
            songKeys[best.videoId]?.let { ks -> usedCanonical += ks }
        }

        if (chosen.size < limit) {
            val rest = playable.asSequence()
                .filter { it.videoId !in usedIds }
                .sortedWith(
                    compareByDescending<Song> {
                        val isJunk = JUNK_KIND.containsMatchIn(it.title)
                        val isShort = INTERLUDE_TITLE.containsMatchIn(it.title) || (durationSec(it)?.let { s -> s in 1..74 } == true)
                        !isJunk && !isShort
                    }
                        .thenByDescending { isLiked(it) }
                        .thenByDescending { !LIVE_KIND.containsMatchIn(it.title) && !OwnFileMatcher.isLiveRelease(it.albumName.orEmpty()) }
                        .thenByDescending { isPcloud(it) },
                )
            for (s in rest) {
                if (chosen.size >= limit) break
                val ck = canonicalKey(s.title)
                if (ck.isNotEmpty() && ck in usedCanonical) continue
                chosen += s
                usedIds += s.videoId
                if (ck.isNotEmpty()) usedCanonical += ck
            }
        }
        return chosen
    }

    /** Ranks [pool] by external popularity charts (cached/online) with graceful offline fallback. */
    suspend fun topSongsFor(artist: String, pool: List<Song>, limit: Int = 20): List<Song> {
        if (pool.isEmpty()) return emptyList()
        val titles = runCatching { fetchTopTitles(artist)?.second }.getOrNull().orEmpty()
        return rankSongs(
            pool = pool,
            popularTitles = titles,
            isLiked = { LocalLikes.hasLike(it.videoId) },
            isPcloud = { WebDavConfig.isWebDavId(it.videoId) },
            limit = limit,
        )
    }
}
