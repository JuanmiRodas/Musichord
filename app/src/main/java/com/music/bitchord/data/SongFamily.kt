package com.music.bitchord.data

import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.names.NameSources
import com.music.bitchord.data.names.NameSources.objects
import com.music.bitchord.data.sources.OwnFileMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: a song's family, for "Appears on…":
 *  - the albums this very recording is on ([AlbumAppearances], with their covers);
 *  - its other performances by the same artist — live, acoustic, remix, a TV-size cut —
 *    from your likes, your library and YouTube Music;
 *  - the same song by other artists: only what MusicBrainz says is the same *work*
 *    (one composition, every recording of it), so a shared title alone never counts.
 */
object SongFamily {

    private const val TAG = "BitChord"

    data class Other(val title: String, val artist: String, val album: String?, val song: Song?)

    private fun seconds(s: Song): Int? = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    private fun sameTitle(a: String, b: String): Boolean {
        val ka = OwnFileMatcher.allKeys(a)
        return OwnFileMatcher.allKeys(b).any { it in ka }
    }

    // ── BitChord Audio: related artists (an artist's units and projects: Yuki Kajiura and
    // FictionJunction) — from YouTube Music's artist page, kept in the family file. ──────

    private val related = ConcurrentHashMap<String, Set<String>>()

    suspend fun relatedTo(artist: String): Set<String> {
        val k = OwnFileMatcher.key(artist.split(",", "&", " feat").first())
        if (k.isEmpty()) return emptySet()
        related[k]?.let { return it }
        val names = runCatching {
            val id = YtMusicRepository.findArtistPageId(artist).getOrNull() ?: return@runCatching emptySet<String>()
            val page = YtMusicRepository.artistPage(id).getOrNull() ?: return@runCatching emptySet<String>()
            page.sections.flatMap { it.items }.filter { it.browseId?.startsWith("UC") == true }.map { it.title }.toSet()
        }.getOrDefault(emptySet())
        related[k] = names
        scheduleSave()
        return names
    }

    private fun relatedArtist(a: String, b: String): Boolean {
        val k = OwnFileMatcher.key(a.split(",", "&", " feat").first())
        val kb = OwnFileMatcher.key(b.split(",", "&", " feat").first())
        return related[k]?.any { OwnFileMatcher.sameArtist(it, b) } == true || related[kb]?.any { OwnFileMatcher.sameArtist(it, a) } == true
    }

    private fun ownPool(): List<Song> =
        LikedMusicCache.likedSongs.value +
            runCatching { com.music.bitchord.data.webdav.WebDavRepository.library() }.getOrDefault(emptyList()) +
            OwnLibrary.uploads.value

