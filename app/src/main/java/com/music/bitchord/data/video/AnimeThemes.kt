package com.music.bitchord.data.video

import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.JapaneseReading
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.text.NameText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: AnimeThemes (animethemes.moe) — anime openings and endings, clean
 * encodes, usually better than an upload on YouTube — as video mode's picture for a song
 * that is one of them.
 *
 * Its catalogue names the song and who sings it, which is checked against yours loosely:
 * romaji spellings differ ("Rica"/"Rika Matsumoto", "Tsu"/"Tu"), a title may be in kanji
 * on one side and romaji on the other, and a credit may name the character or the singer.
 */
object AnimeThemes {
    private const val TAG = "VideoMode"
    private const val API = "https://api.animethemes.moe"

    /** One theme's video: the anime, which theme (OP2, ED1…), the song, and the file. */
    data class Theme(
        val anime: String,
        val slug: String,
        val title: String,
        val titleNative: String?,
        val artists: List<String>,
        /** The WebM's address on v.animethemes.moe. */
        val video: String,
        /** Its sound alone (an Ogg on a.animethemes.moe) — small, for the sync. */
        val audio: String,
        val resolution: Int,
        val cover: String?,
    ) {
        val label: String get() = "$anime $slug"
    }

    private val searched = ConcurrentHashMap<String, List<Theme>>()

    /** Themes AnimeThemes finds for [query] (any of song, anime or artist). */
    suspend fun search(query: String): List<Theme> = ask(query, byHand = true).orEmpty()

    /** As [search], for work in the background: throws when AnimeThemes couldn't be asked. */
    suspend fun searchOrThrow(query: String): List<Theme> = ask(query) ?: throw java.io.IOException("AnimeThemes not answering")

    /** Until when its search isn't asked again after neither of its services answered. */
    @Volatile private var unansweredUntil = 0L