    /**
     * [song]'s other performances: the same artist's (or a related one's — a unit, a
     * project) other recordings — live, acoustic, remix, other concerts — and other
     * artists' versions something vouches for: a tribute or covers release says so, or
     * the artist is one of [vouched] (who sang the original, who recorded the same work).
     * A live recording of the same title in your own music counts whoever is credited.
     *
     * In order: the artist's own, then who sang the original, then the other artists by
     * how much they are played, and last the karaoke and tribute copies.
     */
    fun performancesAmong(song: Song, pool: List<Song>, own: Set<String>, vouched: Collection<String> = emptyList()): List<Song> {
        val titled = pool.filter { it.videoId != song.videoId && !it.isVideo && sameTitle(song.title, it.title) }
        val first = originals(song, titled, vouched)
        val sure = first + vouched
        fun mine(s: Song) = OwnFileMatcher.sameArtist(song.artist, s.artist) || relatedArtist(song.artist, s.artist)
        fun oneOf(names: Collection<String>, s: Song) = names.any { OwnFileMatcher.sameArtist(it, s.artist) }

        // The original and the other artists' real versions: one copy each, the studio one first.
        // Two artists are two recordings, even when both last the same.
        val others = titled.filter { !imitation(it) && !mine(it) && oneOf(sure, it) }
            .sortedWith(
                compareBy<Song> { OwnFileMatcher.kindsOf(it.title, it.albumName).size }
                    .thenBy { if (it.videoId in own) 0 else 1 }
                    .thenByDescending { it.plays ?: 0L },
            )
            .fold(ArrayList<Song>()) { kept, s -> if (kept.none { OwnFileMatcher.sameArtist(it.artist, s.artist) }) kept += s; kept }
        val copies = titled.filter { s ->
            !mine(s) && !oneOf(others.map { it.artist }, s) &&
                (coverOf(song, s) && ofThisSong(song, s, sure) || (s.videoId in own && "live" in OwnFileMatcher.kindsOf(s.title, s.albumName)))
        }
        fun different(s: Song) = !OwnFileMatcher.sameRecording(song.title, song.albumName, seconds(song), s.title, s.albumName, seconds(s))

        val rank = compareBy<Song> { s ->
            when {
                mine(s) -> 0
                oneOf(first, s) && !imitation(s) -> 1
                !imitation(s) -> 2
                else -> 3
            }
        }.thenByDescending { if (mine(it)) 0L else it.plays ?: 0L }
        return (titled.filter { mine(it) && different(it) } + others + copies.filter(::different))
            .distinctBy { it.videoId }
            .sortedWith(rank)
            .distinctBy { s ->
                (if (mine(s) || imitation(s)) "" else OwnFileMatcher.key(s.artist) + "|") +
                    OwnFileMatcher.kindsOf(s.title, s.albumName).sorted().joinToString() + "|" + s.albumName.orEmpty().lowercase() + "|" + ((seconds(s) ?: 0) / 3)
            }
            .take(20)
    }

    // ── BitChord Audio: whose song it is. A karaoke or tribute copy always says it; the
    // original itself never does, so it is found through what the copies say. ─────────

    private const val NAME = """['"‘“]?([^)\]}（）】"”•|~]+)"""
    private val NAMES_ORIGINAL = listOf(
        Regex("""\b(?:originally|as)\s+(?:performed|recorded|sung|made\s+(?:famous|popular))\s+by\s+$NAME""", RegexOption.IGNORE_CASE),
        Regex("""\bin\s+the\s+style\s+of\s+$NAME""", RegexOption.IGNORE_CASE),
        Regex("""\bmade\s+(?:famous|popular)\s+by\s+$NAME""", RegexOption.IGNORE_CASE),
        Regex("""\btribute\s+to\s+$NAME""", RegexOption.IGNORE_CASE),
        Regex("""(?:原曲|オリジナル)(?:歌手|アーティスト)?\s*[:：]\s*$NAME"""),
    )
    private val NAME_ENDS = Regex("""\s*[,:]?\s*(?:\bvol(?:ume)?\b|\bpt\b|\bpart\b|\s[-–—]\s|\bkaraoke\b|\binstrumental\b).*$""", RegexOption.IGNORE_CASE)
    private val SOUNDS_LIKE = Regex("""\bsound[\s-]?a[\s-]?likes?\b|\bbacking tracks?\b""", RegexOption.IGNORE_CASE)

    /** The artist [s]'s title or album says the song is from: "(Originally Performed By X)", "A Tribute to X". */
    internal fun originalNamedBy(s: Song): String? = listOf(s.title, s.albumName.orEmpty()).firstNotNullOfOrNull { text ->
        NAMES_ORIGINAL.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1) }
            ?.replace(NAME_ENDS, "")?.trim(' ', '\'', '’', '‘', ',', '.')?.takeIf { it.length >= 2 }
    }

    /** A copy made to pass for another's: karaoke, a tribute, a sound-alike. */
    private fun imitation(s: Song): Boolean =
        OwnFileMatcher.kindsOf(s.title, s.albumName).let { "tribute" in it || "karaoke" in it } ||
            SOUNDS_LIKE.containsMatchIn(s.title + " " + s.albumName.orEmpty()) || originalNamedBy(s) != null

    /**
     * Whether a title is long enough that two songs hardly share it: "I Should Be So Lucky"
     * is one song, "Happy" or "Without You" are many.
     */
    internal fun tellingTitle(title: String): Boolean {
        val bare = com.music.bitchord.data.dna.SongDna.bareTitle(title)
        return if (OwnFileMatcher.hasCjk(bare)) OwnFileMatcher.key(bare).length >= 6
        else bare.split(Regex("""\s+""")).count { w -> w.any(Char::isLetterOrDigit) } >= 4
    }

    /**
     * Who sang [song] first, other than its own artist, from what the copies in [titled] name.
     * With a common title ([tellingTitle]) they may speak of another song: only a name that is
     * also in [vouched] counts.
     */
    private fun originals(song: Song, titled: List<Song>, vouched: Collection<String>): List<String> {
        val telling = tellingTitle(song.title)
        return (listOf(song) + titled).mapNotNull(::originalNamedBy).distinctBy { OwnFileMatcher.key(it) }
            .filter { n -> !OwnFileMatcher.sameArtist(n, song.artist) && (telling || vouched.any { OwnFileMatcher.sameArtist(it, n) }) }
    }

    /** A copy that names whose song it is, under a common title, is only a version when that is this song's family. */
    private fun ofThisSong(song: Song, copy: Song, sure: Collection<String>): Boolean {
        val named = originalNamedBy(copy) ?: return true
        return tellingTitle(song.title) || OwnFileMatcher.sameArtist(named, song.artist) || sure.any { OwnFileMatcher.sameArtist(it, named) }
    }

    /** Artists known to have recorded this very song: Genius's "cover of", MusicBrainz's same work. */
    private fun vouchedFor(song: Song): List<String> =
        com.music.bitchord.data.dna.SongDna.cached(song)?.relations.orEmpty()
            .filter { it.kind == com.music.bitchord.data.dna.SongDna.COVER_OF || it.kind == com.music.bitchord.data.dna.SongDna.COVERED_BY }
            .map { it.artist }.filter { it.isNotBlank() } +
            index[familyKey(song)]?.second.orEmpty().map { it.artist }

    /** [others] without the artists whose version is already among [performances]. */
    fun notAmong(others: List<Other>, performances: List<Song>): List<Other> =
        others.filter { o -> performances.none { !imitation(it) && OwnFileMatcher.sameArtist(it.artist, o.artist) } }

    /** Ready at once when the background mapping ([mapAll]) has been through this song. */
    fun cachedPerformances(song: Song): List<Song>? {
        if (!loaded) { bg.launch { ensureLoaded() }; return null }
        return index[familyKey(song)]?.first
    }
    fun cachedOthers(song: Song): List<Other>? {
        if (!loaded) { bg.launch { ensureLoaded() }; return null }
        return index[familyKey(song)]?.second
    }

    /** The same artist's other recordings of [song]: live, acoustic, remix… and other concerts. */
    suspend fun performances(song: Song): List<Song> = withContext(Dispatchers.IO) {
        ensureLoaded()
        runCatching { relatedTo(song.artist) }
        val pool = ArrayList<Song>()
        pool += LikedMusicCache.likedSongs.value
        // Only those of its title: the rest of the library is never its other performance.
        runCatching { pool += com.music.bitchord.data.webdav.WebDavRepository.findAll { sameTitle(song.title, it.title) } }
        pool += OwnLibrary.uploads.value
        val found = found(song)
        pool += found
        val own = HashSet<String>().apply {
            com.music.bitchord.data.webdav.WebDavRepository.forEachLight { add(it.videoId) }
            OwnLibrary.uploads.value.forEach { add(it.videoId) }
        }
        val vouched = vouchedFor(song)
        // Named by the copies but not among what was found: asked for by name.
        val missing = originals(song, pool.filter { sameTitle(song.title, it.title) }, vouched).take(2)
            .filter { n -> pool.none { !it.isVideo && !imitation(it) && sameTitle(song.title, it.title) && OwnFileMatcher.sameArtist(n, it.artist) } }
        for (n in missing) pool += songsFor("${com.music.bitchord.data.dna.SongDna.bareTitle(song.title)} $n")
        performancesAmong(song, pool, own, vouched).also { remember(song, perf = it) }
    }

    /** What YouTube Music finds for [song], asked once for its performances and for who sang it first. */
    private val foundFor = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<List<Song>>>()

    private suspend fun found(song: Song): List<Song> {
        if (foundFor.size > 40) foundFor.clear()
        // The night's mark (if any) goes along, so its YouTube requests are paced.
        val mark = kotlin.coroutines.coroutineContext[YouTubeLimit.BackgroundKey] ?: kotlin.coroutines.EmptyCoroutineContext
        // Asked with the artist, and by the title alone (other artists' versions).
        val bare = song.title.replace(Regex("""\s*[(\[（【].*?[)\]）】]\s*"""), " ").trim()
        val asked = foundFor.computeIfAbsent(song.videoId) {
            bg.async(mark) { songsFor("${song.title} ${song.artist}") + songsFor(bare) }
        }
        return asked.await().also { if (it.isEmpty()) foundFor.remove(song.videoId, asked) }
    }

    private suspend fun songsFor(query: String): List<Song> = withTimeoutOrNull(8_000) {
        YtMusicRepository.search(query, SearchFilter.SONGS).getOrNull()
    }.orEmpty().mapNotNull { r ->
        when (r) {
            is SearchResult.Track -> r.song
            is SearchResult.TopTrack -> r.song
            else -> null
        }
    }

    // ── BitChord Audio: the family map — worked out in the background for your liked songs
    // and your library, kept in a database (copied to pCloud once a week). ─────

    const val FILE = "song_family.json"
    // BitChord Audio: kept compressed in SQLite (see PackedMap) — 36 MB family map lives on disk.
    private val index = com.music.bitchord.data.dna.PackedMap<Pair<List<Song>?, List<Other>?>, Int>(
        encode = { v -> familyJson(v) },
        decode = { o -> familyFrom(o) },
        // What is known, without opening the entry: 1 performances, 2 other songs.
        slim = { v -> (if (v.first != null) 1 else 0) or (if (v.second != null) 2 else 0) },
        freshUntil = { 0L },
        recent = 64,
        slimEncode = { it.toString() },
        slimDecode = { it.toInt() },
    )

    private fun familyJson(v: Pair<List<Song>?, List<Other>?>) = org.json.JSONObject().apply {
        v.first?.let { put("p", org.json.JSONArray(it.map(::songJson))) }
        v.second?.let { put("o", org.json.JSONArray(it.map { o -> org.json.JSONObject().apply { put("t", o.title); put("a", o.artist); o.album?.let { a -> put("al", a) } } })) }
    }

    private fun familyFrom(o: org.json.JSONObject): Pair<List<Song>?, List<Other>?> {
        val perf = o.optJSONArray("p")?.let { a -> (0 until a.length()).map { songFrom(a.getJSONObject(it)) } }
        val others = o.optJSONArray("o")?.let { a ->
            (0 until a.length()).map { val x = a.getJSONObject(it); Other(x.optString("t"), x.optString("a"), x.optString("al").ifBlank { null }, null) }
        }
        return perf to others
    }
    private var file: java.io.File? = null
    private val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO + JobCost("SongFamily"))
    @Volatile private var saveJob: kotlinx.coroutines.Job? = null
    @Volatile private var mapping: kotlinx.coroutines.Job? = null
    @Volatile private var loaded = false

    private fun familyKey(s: Song) = OwnFileMatcher.key(s.title) + "|" + OwnFileMatcher.key(s.artist) + "|" + s.albumName.orEmpty().lowercase() + "|" + ((seconds(s) ?: 0) / 3)

    private fun songJson(s: Song) = org.json.JSONObject().apply {
        put("v", s.videoId); put("t", s.title); put("a", s.artist)
        s.albumName?.let { put("al", it) }; s.albumId?.let { put("ai", it) }
        s.durationText?.let { put("d", it) }; s.thumbnailUrl?.let { put("th", it) }
    }

    private fun songFrom(o: org.json.JSONObject) = Song(
        videoId = o.optString("v"), title = o.optString("t"), artist = o.optString("a"),
        thumbnailUrl = o.optString("th").ifBlank { null }, durationText = o.optString("d").ifBlank { null },
        albumName = o.optString("al").ifBlank { null }, albumId = o.optString("ai").ifBlank { null },
    )

    @Volatile private var appContext: android.content.Context? = null

    fun init(context: android.content.Context) {
        appContext = context.applicationContext
        file = java.io.File(context.filesDir, FILE)
        index.attachDisk(context, "song_family.db")
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            load()
            loaded = true
        }
    }

    /** Read again (after a restore from pCloud). */
    fun load() {
        val f = file
        index.importIfNeeded(f) { onEntry ->
            val src = f?.takeIf { it.isFile } ?: return@importIfNeeded false
            com.music.bitchord.data.StreamJson.readEntries(
                src, "songs",
                onEntry = onEntry,
                onTop = { name, v ->
                    if (name == "related" && v is org.json.JSONObject) {
                        v.keys().forEach { k -> val a = v.getJSONArray(k); related[k] = (0 until a.length()).map { a.getString(it) }.toSet() }
                        index.putMeta("related", v.toString())
                    }
                },
            )
        }
        index.dropFile(f)
        if (related.isEmpty()) {
            index.getMeta("related")?.let { raw ->
                runCatching {
                    val v = org.json.JSONObject(raw)
                    v.keys().forEach { k -> val a = v.getJSONArray(k); related[k] = (0 until a.length()).map { a.getString(it) }.toSet() }
                }
            }
        }
        loaded = true
    }

    private fun remember(song: Song, perf: List<Song>? = null, others: List<Other>? = null) {
        ensureLoaded()
        val k = familyKey(song)
        val old = index[k]
        index[k] = (perf ?: old?.first) to (others ?: old?.second)
        scheduleSave()
    }

    private fun relatedJson() = org.json.JSONObject().apply { related.forEach { (k, v) -> put(k, org.json.JSONArray(v.toList())) } }

    /** The songs are in the database as they are learnt; the related artists, all at once shortly after. */
    private fun scheduleSave() {
        if (saveJob?.isActive == true) return
        saveJob = bg.launch {
            kotlinx.coroutines.delay(45_000)
            runCatching { index.putMeta("related", relatedJson().toString()) }
        }
    }

    /** BitChord Audio: all of it as compressed JSON, for the backup. False with nothing to send. */
    fun export(to: java.io.File): Boolean {
        ensureLoaded()
        if (index.size == 0) return false
        com.music.bitchord.data.StreamJson.writeEntries(to, org.json.JSONObject().put("related", relatedJson()), "songs", index.jsonEntries(), gzip = true)
        return true
    }

    val isEmpty: Boolean get() = index.stored == 0

    /**
     * Works the family out for every liked song and every song of your library, a little at a
     * time while the app runs: performances from what is on the phone at once (cheap), then —
     * for liked songs, slowly — YouTube Music's search and MusicBrainz's works.
     */
    fun mapAll() {
        if (mapping?.isActive == true) return
        mapping = bg.launch {
            kotlinx.coroutines.delay(60_000)
            // Until all is mapped: what is known already is skipped, so another night goes on from there.
            var done = false
            while (!done) {
                NightShift.work("song families", ready = ::wifi) { done = mapSome() }
                if (!done) kotlinx.coroutines.delay(60 * 60_000L)
            }
        }
    }

    private fun wifi() = com.music.bitchord.data.settings.AppSettings.meteredConnection.value == false

    /** True when every song was seen; false when the night ended first. */
    private suspend fun mapSome(): Boolean {
        ensureLoaded()
        val liked = LikedMusicCache.likedSongs.value
        // 1. Related artists, once per artist of your likes (YouTube Music, a request each).
        liked.map { it.artist }.distinctBy { OwnFileMatcher.key(it) }.take(400).let { artists -> for (a in artists) {
            val k = OwnFileMatcher.key(a.split(",", "&", " feat").first())
            if (k.isEmpty() || related[k] != null) continue
            // On Wi-Fi only: a request per artist is not for mobile data.
            if (!NightShift.breathe(::wifi)) return false
            runCatching { relatedTo(a) }
            kotlinx.coroutines.delay(1_500)
        } }
        // 2. Local performances for everything (no network). The library only held for this.
        val library = runCatching { com.music.bitchord.data.webdav.WebDavRepository.library() }.getOrDefault(emptyList())
        val pool = ownPool()
        val own = (library + OwnLibrary.uploads.value).mapTo(HashSet()) { it.videoId }
        var n = 0
        for (s in (liked + library).distinctBy { familyKey(it) }) {
            if (((index.slimOf(familyKey(s)) ?: 0) and 1) != 0) continue
            remember(s, perf = performancesAmong(s, pool, own))
            if (++n % 200 == 0) kotlinx.coroutines.yield()
        }
        TrackLog.d(TAG, "song family: performances mapped for $n songs")
        // 3. Liked songs: YouTube Music's other versions and MusicBrainz's other artists, slowly.
        var online = 0
        for (s in liked) {
            if (((index.slimOf(familyKey(s)) ?: 0) and 2) != 0) continue
            if (!NightShift.breathe(::wifi)) return false
            // First who else recorded it: that decides which versions found count.
            runCatching { byOtherArtists(s) }
            runCatching { performances(s) }
            online++
            kotlinx.coroutines.delay(3_000)
        }
        TrackLog.d(TAG, "song family: $online liked songs looked up online")
        return true
    }

    /**
     * Whether [b] (another artist's) is a version of [a]: one of them is on a tribute or
     * covers release, or says whose song it is ("原曲歌手", "originally by") — a shared
     * title alone is not enough.
     */
    private fun coverOf(a: Song, b: Song): Boolean {
        fun covers(s: Song) = OwnFileMatcher.kindsOf(s.title, s.albumName).let { "tribute" in it || "cover" in it } ||
            Regex("""原曲|originally|オリジナル歌手|カバー""", RegexOption.IGNORE_CASE).containsMatchIn(s.title + " " + s.albumName.orEmpty())
        return covers(a) || covers(b)
    }

    private val worksCache = ConcurrentHashMap<String, List<Other>>()

    /**
     * The same song recorded by other artists: [song]'s recording found on MusicBrainz, its
     * work (the composition), and every recording of that work credited to someone else.
     * When that recording has no work of its own there, the original's is used. Nothing when
     * MusicBrainz knows no work for either — a title alone is not enough.
     */
    suspend fun byOtherArtists(song: Song): List<Other> = withContext(Dispatchers.IO) {
        ensureLoaded()
        val cacheKey = OwnFileMatcher.key(song.title) + "|" + OwnFileMatcher.key(song.artist)
        worksCache[cacheKey]?.let { return@withContext it }
        // "None" is looked up again (once per run of the app): it may have been learnt with no answer.
        index[familyKey(song)]?.second?.takeIf { it.isNotEmpty() }?.let { return@withContext it }
        val result = lookUpWork(song) ?: return@withContext emptyList()
        worksCache[cacheKey] = result
        remember(song, others = result)
        result
    }

    /** Null when MusicBrainz didn't answer: that is not "nobody else recorded it". */
    private suspend fun lookUpWork(song: Song): List<Other>? {
        val title = song.title.replace(Regex("""\s*[(\[（【].*?[)\]）】]\s*"""), " ").trim()
        val vouched = vouchedFor(song)
        val first = originals(song, found(song).filter { sameTitle(song.title, it.title) }, vouched) +
            com.music.bitchord.data.dna.SongDna.cached(song)?.relations.orEmpty()
                .filter { it.kind == com.music.bitchord.data.dna.SongDna.COVER_OF && it.artist.isNotBlank() }.map { it.artist }
        val names = (listOf(song.artist) + first).distinctBy { OwnFileMatcher.key(it) }.take(3)
        var unanswered = false
        var workId: String? = null
        for (a in names) {
            val t = title
            val q = "recording:\"${NameSources.lucene(t)}\" AND artist:\"${NameSources.lucene(a.split(",", "&", " feat").first().trim())}\""
            val found = NameSources.getJson(NameSources.mb("recording", "query" to q, "limit" to "8"), musicBrainz = true)
            if (found == null) { unanswered = true; continue }
            val recordings = found.optJSONArray("recordings").objects().filter { it.optInt("score") >= 85 }
            for (r in recordings.take(4)) {
                val id = r.optString("id").takeIf { it.isNotBlank() } ?: continue
                val rec = NameSources.getJson(NameSources.mb("recording/$id", "inc" to "work-rels"), musicBrainz = true)
                if (rec == null) { unanswered = true; continue }
                workId = rec.optJSONArray("relations").objects()
                    .firstOrNull { it.optString("target-type") == "work" }
                    ?.optJSONObject("work")?.optString("id")?.takeIf { it.isNotBlank() }
                if (workId != null) break
            }
            if (workId != null) break
        }
        val work = workId ?: run {
            if (unanswered) return null
            TrackLog.d(TAG, "song family: no MusicBrainz work for '${song.title}' — no versions by others shown")
            return emptyList()
        }
        val browse = NameSources.getJson(
            NameSources.mb("recording", "work" to work, "inc" to "artist-credits+releases", "limit" to "100"),
            musicBrainz = true,
        ) ?: return null
        val others = browse.optJSONArray("recordings").objects().mapNotNull { r ->
            val credit = r.optJSONArray("artist-credit").objects().joinToString("") { c ->
                c.optString("name") + c.optString("joinphrase")
            }.trim()
            if (credit.isBlank() || OwnFileMatcher.sameArtist(song.artist, credit)) return@mapNotNull null
            val album = r.optJSONArray("releases").objects().firstOrNull()?.optString("title")
            Other(r.optString("title"), credit, album, null)
        }.groupBy { OwnFileMatcher.key(it.artist) }.values
            // Who sang it first, then who recorded it most, before the list is cut.
            .sortedWith(
                compareByDescending<List<Other>> { l -> first.any { OwnFileMatcher.sameArtist(it, l.first().artist) } }
                    .thenByDescending { it.size },
            )
            .map { it.first() }.take(25)
        TrackLog.d(TAG, "song family: '${song.title}' — work $work, ${others.size} other artists")
        return others
    }

    /** A YouTube Music copy of [other] to play: same title (any script), same artist. */
    suspend fun findToPlay(other: Other): Song? = withContext(Dispatchers.IO) {
        other.song ?: withTimeoutOrNull(8_000) {
            YtMusicRepository.search("${other.title} ${other.artist}", SearchFilter.SONGS).getOrNull()
        }.orEmpty().firstNotNullOfOrNull { r ->
            val s = when (r) {
                is SearchResult.Track -> r.song
                is SearchResult.TopTrack -> r.song
                else -> null
            } ?: return@firstNotNullOfOrNull null
            s.takeIf { sameTitle(other.title, it.title) && OwnFileMatcher.sameArtist(other.artist, it.artist) }
        }
    }
}