    /**
     * As [search]; null when AnimeThemes couldn't be asked, which isn't "it has none". Once it didn't
     * answer it is left alone for 20 minutes: a night's work asked it again for every song, in vain.
     */
    private suspend fun ask(query: String, byHand: Boolean = false): List<Theme>? = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        searched[q]?.let { return@withContext it }
        // Its GraphQL service (what animethemes.moe itself asks); the older REST search after.
        if (!byHand && System.currentTimeMillis() < unansweredUntil) return@withContext null
        var themes = graphql(q) ?: rest(q) ?: run {
            unansweredUntil = System.currentTimeMillis() + 20 * 60_000L
            return@withContext null
        }
        unansweredUntil = 0L
        // Nothing for the whole of it ("OK! Rica Matsumoto": their spelling is "Rika"): the
        // last words dropped, one at a time, down to the title.
        var words = q.split(NameText.SPACES)
        while (themes.isEmpty() && words.size > 1) {
            words = words.dropLast(1)
            themes = graphql(words.joinToString(" ")) ?: return@withContext null
        }
        if (searched.size > 200) searched.clear()
        searched[q] = themes
        themes
    }

    private const val GRAPHQL = "https://graphql.animethemes.moe/"
    private val THEME = """
              type
              sequence
              slug
              anime { slug title { romaji } images { nodes { link facet } } }
              song { title { romaji native } performances { as alias artist { name { main native } } } }
              animethemeentries { version videos { nodes { basename link resolution nc audio { basename link } } } }
    """.trimIndent()

    /** What has the themes in its search, by where its service keeps them: under `search`, or a listing of their own as the anime's. */
    private val QUERIES = listOf<Pair<String, (JSONObject) -> JSONArray?>>(
        "query(${'$'}q: String!) { search(search: ${'$'}q, first: 15) { animethemes { $THEME } } }" to { it.optJSONObject("search")?.optJSONArray("animethemes") },
        "query(${'$'}q: String!) { animethemePagination(search: ${'$'}q, first: 15) { data { $THEME } } }" to { it.optJSONObject("animethemePagination")?.optJSONArray("data") },
    )
    /** The one of [QUERIES] that was answered last. */
    @Volatile private var answered = 0
    @Volatile private var schemaTold = false

    private fun graphql(q: String): List<Theme>? {
        for (i in listOf(answered) + (QUERIES.indices - answered)) {
            val (query, themesIn) = QUERIES[i]
            val found = post(query, JSONObject().put("q", q))?.let(themesIn) ?: continue
            answered = i
            return runCatching { parseGraph(found) }.getOrNull()
        }
        tellSchema()
        return null
    }

    /** Once in a run, what its service can be asked for about themes now, for the log: none of [QUERIES] was understood. */
    private fun tellSchema() {
        if (schemaTold) return
        schemaTold = true
        val s = post("{ search: __type(name: \"Search\") { fields { name } } query: __type(name: \"Query\") { fields { name args { name } } } }") ?: return
        fun fields(k: String) = s.optJSONObject(k)?.nodes("fields").orEmpty()
        TrackLog.w(
            TAG,
            "AnimeThemes: its search has ${fields("search").map { it.optString("name") }}; its queries: " +
                fields("query").map { f -> f.optString("name") + f.nodes("args").map { it.optString("name") } },
        )
    }

    /** The `data` its GraphQL service answers [query] with; null when it doesn't answer. */
    private fun post(query: String, variables: JSONObject = JSONObject()): JSONObject? {
        val body = JSONObject().put("query", query).put("variables", variables).toString()
            .toRequestBody("application/json".toMediaType())
        val text = runCatching {
            Http.client.newCall(
                Request.Builder().url(GRAPHQL).post(body)
                    .header("Accept", "application/json")
                    .header("User-Agent", "BitChordAudio/1.0 (Android music player)")
                    .build(),
            ).execute().use {
                if (it.isSuccessful) it.body?.string() else {
                    TrackLog.w(TAG, "AnimeThemes: GraphQL answered ${it.code}")
                    null
                }
            }
        }.onFailure { TrackLog.w(TAG, "AnimeThemes: GraphQL failed: ${it.message}") }.getOrNull() ?: return null
        return runCatching {
            val root = JSONObject(text)
            root.optJSONArray("errors")?.let { e -> TrackLog.w(TAG, "AnimeThemes: GraphQL: ${e.optJSONObject(0)?.optString("message")}") }
            root.optJSONObject("data")
        }.getOrNull()
    }

    // ── A series' own themes, for the ones its page hasn't got (SeriesNews) ──

    /** One anime of AnimeThemes: its names (romaji, English, native), its year and its openings and endings. */
    class Anime(
        val slug: String,
        val romaji: String,
        val english: String?,
        val native: String?,
        val year: Int?,
        val format: String?,
        val themes: List<Aired>,
    ) {
        val names: List<String> get() = listOfNotNull(romaji, english, native)
    }

    /** Who sings a theme: the name, in Japanese script too, and the character it is sung as. */
    class Credit(val name: String, val native: String?, val character: String?)

    /** An opening or ending of an anime, with what its page needs of it. */
    class Aired(
        val theme: Theme,
        val ending: Boolean,
        /** OP2 → 2; an only opening ("OP") is the first. */
        val number: Int,
        val episodes: String?,
        /** The file names of all its videos. */
        val videos: Set<String>,
        val credits: List<Credit>,
        /** Its song on YouTube Music, when AnimeThemes links it. */
        val youTubeId: String?,
    )

    /** The anime (slug → the slugs of its series) the videos [names] ("OnePiece-OP28.webm") are of. */
    suspend fun animeOf(names: Collection<String>): Map<String, Set<String>>? = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, Set<String>>()
        for (few in names.distinct().chunked(VIDEOS_AT_ONCE)) {
            val fields = few.mapIndexed { i, n ->
                "v$i: videoPagination(first: 1, basename: ${JSONObject.quote(n)}) { data { animethemeentries { nodes { animetheme { anime { slug series { nodes { slug } } } } } } } }"
            }
            val data = post("query { ${fields.joinToString(" ")} }") ?: return@withContext null
            for (i in few.indices) {
                val anime = data.optJSONObject("v$i")?.nodes("data")?.firstOrNull()?.nodes("animethemeentries")?.firstOrNull()
                    ?.optJSONObject("animetheme")?.optJSONObject("anime") ?: continue
                out[anime.optString("slug")] = anime.nodes("series").mapTo(HashSet()) { it.optString("slug") }
            }
        }
        out
    }

    /** The anime AnimeThemes finds under [name], as [animeOf] gives them, by all their names. */
    suspend fun named(name: String): List<Pair<Anime, Set<String>>>? = withContext(Dispatchers.IO) {
        val data = post(
            "query(${'$'}q: String!) { animePagination(first: 10, search: ${'$'}q) { data { slug year format title { romaji english native } series { nodes { slug } } } } }",
            JSONObject().put("q", name),
        ) ?: return@withContext null
        data.optJSONObject("animePagination")?.nodes("data").orEmpty().mapNotNull { o ->
            animeFrom(o)?.let { it to o.nodes("series").mapTo(HashSet()) { s -> s.optString("slug") } }
        }
    }

    /** The slugs of the anime of [series] from the year [since] on. */
    suspend fun seriesSince(series: Collection<String>, since: Int): Set<String>? = withContext(Dispatchers.IO) {
        val slugs = series.filter { SLUG.matches(it) }
        if (slugs.isEmpty()) return@withContext emptySet()
        val fields = slugs.mapIndexed { i, s -> "s$i: series(slug: \"$s\") { anime(year_greater: ${since - 1}) { nodes { slug } } }" }
        val data = post("query { ${fields.joinToString(" ")} }") ?: return@withContext null
        slugs.indices.flatMap { data.optJSONObject("s$it")?.nodes("anime").orEmpty() }.mapTo(LinkedHashSet()) { it.optString("slug") }
    }

    /** The anime [slugs] with their openings and endings, but for those of another language's version. */
    suspend fun animes(slugs: Collection<String>): List<Anime>? = withContext(Dispatchers.IO) {
        val out = ArrayList<Anime>()
        for (few in slugs.filter { SLUG.matches(it) }.distinct().chunked(ANIME_AT_ONCE)) {
            val fields = few.mapIndexed { i, s -> "a$i: anime(slug: \"$s\") { ...all }" }
            val data = post("query { ${fields.joinToString(" ")} } $ANIME_FIELDS") ?: return@withContext null
            for (i in few.indices) data.optJSONObject("a$i")?.let(::animeFrom)?.let(out::add)
        }
        out
    }

    private const val VIDEOS_AT_ONCE = 20
    private const val ANIME_AT_ONCE = 5
    private val SLUG = Regex("[A-Za-z0-9_-]+")

    private val ANIME_FIELDS = """
        fragment all on Anime {
          slug year format
          title { romaji english native }
          animethemes(type_in: [OP, ED]) {
            type sequence slug
            group { slug }
            anime { slug title { romaji } }
            song {
              title { romaji native }
              performances { as alias artist { name { main native } } }
              resources(site: YOUTUBE_MUSIC) { nodes { link } }
            }
            animethemeentries { version episodes videos { nodes { basename link resolution nc audio { basename link } } } }
          }
        }
    """.trimIndent()

    private fun JSONObject.text(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }

    private fun animeFrom(o: JSONObject): Anime? {
        val title = o.optJSONObject("title")
        val romaji = title?.text("romaji") ?: return null
        val themes = o.nodes("animethemes").mapNotNull { t ->
            // "OP1-EN": the opening of a dub.
            if (!t.isNull("group") && t.has("group")) return@mapNotNull null
            // One with no video yet hasn't aired: it comes the next time.
            val theme = parseGraph(JSONArray().put(t)).firstOrNull() ?: return@mapNotNull null
            val song = t.optJSONObject("song")
            val entries = t.nodes("animethemeentries").sortedBy { it.optInt("version", 1) }
            Aired(
                theme = theme,
                ending = t.optString("type") == "ED",
                number = t.optInt("sequence", 0).takeIf { it > 0 } ?: 1,
                episodes = entries.mapNotNull { it.text("episodes") }.distinct().joinToString(", ").takeIf { it.isNotBlank() },
                videos = entries.flatMap { it.nodes("videos") }.mapNotNullTo(HashSet()) { it.text("basename") },
                credits = song?.nodes("performances").orEmpty().mapNotNull { p ->
                    val name = p.optJSONObject("artist")?.optJSONObject("name")
                    (p.text("alias") ?: name?.text("main"))?.let { Credit(it, name?.text("native"), p.text("as")) }
                }.distinctBy { it.name },
                youTubeId = song?.nodes("resources").orEmpty().firstNotNullOfOrNull { r -> r.text("link")?.let { YOUTUBE_ID.find(it) }?.groupValues?.get(1) },
            )
        }
        return Anime(o.optString("slug"), romaji, title.text("english"), title.text("native"), o.optInt("year", 0).takeIf { it > 0 }, o.text("format"), themes)
    }

    private val YOUTUBE_ID = Regex("[?&]v=([A-Za-z0-9_-]{11})")

    private fun JSONObject.nodes(name: String): List<JSONObject> {
        val v = opt(name)
        val arr = when (v) {
            is JSONArray -> v
            is JSONObject -> v.optJSONArray("nodes") ?: v.optJSONArray("data")
            else -> null
        } ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    private fun parseGraph(list: JSONArray): List<Theme> {
        val out = ArrayList<Theme>()
        for (i in 0 until list.length()) {
            val t = list.optJSONObject(i) ?: continue
            val anime = t.optJSONObject("anime")
            val song = t.optJSONObject("song") ?: continue
            val title = song.optJSONObject("title")?.optString("romaji")?.takeIf { it.isNotBlank() && it != "null" }
                ?: song.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val artists = (song.nodes("performances") + song.nodes("staff")).flatMap { st ->
                val name = st.optJSONObject("artist")?.optJSONObject("name")
                listOfNotNull(
                    name?.optString("main")?.takeIf { it.isNotBlank() && it != "null" },
                    name?.optString("native")?.takeIf { it.isNotBlank() && it != "null" },
                    st.optString("as").takeIf { it.isNotBlank() && it != "null" },
                    st.optString("alias").takeIf { it.isNotBlank() && it != "null" },
                )
            }.distinct()
            val cover = anime?.nodes("images")
                ?.sortedBy { if (it.optString("facet").contains("Small", true)) 0 else 1 }
                ?.firstNotNullOfOrNull { it.optString("link").takeIf { l -> l.startsWith("http") } }
            val videos = (t.nodes("animethemeentries") + t.nodes("entries")).sortedBy { it.optInt("version", 1).coerceAtLeast(1) }
                .flatMap { it.nodes("videos") }
            val best = videos.maxWithOrNull(compareBy<JSONObject>({ it.optInt("resolution") }, { if (it.optBoolean("nc")) 1 else 0 })) ?: continue
            val basename = best.optString("basename").takeIf { it.isNotBlank() && it != "null" } ?: continue
            // The addresses it gives, else the usual ones built from the file names.
            val videoLink = best.optString("link").takeIf { it.startsWith("http") } ?: "https://v.animethemes.moe/$basename"
            val audioJson = best.optJSONObject("audio")
            val audioLink = audioJson?.optString("link")?.takeIf { it.startsWith("http") }
                ?: "https://a.animethemes.moe/" + (audioJson?.optString("basename")?.takeIf { it.isNotBlank() && it != "null" }
                    ?: (basename.substringBeforeLast('.') + ".ogg"))
            out += Theme(
                anime = anime?.optJSONObject("title")?.optString("romaji")?.takeIf { it.isNotBlank() } ?: anime?.optString("slug").orEmpty(),
                slug = t.optString("slug").takeIf { it.isNotBlank() && it != "null" }
                    ?: (t.optString("type") + (t.optInt("sequence", 0).takeIf { it > 0 } ?: "")),
                title = title,
                titleNative = song.optJSONObject("title")?.optString("native")?.takeIf { it.isNotBlank() && it != "null" },
                artists = artists,
                video = videoLink,
                audio = audioLink,
                resolution = best.optInt("resolution"),
                cover = cover,
            )
        }
        return out
    }

    private fun rest(q: String): List<Theme>? {
        val url = "$API/search?q=" + URLEncoder.encode(q, "UTF-8") +
            "&fields%5Bsearch%5D=animethemes" +
            "&include%5Banimetheme%5D=" + URLEncoder.encode("anime.images,song.artists,animethemeentries.videos", "UTF-8") +
            "&page%5Blimit%5D=15"
        val body = runCatching {
            Http.client.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use {
                if (it.isSuccessful) it.body?.string() else {
                    TrackLog.w(TAG, "AnimeThemes: search answered ${it.code}")
                    null
                }
            }
        }.getOrNull() ?: return null
        return runCatching { parse(JSONObject(body)) }.getOrElse {
            TrackLog.w(TAG, "AnimeThemes: unreadable answer: ${it.message}")
            null
        }
    }

    private fun parse(root: JSONObject): List<Theme> {
        val list = root.optJSONObject("search")?.optJSONArray("animethemes") ?: root.optJSONArray("animethemes") ?: return emptyList()
        val out = ArrayList<Theme>()
        for (i in 0 until list.length()) {
            val t = list.optJSONObject(i) ?: continue
            val anime = t.optJSONObject("anime")
            val song = t.optJSONObject("song") ?: continue
            val title = song.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val artists = (song.optJSONArray("artists") ?: JSONArray()).let { a ->
                (0 until a.length()).mapNotNull { k ->
                    val o = a.optJSONObject(k) ?: return@mapNotNull null
                    // The credit as the theme gives it ("as" a character), and the singer's own name.
                    listOfNotNull(
                        o.optString("name").takeIf { it.isNotBlank() },
                        o.optJSONObject("artistsong")?.optString("as")?.takeIf { it.isNotBlank() && it != "null" },
                    )
                }.flatten()
            }
            val cover = anime?.optJSONArray("images")?.let { imgs ->
                (0 until imgs.length()).mapNotNull { imgs.optJSONObject(it) }
                    .sortedBy { if (it.optString("facet").contains("Small", true)) 0 else 1 }
                    .firstNotNullOfOrNull { it.optString("link").takeIf { l -> l.startsWith("http") } }
            }
            // The best video of its first version: the highest resolution, a creditless one
            // (no text over the picture, under the lyrics) when there are two alike.
            val entries = t.optJSONArray("animethemeentries") ?: continue
            val videos = (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }
                .sortedBy { it.optInt("version", 1).coerceAtLeast(1) }
                .flatMap { e -> e.optJSONArray("videos")?.let { v -> (0 until v.length()).mapNotNull { v.optJSONObject(it) } }.orEmpty() }
            val best = videos.maxWithOrNull(compareBy<JSONObject>({ it.optInt("resolution") }, { if (it.optBoolean("nc")) 1 else 0 }))
                ?: continue
            val link = best.optString("link").takeIf { it.startsWith("http") }
                ?: best.optString("basename").takeIf { it.isNotBlank() }?.let { "https://v.animethemes.moe/$it" }
                ?: continue
            val base = link.substringAfterLast('/').substringBeforeLast('.')
            out += Theme(
                anime = anime?.optString("name").orEmpty(),
                slug = t.optString("slug").ifBlank { t.optString("type") + t.optInt("sequence", 1) },
                title = title,
                titleNative = song.optString("title_native").takeIf { it.isNotBlank() && it != "null" },
                artists = artists.distinct(),
                video = link,
                audio = "https://a.animethemes.moe/$base.ogg",
                resolution = best.optInt("resolution"),
                cover = cover,
            )
        }
        return out
    }

    // ── Loose matching: romaji spellings, kanji and romaji ──

    /** Spelling folded: Hepburn and Kunrei and English habits alike — "Rica" is "Rika". */
    private fun fold(s: String): String {
        val romaji = JapaneseReading.romaji(s) ?: s
        var k = JapaneseReading.soundKey(romaji)
        for ((a, b) in listOf("ck" to "k", "c" to "k", "q" to "k", "l" to "r", "v" to "b", "ph" to "f", "x" to "ks", "y" to "i", "h" to "")) {
            k = k.replace(a, b)
        }
        return k.replace(Regex("(.)\\1+"), "$1")
    }

    private fun titleKeys(s: String): Set<String> =
        (runCatching { OwnFileMatcher.allKeys(s) }.getOrDefault(emptySet()).map { it.removePrefix("~") } + fold(s))
            .filter { it.length >= 2 }.toSet()

    internal fun sameTitle(song: Song, t: Theme): Boolean = sameTitle(listOf(song.title), t)

    /** Whether a song that goes by [names] has [t]'s title. */
    internal fun sameTitle(names: List<String>, t: Theme): Boolean {
        val mine = names.flatMap(::titleKeys).toSet()
        val theirs = titleKeys(t.title) + (t.titleNative?.let(::titleKeys) ?: emptySet())
        val foldedMine = mine.map(::fold).toSet()
        val foldedTheirs = theirs.map(::fold).toSet()
        return mine.any { it in theirs } || foldedMine.any { it.length >= 3 && it in foldedTheirs }
    }

    private fun nameWords(s: String): Set<String> =
        s.split(Regex("[\\s,&/、・()（）]+|\\bfeat\\.?|\\bcv[.:]?", RegexOption.IGNORE_CASE))
            .map { fold(it) }.filter { it.length >= 2 }.toSet()

    /** Whether someone in [t]'s credits is someone in [song]'s, any order, loosely spelt. */
    internal fun sameArtist(song: Song, t: Theme): Boolean {
        val mine = song.artist.split(',', '&', '、').map { it.trim() }.filter { it.isNotEmpty() }
        if (mine.isEmpty() || mine.all { com.music.bitchord.data.sources.TrackMatcher.isPlaceholderArtist(it) }) return true
        val theirs = t.artists
        if (theirs.isEmpty()) return true
        return mine.any { m ->
            val mw = nameWords(m)
            val mk = fold(m)
            theirs.any { a ->
                val aw = nameWords(a)
                fold(a) == mk || (mw.isNotEmpty() && aw.isNotEmpty() && (mw.containsAll(aw) || aw.containsAll(mw))) ||
                    // A kanji name against its romaji, read in the dictionary.
                    JapaneseReading.romajiWords(m)?.map(::fold)?.toSet()?.let { it.isNotEmpty() && it == aw } == true ||
                    JapaneseReading.romajiWords(a)?.map(::fold)?.toSet()?.let { it.isNotEmpty() && it == mw } == true
            }
        }
    }

    /**
     * [song]'s theme on AnimeThemes, when it is one: the same title and the same singer
     * (both loosely), asked under its title and under its title with the singer. Null when it
     * has none; throws when it couldn't be asked.
     */
    suspend fun bestFor(song: Song): Theme? {
        val artist = song.artist.split(',', '&').firstOrNull()?.trim().orEmpty()
        val base = song.title.replace(Regex("\\s*[(\\[（【].*?[)\\]）】]\\s*"), " ").trim().ifBlank { song.title }
        val queries = listOf(base, "$base $artist").map { it.trim() }.distinct()
        for (q in queries) {
            val hit = searchOrThrow(q).firstOrNull { sameTitle(song, it) && sameArtist(song, it) }
            if (hit != null) {
                TrackLog.d(TAG, "AnimeThemes: '${song.title}' is ${hit.label} ('${hit.title}' by ${hit.artists.joinToString()}, ${hit.resolution}p)")
                return hit
            }
        }
        return null
    }

    /** [themes] with [song]'s own first: same title and singer, then same title, then the rest. */
    fun ranked(song: Song, themes: List<Theme>): List<Theme> =
        themes.withIndex().sortedWith(compareByDescending<IndexedValue<Theme>> { (_, t) ->
            val title = sameTitle(song, t)
            (if (title) 2 else 0) + (if (title && sameArtist(song, t)) 1 else 0)
        }.thenBy { it.index }).map { it.value }

    /** A saved theme as a video-mode reference: the WebM and its Ogg, together. */
    fun encode(t: Theme): String = t.video + "|" + t.audio

    /** BitChord Audio: until when AnimeThemes' file server is left alone after it answered "busy". */
    @Volatile private var busyUntil = 0L

    /** BitChord Audio: AnimeThemes answered "busy" (503/429): its videos wait 20 minutes. */
    fun busy() {
        busyUntil = System.currentTimeMillis() + 20 * 60_000L
    }

    /** BitChord Audio: whether AnimeThemes' videos are to be left for now. */
    fun resting(): Boolean = System.currentTimeMillis() < busyUntil

    fun videoOf(id: String): String = id.substringBefore('|')
    fun audioOf(id: String): String? = id.substringAfter('|', "").ifBlank { null }
}
