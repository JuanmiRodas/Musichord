package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.library.CloudDocs
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.text.NameText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * BitChord Audio: an album's whole track list from the reference catalogues — Apple Music
 * (iTunes, Japan's store first), MusicBrainz and
 * Discogs (with your token) — for an album of yours YouTube Music doesn't have. Your songs
 * are put in their place on it, discs included, and the ones you are missing show greyed in
 * theirs: a tap looks for one to play.
 *
 * Only asked when such an album is opened, and kept for good — on the phone and in your
 * pCloud (`<CloudFolder>/album-references.json`, merged both ways), so any phone of yours
 * has it. Tracks you lack are found to play (and that kept too) when the album plays. A
 * list is only taken when most of your songs of the album are on it — never another album's.
 */
object AlbumReference {
    private const val TAG = "BitChord"
    private const val UA = "BitChordAudio/1.0 (https://github.com/JuanmiRodas/Musichord)"
    private const val TTL_MS = 3L * 24 * 3600 * 1000
    const val MISSING = "missing:"
    /** Lists kept before this were picked too loosely (a concert video's for its CD): asked again. */
    private const val VERSION = 7

    data class Track(
        val disc: Int, val number: Int, val title: String, val seconds: Int?, val artist: String? = null, val videoId: String? = null,
        /** The names other catalogues give this track and its artist (English, romaji, Japanese). */
        val aka: List<String> = emptyList(), val akaArtists: List<String> = emptyList(),
    ) {
        val names: List<String> get() = (listOf(title) + aka).distinct()
        val artists: List<String> get() = (listOfNotNull(artist) + akaArtists).distinct()
    }
    data class Reference(val source: String, val tracks: List<Track>, val cover: String? = null)

    @Volatile private var file: File? = null
    private val cache: JSONObject by lazy {
        runCatching { file?.takeIf { it.isFile }?.readText()?.let(::JSONObject) }.getOrNull() ?: JSONObject()
    }
    private val http by lazy { Http.client.newBuilder().callTimeout(12, TimeUnit.SECONDS).build() }
    private val brainz = Mutex()
    private val running = HashMap<String, kotlinx.coroutines.Deferred<Reference?>>()
    /** An English r that katakana doesn't sound ("spurt" → スパート supaato, "master" → masutaa). */
    // Compiled once: built on every comparison, they took most of an album page's layout.
    private val NOT_LATIN = Regex("""[^a-z0-9]""")
    private val MARKS = Regex("""\p{M}+""")
    private val M_LIP = Regex("""m(?=[bpm])""")
    private val INNER_H = Regex("""(?<=[a-z])h""")
    private val VOWELS = Regex("""[aeiouy]""")
    private val DOUBLED = Regex("""(.)\1+""")
    private val OU = Regex("""ou|oo""")
    private val CV = Regex("""\bCV\b""")
    private const val MEMO_MAX = 8_000
    private val soundsMemo = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val latinMemo = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val SILENT_R = Regex("""(?<=[aeiou])r(?![aeiouy])""")
    private val CJK = Regex("""[\p{IsHan}\p{IsHiragana}\p{IsKatakana}\p{IsHangul}]""")
    private val TALK = Regex("""(?i)^\s*(mc|talk|トーク|ＭＣ)\b|^\s*mc\s*[-#]?\s*\d*\s*$""")
    @Volatile private var lastBrainz = 0L

    fun init(context: Context) {
        file = File(context.applicationContext.filesDir, "album_references.json")
        syncScope.launch {
            delay(25_000)
            runCatching { pullFromCloud() }.onFailure { TrackLog.w(TAG, "album references: pCloud not read: ${it.message}") }
        }
    }

    private fun save() {
        synchronized(cache) { runCatching { file?.writeText(cache.toString()) } }
        pushSoon()
    }

    // ── Kept in pCloud too ──

    private val syncScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO + JobCost("AlbumReference"))
    @Volatile private var pushJob: kotlinx.coroutines.Job? = null

    private fun cloudDir(): String? = com.music.bitchord.data.webdav.CloudFolder.base()

    /** pCloud's copy merged in: what this phone lacks (or only knows as a miss) taken from it. */
    private suspend fun pullFromCloud() {
        if (!CloudDocs.active(DOC)) pullFromPcloud()
        CloudDocs.register(DOC, store)
    }

    private const val DOC = "album-references"

    /** On the sync server, an album at a time (it used to be all of them, 8 s after each change). */
    private val store = object : CloudDocs.Store {
        override fun snapshot(): Map<String, String> = synchronized(cache) {
            cache.keys().asSequence().toList().mapNotNull { k -> cache.optJSONObject(k)?.let { k to it.toString() } }.toMap()
        }

        override fun apply(changes: Map<String, String?>) = synchronized(cache) {
            for ((k, v) in changes) if (v == null) cache.remove(k) else runCatching { cache.put(k, JSONObject(v)) }
            runCatching { file?.writeText(cache.toString()) }
            Unit
        }
    }

    private suspend fun pullFromPcloud() {
        com.music.bitchord.data.webdav.CloudFolder.ready()
        val dir = cloudDir() ?: return
        val text = com.music.bitchord.data.webdav.WebDavClient.readText(dir + CLOUD_FILE, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, 32 * 1024 * 1024).getOrNull()
        val remote = text?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        var taken = 0
        var ours = 0
        synchronized(cache) {
            remote.keys().forEach { k ->
                val r = remote.optJSONObject(k) ?: return@forEach
                val l = cache.optJSONObject(k)
                val rHas = (r.optJSONArray("t")?.length() ?: 0) > 0 || r.has("p")
                if (l == null || ((l.optJSONArray("t")?.length() ?: 0) == 0 && rHas)) { cache.put(k, r); taken++ }
                else l.optJSONObject("p")?.let { lp -> r.optJSONObject("p")?.let { rp -> rp.keys().forEach { pk -> if (!lp.has(pk)) lp.put(pk, rp.get(pk)) } } }
            }
            cache.keys().forEach { k -> if (!remote.has(k)) ours++ }
            runCatching { file?.writeText(cache.toString()) }
        }
        if (taken > 0) TrackLog.d(TAG, "album references: $taken taken from pCloud")
        if (ours > 0) pushSoon()
    }

    private fun pushSoon() {
        CloudDocs.changed(DOC, 20_000)
        if (CloudDocs.active(DOC)) return
        if (cloudDir() == null) return
        pushJob?.cancel()
        pushJob = syncScope.launch {
            delay(8_000)
            val dir = cloudDir() ?: return@launch
            val user = AppSettings.webdavUsername.value
            val pass = AppSettings.webdavPassword.value
            runCatching {
                com.music.bitchord.data.webdav.WebDavClient.ensureCollection(dir, user, pass)
                val bytes = synchronized(cache) { cache.toString() }.toByteArray(Charsets.UTF_8)
                com.music.bitchord.data.webdav.WebDavClient.putFile(dir + CLOUD_FILE, bytes.inputStream(), bytes.size.toLong(), "application/json", user, pass, overwrite = true)
            }.onFailure { TrackLog.w(TAG, "album references: not sent to pCloud: ${it.message}") }
        }
    }

    private const val CLOUD_FILE = "album-references.json"

    private fun get(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val b = Request.Builder().url(url).header("User-Agent", UA)
        headers.forEach { (k, v) -> b.header(k, v) }
        http.newCall(b.build()).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    }.getOrNull()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun key(s: String) = OwnFileMatcher.key(s)

    fun isMissing(song: Song) = song.videoId.startsWith(MISSING)

    /** A track of an album you lack, greyed in its place: [place] is the album among the kept lists, [at] the track in it. */
    internal fun missing(place: String, at: String, title: String, artist: String, album: String, cover: String?, seconds: Int?, number: Int) = Song(
        videoId = MISSING + place.replace(":", "") + ":" + at,
        title = title,
        artist = artist,
        thumbnailUrl = cover,
        albumName = album,
        durationText = seconds?.let { "%d:%02d".format(it / 60, it % 60) },
        trackNumber = number,
    )

    /**
     * BitChord Audio: where an album's list is kept — its name *and* its artist: "early best",
     * "Best" or "Greatest Hits" are many artists' albums, and one artist's list (and cover)
     * was given to another's album of the same name. A compilation (no one artist): its name.
     */
    private fun refKey(album: String, artist: String?): String =
        artist?.let { key(it) }?.takeIf { it.isNotEmpty() }?.let { key(album) + "|" + it } ?: key(album)

    /** The artist most of [songs] are by, as [complete] works it out (null for a compilation). */
    private fun mainArtist(songs: List<Song>): String? {
        if (songs.isEmpty()) return null
        val byArtist = songs.groupingBy { it.artist.split(',', '&', '、').first().trim() }.eachCount()
        return if (byArtist.size > 1 && byArtist.values.max() * 2 < songs.size) null else byArtist.maxByOrNull { it.value }?.key
    }

    // ── Your album, completed ──

    /**
     * [songs] (your songs of album [album]) laid out on the album's full track list, with
     * greyed rows for the ones you lack; [songs] unchanged when no reference fits (or none
     * answers within [waitMs] — the look-up carries on and is kept for next time).
     */
    suspend fun complete(album: String, songs: List<Song>, waitMs: Long = 6_000): List<Song> {
        if (songs.isEmpty() || album.isBlank()) return songs
        // A compilation (several artists) is looked up by its name alone.
        val artist = mainArtist(songs)
        // The look-up carries on past the wait (one per album at a time) and is kept: a slow
        // catalogue fills the page the next time it opens instead of never.
        val job = synchronized(running) {
            running[refKey(album, artist)]?.takeIf { it.isActive } ?: syncScope.async { find(album, artist, songs) }.also { j ->
                running[refKey(album, artist)] = j
                j.invokeOnCompletion { synchronized(running) { running.remove(refKey(album, artist), j) } }
            }
        }
        val ref = withTimeoutOrNull(waitMs) { job.await() } ?: cached(album, artist)?.takeIf { fits(it, songs) } ?: return songs
        // BitChord Audio: off the main thread — the layout compares against the whole library
        // (33,000 files) and held the screen long enough for Android to call it not responding.
        return withContext(Dispatchers.Default) { layOut(ref, album, artist, songs) }
    }

    private fun layOut(ref: Reference, album: String, artist: String?, songs: List<Song>): List<Song> {
        val left = songs.toMutableList()
        val cover = ref.cover ?: songs.firstNotNullOfOrNull { it.thumbnailUrl }
        val out = ArrayList<Song>()
        // The same song kept under another album name (downloaded on the phone from YouTube
        // Music, a single or a best-of in pCloud): shown — and played — in its place, when it is
        // surely that recording: same artist, same length (±6 s). Never for a live album, whose
        // takes only its own files are.
        val live = OwnFileMatcher.isLiveRelease(album)
        val elsewhere: List<Song> by lazy {
            if (live) emptyList() else {
                val saved = runCatching { com.music.bitchord.download.Downloads.savedMetadataSongs() }.getOrDefault(emptyList())
                val ids = songs.mapTo(HashSet()) { it.videoId }
                // Only those as long as a listed track, and that could be it by name or by artist.
                val lengths = ref.tracks.mapNotNull { it.seconds }.flatMapTo(HashSet()) { (it - 6)..(it + 6) }
                val library = com.music.bitchord.data.webdav.WebDavRepository.ofLength(lengths) { s ->
                    ref.tracks.any { t -> surely(t, s) || byContext(t, s, artist) }
                }
                (saved + library + LikedMusicCache.likedSongs.value).filter { it.videoId !in ids && !OwnFileMatcher.isLiveRelease(it.albumName.orEmpty()) }
            }
        }
        val used = HashSet<String>()
        val linked = HashMap<Track, Song>()
        // Every listed track against every song of yours that could be it, best pairs first: a
        // song goes to the track it fits best, not to the first that will have it. Your songs
        // kept elsewhere only when surely that recording (its artist, or its very name within 3 s).
        val byLength = elsewhere.groupBy { secondsOf(it) }
        val pairs = ArrayList<Triple<Track, Song, Int>>()
        for (t in ref.tracks) {
            for (s in left) fit(t, s)?.let { pairs += Triple(t, s, it + 5) }
            val sec = t.seconds ?: continue
            for (x in (sec - 6)..(sec + 6)) for (s in byLength[x].orEmpty()) {
                if (surely(t, s)) fit(t, s)?.let { pairs += Triple(t, s, it) }
            }
        }
        val taken = HashSet<String>()
        for ((t, s, _) in pairs.sortedByDescending { it.third }) {
            if (t in linked || s.videoId in taken) continue
            linked[t] = s; taken += s.videoId
            if (!left.remove(s)) used += s.videoId
        }
        // By context: a listed track still unlinked, and one of yours (here or kept elsewhere)
        // by the very same artist credit, the same length (±3 s), that no other unlinked track could be —
        // the same song under another name (a romanisation, a translation: "Taipu: wairudo"
        // for your "TYPE:WILD"). Never on a live album.
        if (!live) {
            val open = ref.tracks.filter { it !in linked && it.seconds != null }
            fun near(t: Track, s: Song) = byContext(t, s, artist)
            for (t in open) {
                val cands = (left + elsewhere.filter { it.videoId !in taken }).filter { near(t, it) }.distinctBy { it.videoId }
                val one = cands.singleOrNull() ?: continue
                if (open.count { it !in linked && near(it, one) } != 1) continue
                // Not one whose name is another listed track's.
                if (ref.tracks.any { o -> o != t && o.names.any { sameName(it, one.title) } }) continue
                linked[t] = one; taken += one.videoId
                if (!left.remove(one)) used += one.videoId
                TrackLog.d(TAG, "album '$album': '${t.title}' taken to be your '${one.title}' (same artist and length)")
            }
        }
        for (t in ref.tracks) {
            val mine = linked[t]
            if (mine != null) {
                out += mine.copy(trackNumber = t.number)
            } else {
                out += missing(
                    place = refKey(album, artist),
                    at = "${t.disc}:${t.number}",
                    title = t.title,
                    // The singer as a person's name where a catalogue gives one, not a role's credit.
                    artist = t.artists.firstOrNull { !CJK.containsMatchIn(it) && !CV.containsMatchIn(it) && '(' !in it }
                        ?: t.artist ?: artist ?: "",
                    album = album, cover = cover, seconds = t.seconds, number = t.number,
                )
            }
        }
        // Yours not on the list (a bonus track, another edition's) after it.
        out += left
        TrackLog.d(TAG, "album '$album': ${ref.source} lists ${ref.tracks.size} — you have ${songs.size - left.size} of them" +
            (if (left.isNotEmpty()) ", ${left.size} more of yours" else ""))
        return out
    }

    private fun secondsOf(s: Song) = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }?.fold(0) { a, p -> a * 60 + p }

    /**
     * A name and the names it carries: "Raibaru! (ライバル!)" is both "Raibaru!" and "ライバル!",
     * "ポケットにファンタジー - Pocket ni Fantasy" both halves, "Matsumoto rika (松本梨香)" both.
     */
    private val variantsMemo = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private val keysMemo = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    private val skeletonMemo = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val artistMemo = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** A title's match keys, all its names' (worked out once per title). */
    private fun keysOf(title: String): Set<String> = keysMemo.also { if (it.size > MEMO_MAX) it.clear() }.getOrPut(title) {
        variants(title).flatMap { OwnFileMatcher.allKeys(it) + key(it) }.toSet()
    }

    private val TWO_NAMES = Regex("""^(.+?)\s*[(（\[【]([^)）\]】]+)[)）\]】]\s*$""")
    private val DASHED = Regex("""\s+[-–/]\s+""")
    private val CREDIT_SPLIT = Regex("""[\s,&＆×・/]+""")
    private val YEARS = Regex("""\b(19|20)\d\d\b""")

    private fun variants(name: String): List<String> = variantsMemo.also { if (it.size > MEMO_MAX) it.clear() }.getOrPut(name) { variantsOf(name) }

    private fun variantsOf(name: String): List<String> {
        val out = linkedSetOf(name.trim())
        TWO_NAMES.find(name.trim())?.let { m ->
            out += m.groupValues[1].trim(); out += m.groupValues[2].trim()
        }
        name.split(DASHED).takeIf { it.size == 2 }?.forEach { out += it.trim() }
        return out.filter { it.isNotBlank() }
    }

    /** Both names written the same way somewhere (one isn't only in a script the other lacks). */
    private fun comparable(a: String, b: String): Boolean = artistTokens(a).isNotEmpty() && artistTokens(b).isNotEmpty()

    /** An artist credit's names as sounds, one sorted list per way it's written (松本梨香 read as matsumoto rika). */
    private fun artistTokens(a: String): List<List<String>> = variants(a).mapNotNull { v ->
        val words = if (CJK.containsMatchIn(v)) com.music.bitchord.data.sources.JapaneseReading.romajiWords(v)?.toList().orEmpty()
        else v.split(CREDIT_SPLIT)
        words.map { skeleton(it) }.filter { it.isNotEmpty() }.sorted().takeIf { it.isNotEmpty() }
    }

    /** The very same artist credit — every name in it, in any order — not merely one of them in common. */
    private fun strictArtist(a: String, b: String): Boolean {
        val ta = artistTokens(a); val tb = artistTokens(b)
        return ta.any { it in tb }
    }

    /** One artist, however written: any of their names alike, given name and family name in either order. */
    private fun artistNear(a: String, b: String): Boolean {
        if (artistMemo.size > MEMO_MAX) artistMemo.clear()
        return artistMemo.getOrPut("$a\u0000$b") { artistNearOf(a, b) }
    }

    private fun artistNearOf(a: String, b: String): Boolean {
        if (OwnFileMatcher.sameArtist(a, b) || com.music.bitchord.data.sources.ArtistLinks.linked(a, b)) return true
        val va = variants(a); val vb = variants(b)
        for (x in va) for (y in vb) if (OwnFileMatcher.sameArtist(x, y)) return true
        return strictArtist(a, b)
    }

    /**
     * A name's consonants as heard: accents, vowels (which a katakana spelling adds and English
     * drops — "pokemommasutaa"/"Pokémon Master", "Taipu: wairudo"/"TYPE:WILD") and doubled
     * letters gone, l/r, c/k, v/b, m/n before a lip sound made one.
     */
    private fun skeleton(t: String): String = skeletonMemo.also { if (it.size > MEMO_MAX) it.clear() }.getOrPut(t) { skeletonOf(t) }

    private fun skeletonOf(t: String): String {
        var x = latin(t)
        x = x.replace(NOT_LATIN, "").replace(SILENT_R, "")
            .replace("ch", "\u0001").replace("ck", "k").replace('c', 'k').replace("\u0001", "ch")
            .replace("ph", "f").replace('l', 'r').replace('v', 'b').replace(M_LIP, "n")
            .replace(INNER_H, "").replace(VOWELS, "")
        return x.replace(DOUBLED, "$1")
    }

    /** [t] in Latin letters: kana and kanji read (アローラ → arora), accents gone; "" when it can't be read. */
    private fun latin(t: String): String = latinMemo.also { if (it.size > MEMO_MAX) it.clear() }.getOrPut(t) { latinOf(t) }

    private fun latinOf(t: String): String {
        var x = t
        if (CJK.containsMatchIn(x)) x = com.music.bitchord.data.sources.JapaneseReading.romaji(x) ?: com.music.bitchord.data.sources.TrackMatcher.romajiOf(x)
        x = java.text.Normalizer.normalize(x, java.text.Normalizer.Form.NFD).replace(MARKS, "").lowercase()
        return if (CJK.containsMatchIn(x)) "" else x
    }

    /** As heard, vowels kept: arora for both アローラ and "Alola". */
    private fun sounds(t: String): String = soundsMemo.also { if (it.size > MEMO_MAX) it.clear() }.getOrPut(t) {
        latin(t).replace(NOT_LATIN, "")
            .replace(SILENT_R, "").replace('l', 'r').replace("ck", "k").replace('c', 'k').replace('v', 'b')
            .replace(OU, "o").replace(DOUBLED, "$1")
    }

    private fun soundsAlike(x: String, y: String): Boolean {
        val sx = sounds(x)
        if (sx.length >= 3 && sx == sounds(y)) return true
        val a = skeleton(x); val b = skeleton(y)
        // A short name ("Raibaru!" / "Rival!": rbr) must sound the very same.
        if (a.length == 3 && a == b) return true
        if (a.length < 4 || b.length < 4) return false
        if (a == b) return true
        val d = levenshtein(a, b)
        return d <= 1 || d * 5 <= maxOf(a.length, b.length)
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    private fun words(t: String) = t.lowercase().split(NameText.NOT_WORD).filter { it.length >= 3 }.toSet()

    /** Of several of yours matching [t] (one song recorded twice, "1・2・3" by two acts), the nearest in length. */
    private fun closest(t: Track, candidates: List<Song>): Song? =
        if (candidates.size <= 1 || t.seconds == null) candidates.firstOrNull()
        else candidates.minByOrNull { s -> secondsOf(s)?.let { kotlin.math.abs(it - t.seconds) } ?: Int.MAX_VALUE }

    /** One of yours is this listed track: the title in any script, or a shared word and the same length (±3 s). */
    private fun matches(t: Track, s: Song): Boolean = fit(t, s) != null

    /**
     * How surely your [s] is the listed [t] — null when it isn't. Its name first (any of the
     * names the catalogues give it, as written or as it sounds); then its artist, which may
     * differ in a credit ("Ookido hakase (CV: …)" for the singer) only when the length is the
     * same within 3 s — and which picks between two takes of one song ("Mezase Pokémon
     * Master" by Rica Matsumoto and by Whiteberry); then its length.
     */
    /** Whether [s], kept elsewhere, is surely the listed track [t]: its artist, or its very name within 3 s. */
    private fun surely(t: Track, s: Song): Boolean {
        val d = kotlin.math.abs((t.seconds ?: return false) - (secondsOf(s) ?: return false))
        if (d > 6) return false
        val f = fit(t, s) ?: return false
        return f >= 140 || f >= 90 && d <= 3
    }

    /** Whether [s] is by the very artist of [t] ([artist] when the list names none) and as long, whatever it is called. */
    private fun byContext(t: Track, s: Song, artist: String?): Boolean {
        val a = t.seconds ?: return false
        val b = secondsOf(s) ?: return false
        val by = t.artists.ifEmpty { listOfNotNull(artist) }
        return kotlin.math.abs(a - b) <= 3 && by.any { strictArtist(it, s.artist) }
    }

    private fun fit(t: Track, s: Song): Int? {
        val a = t.seconds
        val b = secondsOf(s)
        val d = if (a != null && b != null) kotlin.math.abs(a - b) else null
        // Same title, other recording: a live take against the studio cut runs a different length.
        if (d != null && d > 20) return null
        val ks = keysOf(s.title)
        val exact = t.names.any { n -> keysOf(n).any { it.isNotEmpty() && it in ks } }
        val sound = !exact && d != null && d <= 6 && t.names.any { n -> variants(n).any { x -> variants(s.title).any { y -> soundsAlike(x, y) } } }
        val word = !exact && !sound && d != null && d <= 3 && t.names.any { n -> (words(n) + keysOf(n)).any { it in (words(s.title) + ks) } }
        val by = t.artists
        val artistOk = by.any { artistNear(it, s.artist) }
        val artistOff = !artistOk && by.any { comparable(it, s.artist) }
        // Named only in another script, nothing else to go on: the same artist, within 2 s.
        val script = !exact && !sound && !word && d != null && d <= 2 && artistOk &&
            t.names.any { CJK.containsMatchIn(it) } != CJK.containsMatchIn(s.title)
        var score = when { exact -> 100; sound -> 80; word -> 60; script -> 40; else -> return null }
        if (artistOk) score += 50
        else if (artistOff) { if (d == null || d > 3) return null; score -= 30 }
        if (sound && !artistOk && (d == null || d > 3)) return null
        return score - 2 * (d ?: 5)
    }

    /**
     * How well [ref] is this album, or null when it isn't: most of your songs (and at least
     * one) are on it, and where your files carry track numbers, they are at those numbers on
     * it — a concert video's list (talks, encores) or another edition puts them elsewhere.
     */
    private fun score(ref: Reference, songs: List<Song>): Int? = score(ref, songs, null)

    /** Why a list was or wasn't taken, for the log. */
    private fun explain(ref: Reference, songs: List<Song>): String {
        val why = StringBuilder()
        score(ref, songs, why)
        return "${ref.source} (${ref.tracks.size} tracks): $why"
    }

    private fun score(ref: Reference, songs: List<Song>, why: StringBuilder?): Int? {
        if (ref.tracks.isEmpty()) return null
        var hit = 0
        var placed = 0
        var numbered = 0
        for (s in songs) {
            val t = ref.tracks.filter { matches(it, s) }.let { ts ->
                val b = secondsOf(s)
                if (ts.size <= 1 || b == null) ts.firstOrNull() else ts.minByOrNull { it.seconds?.let { a -> kotlin.math.abs(a - b) } ?: Int.MAX_VALUE }
            } ?: continue
            hit++
            val n = s.trackNumber ?: continue
            numbered++
            if (n == t.number) placed++
        }
        why?.append("$hit of your ${songs.size} found, $placed of $numbered numbered at their number")
        if (hit == 0 || hit * 10 < songs.size * 6) return null
        if (numbered >= 2 && placed * 10 < numbered * 7) return null
        // Most placed, then most found, then the list closest in size to what you have.
        return placed * 10_000 + hit * 100 - minOf(99, kotlin.math.abs(ref.tracks.size - songs.size))
    }

    private fun fits(ref: Reference, songs: List<Song>) = score(ref, songs) != null

    /** BitChord Audio: album [album]'s whole track list as kept here, when it fits [songs] (no look-up). */
    fun knownTracks(album: String, songs: List<Song>): List<Track>? =
        if (songs.isEmpty() || album.isBlank()) null else cached(album, mainArtist(songs))?.takeIf { fits(it, songs) }?.tracks

    /** BitChord Audio: the songs of album [album] missing from [songs], when a fitting reference is kept here (no look-up). */
    fun knownMissing(album: String, songs: List<Song>): List<Song>? {
        if (songs.isEmpty() || album.isBlank()) return null
        val ref = cached(album, mainArtist(songs))?.takeIf { fits(it, songs) } ?: return null
        return runCatching { layOut(ref, album, null, songs).filter(::isMissing) }.getOrNull()
    }

    // ── The catalogues ──

    private fun cached(album: String, artist: String?): Reference? = cachedAt(refKey(album, artist))

    private fun cachedAt(k: String): Reference? {
        val o = synchronized(cache) { cache.optJSONObject(k) }?.takeIf { it.optInt("v") == VERSION } ?: return null
        val a = o.optJSONArray("t")?.takeIf { it.length() > 0 } ?: return null
        return Reference(o.optString("s"), (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            Track(it.optInt("d", 1), it.optInt("n"), it.optString("t"), it.optInt("l").takeIf { l -> l > 0 }, it.optString("a").takeIf { x -> x.isNotBlank() }, it.optString("y").takeIf { x -> x.isNotBlank() },
                it.optString("k").split('\u0001').filter { x -> x.isNotBlank() }, it.optString("ka").split('\u0001').filter { x -> x.isNotBlank() })
        }, o.optString("c").takeIf { it.isNotBlank() })
    }

    /** The album's real cover from the catalogue whose list was taken (null when none is kept yet). */
    fun coverOf(album: String, songs: List<Song>): String? = coverOf(album, mainArtist(songs))

    fun coverOf(album: String, artist: String?): String? =
        synchronized(cache) { cache.optJSONObject(refKey(album, artist)) }?.takeIf { it.optInt("v") == VERSION && (it.optJSONArray("t")?.length() ?: 0) > 0 }
            ?.optString("c")?.takeIf { it.isNotBlank() }

    private fun keep(album: String, artist: String?, ref: Reference?) {
        val o = JSONObject().put("at", System.currentTimeMillis()).put("s", ref?.source.orEmpty()).put("v", VERSION)
        ref?.cover?.let { o.put("c", it) }
        synchronized(cache) { cache.optJSONObject(refKey(album, artist))?.takeIf { it.optInt("v") == VERSION }?.optJSONObject("p") }?.let { o.put("p", it) }
        o.put("t", JSONArray().apply {
            ref?.tracks?.forEach { put(JSONObject().put("d", it.disc).put("n", it.number).put("t", it.title).put("l", it.seconds ?: 0).also { t -> it.artist?.let { a -> t.put("a", a) }; it.videoId?.let { v -> t.put("y", v) }
                if (it.aka.isNotEmpty()) t.put("k", it.aka.joinToString("\u0001")); if (it.akaArtists.isNotEmpty()) t.put("ka", it.akaArtists.joinToString("\u0001")) }) }
        })
        synchronized(cache) { cache.put(refKey(album, artist), o) }
        save()
    }

    /** The first catalogue whose list fits your songs (kept, a miss too). */
    suspend fun find(album: String, artist: String?, songs: List<Song>): Reference? = withContext(Dispatchers.IO) {
        // A list found is kept for good; a miss is asked again after a month.
        synchronized(cache) { cache.optJSONObject(refKey(album, artist)) }?.takeIf {
            it.optInt("v") == VERSION && ((it.optJSONArray("t")?.length() ?: 0) > 0 || System.currentTimeMillis() - it.optLong("at") < TTL_MS)
        }?.let {
            return@withContext cached(album, artist)?.takeIf { r -> fits(r, songs) }
        }
        // YouTube Music first (fast, and each of its tracks plays as it is): taken when it fits.
        val yt = runCatching { youTubeMusic(album, artist, songs) }.getOrDefault(emptyList())
        yt.mapNotNull { r -> score(r, songs)?.let { r to it } }.maxByOrNull { it.second }?.first?.let { best ->
            TrackLog.d(TAG, "album '$album': YouTube Music's list fits (${best.tracks.size} tracks)")
            keep(album, artist, best)
            return@withContext best
        }
        // Else every other catalogue asked (at once), and the list that fits your songs best taken.
        // Each catalogue on its own, given 25 s: one that hangs (a store holding back with
        // "try later", a slow sign-in) can't keep the others' lists from being used.
        val all = listOf("Apple Music", "MusicBrainz", "Discogs", "Spotify").map { name ->
            name to syncScope.async {
                runCatching {
                    when (name) {
                        "Apple Music" -> itunes(album, artist)
                        "MusicBrainz" -> musicBrainz(album, artist)
                        "Discogs" -> discogs(album, artist)
                        else -> spotify(album, artist)
                    }
                }.getOrDefault(emptyList())
            }
        }
            .flatMap { (name, job) ->
                withTimeoutOrNull(25_000) { job.await() } ?: run {
                    if (!job.isCompleted) TrackLog.d(TAG, "album '$album': $name didn't answer in 25 s")
                    emptyList()
                }
            }
        (yt + all).forEach { TrackLog.d(TAG, "album '$album': " + explain(it, songs)) }
        val best = all.mapNotNull { r -> score(r, songs)?.let { r to it } }.maxByOrNull { it.second }?.first
        if (best != null) {
            TrackLog.d(TAG, "album '$album': ${all.size} lists found, ${best.source}'s fits best (${best.tracks.size} tracks)")
            val named = withNames(best, yt + all)
            keep(album, artist, named)
            return@withContext named
        }
        TrackLog.d(TAG, "album '$album': no catalogue lists it")
        keep(album, artist, null)
        null
    }

    /**
     * The list with every other catalogue's names for its tracks: the same track in another list
     * (named alike, or at the same place and length) lends its title and artist — Apple's English
     * "Battle Frontier" and "Alola!!" beside Spotify's "Batoru furontia (バトルフロンティア)".
     */
    private fun withNames(best: Reference, lists: List<Reference>): Reference {
        val others = lists.filter { it !== best }
        if (others.isEmpty()) return best
        val tracks = best.tracks.mapIndexed { i, t ->
            val aka = LinkedHashSet<String>(); val akaBy = LinkedHashSet<String>()
            for (r in others) {
                val u = r.tracks.firstOrNull { u -> u.disc == t.disc && u.number == t.number && closeLength(t, u, 3) }
                    ?: r.tracks.firstOrNull { u -> closeLength(t, u, 3) && t.names.any { x -> u.names.any { y -> sameName(x, y) } } }
                    ?: r.tracks.withIndex().firstOrNull { (j, u) -> kotlin.math.abs(j - i) <= 2 && closeLength(t, u, 1) }?.value
                    ?: continue
                u.names.forEach { if (it != t.title) aka += it }
                u.artists.forEach { if (it != t.artist) akaBy += it }
            }
            if (aka.isEmpty() && akaBy.isEmpty()) t else t.copy(aka = aka.toList(), akaArtists = akaBy.toList())
        }
        return best.copy(tracks = tracks)
    }

    private fun closeLength(a: Track, b: Track, within: Int): Boolean {
        val x = a.seconds ?: return false
        val y = b.seconds ?: return false
        return kotlin.math.abs(x - y) <= within
    }

    private fun sameName(x: String, y: String) = keysOf(x).any { it.isNotEmpty() && it in keysOf(y) } || soundsAlike(x, y)

    /**
     * Worth reading its list: the same title, or one in another script or wording that shares
     * its years, or several words ("ポケモンTVアニメ主題歌 BEST OF BEST OF BEST 1997-2023" for
     * "Pokémon TV Anime Theme Song BEST OF…"). The list itself then decides: it is taken only
     * if your songs are on it, at their numbers.
     */
    private fun nearTitle(a: String, b: String): Boolean {
        if (sameTitle(a, b)) return true
        if (OwnFileMatcher.isLiveRelease(a) != OwnFileMatcher.isLiveRelease(b)) return false
        val years = YEARS
        val ya = years.findAll(a).map { it.value }.toSet()
        val yb = years.findAll(b).map { it.value }.toSet()
        if (ya != yb) return false
        fun toks(t: String) = java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFD)
            .replace(NameText.MARKS, "").lowercase().split(NameText.NOT_WORD).filter { it.length >= 3 && !years.matches(it) }.toSet()
        val shared = (toks(a) intersect toks(b)).size
        return if (ya.isNotEmpty()) shared >= 1 else shared >= 3
    }

    private fun sameTitle(a: String, b: String): Boolean {
        if (OwnFileMatcher.isLiveRelease(a) != OwnFileMatcher.isLiveRelease(b)) return false
        if (key(a) == key(b) || OwnFileMatcher.sameAlbum(a, b)) return true
        // A long title worded a little differently by each catalogue ("Pokémon TV Anime Theme
        // Song BEST OF BEST OF BEST 1997-2023" / "TV Anime "Pokemon" Theme song collection BEST
        // OF BEST OF BEST 1997-2023"): the same years, and most of the words in common.
        fun toks(t: String) = java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFD)
            .replace(NameText.MARKS, "").lowercase().split(NameText.NOT_WORD).filter { it.length >= 2 }
        val ta = toks(a); val tb = toks(b)
        if (ta.size < 5 || tb.size < 5) return false
        val years = YEARS
        if (years.findAll(a).map { it.value }.toSet() != years.findAll(b).map { it.value }.toSet()) return false
        val sa = ta.toSet(); val sb = tb.toSet()
        return (sa intersect sb).size.toDouble() / (sa union sb).size >= 0.6
    }

    /**
     * YouTube Music's album of that name (its tracks, numbered as on the album) — asked here,
     * then as from Japan and the US: an album not offered in your country still has its full
     * list there. Only this country's tracks are kept to play (the others wouldn't play here).
     */
    private suspend fun youTubeMusic(album: String, artist: String?, songs: List<Song>): List<Reference> {
        for (region in listOf<String?>(null, "JP", "US")) {
            val found = if (region == null) youTubeMusicIn(album, artist, local = true)
            else withContext(com.music.bitchord.data.innertube.Innertube.AskedFrom(region)) { youTubeMusicIn(album, artist, local = false) }
            if (found.any { score(it, songs) != null }) {
                if (region != null) TrackLog.d(TAG, "album '$album': listed by YouTube Music as from $region")
                return found
            }
        }
        return emptyList()
    }

    private suspend fun youTubeMusicIn(album: String, artist: String?, local: Boolean): List<Reference> {
        val q = listOfNotNull(album, artist).joinToString(" ")
        val albums = YtMusicRepository.search(q, SearchFilter.ALBUMS).getOrNull().orEmpty()
            .mapNotNull { (it as? SearchResult.Browse)?.item }
            .filter { it.browseId.startsWith("MPREb") && nearTitle(album, it.title) }
            .filter { a -> artist == null || OwnFileMatcher.sameArtist(artist, a.subtitle.substringAfterLast(" • ")) || a.subtitle.contains(artist, ignoreCase = true) }
        val out = ArrayList<Reference>()
        for (a in albums.take(2)) {
            val page = YtMusicRepository.browseSongs(a.browseId).getOrNull() ?: continue
            val tracks = page.songs.mapIndexed { i, s ->
                Track(1, s.trackNumber ?: (i + 1), s.title, secondsOf(s), s.artist.takeIf { it.isNotBlank() }, s.videoId.takeIf { local })
            }
            if (tracks.isNotEmpty()) out += Reference("YouTube Music", tracks, a.thumbnailUrl)
        }
        return out
    }

    /**
     * Spotify's album of that name: with your Spotify sign-in if you gave one, else the
     * token open.spotify.com gives anyone. Its full list, page by page (50 at a time).
     */
    private suspend fun spotify(album: String, artist: String?): List<Reference> {
        val token = com.music.bitchord.data.canvas.SpotifyToken.accessToken()
            ?: com.music.bitchord.data.canvas.SpotifyToken.anonymousToken() ?: return emptyList()
        val headers = buildMap {
            put("Authorization", "Bearer $token")
            com.music.bitchord.data.canvas.SpotifyToken.clientToken()?.let { put("Client-Token", it) }
        }
        fun ask(url: String): JSONObject? {
            repeat(3) { attempt ->
                val req = Request.Builder().url(url).header("User-Agent", UA)
                headers.forEach { (k, v) -> req.header(k, v) }
                val res = runCatching {
                    http.newCall(req.build()).execute().use { r ->
                        when {
                            r.isSuccessful -> r.body?.string()?.let { JSONObject(it) }
                            r.code == 429 -> {
                                val wait = r.header("Retry-After")?.toLongOrNull() ?: 2L
                                TrackLog.d(TAG, "Spotify: try again in ${wait}s")
                                if (wait > 5) return null
                                Thread.sleep(wait * 1000); null
                            }
                            else -> { TrackLog.d(TAG, "Spotify: HTTP ${r.code} for ${url.substringBefore('?')}"); return null }
                        }
                    }
                }.onFailure { TrackLog.d(TAG, "Spotify: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
                if (res != null) return res
                if (attempt == 2) return null
            }
            return null
        }
        val plain = java.text.Normalizer.normalize(album, java.text.Normalizer.Form.NFD).replace(NameText.MARKS, "")
            .replace(NameText.NOT_WORD, " ").trim()
        val out = ArrayList<Reference>()
        val seen = HashSet<String>()
        for (term in listOf(listOfNotNull(album, artist).joinToString(" "), plain).distinct()) {
            val found = ask("https://api.spotify.com/v1/search?type=album&limit=10&q=${enc(term)}")
                ?.optJSONObject("albums")?.optJSONArray("items") ?: continue
            TrackLog.d(TAG, "Spotify '$term': ${found.length()} albums")
            for (i in 0 until found.length()) {
                val a = found.optJSONObject(i) ?: continue
                if (!nearTitle(album, a.optString("name"))) continue
                val id = a.optString("id").takeIf { it.isNotBlank() && seen.add(it) } ?: continue
                val tracks = ArrayList<Track>()
                var offset = 0
                while (offset < 500) {
                    val page = ask("https://api.spotify.com/v1/albums/$id/tracks?limit=50&offset=$offset") ?: break
                    val items = page.optJSONArray("items") ?: break
                    for (j in 0 until items.length()) {
                        val t = items.optJSONObject(j) ?: continue
                        val by = t.optJSONArray("artists")?.let { ar -> (0 until ar.length()).mapNotNull { ar.optJSONObject(it)?.optString("name") }.joinToString(", ") }
                        tracks += Track(t.optInt("disc_number", 1), t.optInt("track_number"), t.optString("name"),
                            (t.optLong("duration_ms") / 1000).toInt().takeIf { it > 0 }, by?.takeIf { it.isNotBlank() })
                    }
                    if (page.isNull("next") || items.length() == 0) break
                    offset += 50
                }
                val art = a.optJSONArray("images")?.optJSONObject(0)?.optString("url")?.takeIf { it.startsWith("http") }
                if (tracks.isNotEmpty()) out += Reference("Spotify", tracks, art)
                if (out.size >= 3) return out
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    /** Apple Music's catalogue (Japan's store first, then the US one). */
    private fun itunes(album: String, artist: String?): List<Reference> {
        val out = ArrayList<Reference>()
        // The store's search wants most words to be in its title: worded another way
        // ("Pokémon … Theme Song" / "TV Anime "Pokemon" Theme song collection"), it is asked
        // again without accents and marks, then by the title's most telling words alone.
        val plain = java.text.Normalizer.normalize(album, java.text.Normalizer.Form.NFD).replace(NameText.MARKS, "")
            .replace(NameText.NOT_WORD, " ").trim()
        val telling = plain.split(' ').filter { it.isNotBlank() }.let { w ->
            val years = w.filter { Regex("""(19|20)\d\d""").matches(it) }
            (w.filter { it !in years && it.length >= 4 }.distinct().sortedByDescending { it.length }.take(3) + years).joinToString(" ")
        }
        // …and by its second half alone: a Japanese title's English part ("BEST OF BEST OF BEST
        // 1997 2023") is often all a store's own-language name shares with yours.
        val tail = plain.split(' ').filter { it.isNotBlank() }.let { w -> if (w.size >= 4) w.drop(w.size / 2).joinToString(" ") else "" }
        val queries = listOf(album, plain, telling, tail).filter { it.isNotBlank() }.distinct()
        val seen = HashSet<Long>()
        for (country in listOf("JP", "US")) for (term in queries) {
            val q = listOfNotNull(term, artist).joinToString(" ")
            // In English: Japan's store otherwise names it in Japanese only ("ポケモンTVアニメ主題歌
            // BEST OF…"), which no romaji-tagged file's album name can be told to be.
            val body = get("https://itunes.apple.com/search?term=${enc(q)}&entity=album&limit=10&country=$country&lang=en_us") ?: continue
            val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: continue
            TrackLog.d(TAG, "Apple Music $country '$term': ${results.length()} albums")
            if (results.length() == 0) continue
            var any = false
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                if (!nearTitle(album, r.optString("collectionName")) && !nearTitle(album, r.optString("collectionCensoredName"))) continue
                val id = r.optLong("collectionId").takeIf { it > 0 } ?: continue
                any = true
                if (!seen.add(id)) continue
                val art = r.optString("artworkUrl100").takeIf { it.isNotBlank() }?.replace(Regex("""/\d+x\d+bb\."""), "/1200x1200bb.")
                // Every track (the store stops at 50 unless told more), named both ways — its own
                // language and English — and whichever fits your files better is taken.
                for (lang in listOf("", "&lang=en_us")) {
                    val list = get("https://itunes.apple.com/lookup?id=$id&entity=song&limit=300&country=$country$lang") ?: continue
                    val items = runCatching { JSONObject(list).optJSONArray("results") }.getOrNull() ?: continue
                    val tracks = (0 until items.length()).mapNotNull { items.optJSONObject(it) }
                        .filter { it.optString("wrapperType") == "track" }
                        .map { Track(it.optInt("discNumber", 1), it.optInt("trackNumber"), it.optString("trackName"), (it.optLong("trackTimeMillis") / 1000).toInt().takeIf { s -> s > 0 }, it.optString("artistName").takeIf { a -> a.isNotBlank() }) }
                        .sortedWith(compareBy({ it.disc }, { it.number }))
                    if (tracks.isNotEmpty()) out += Reference("Apple Music", tracks, art)
                    if (country != "JP") break
                }
            }
            // Found under this wording: no need for the looser ones in this store.
            if (any) break
        }
        return out
    }

    /** MusicBrainz releases of that title (once a second, as it asks). */
    private suspend fun musicBrainz(album: String, artist: String?): List<Reference> {
        suspend fun ask(url: String): String? = brainz.withLock {
            val wait = 1100 - (System.currentTimeMillis() - lastBrainz)
            if (wait > 0) delay(wait)
            lastBrainz = System.currentTimeMillis()
            get(url)
        }
        // Its words, not the exact phrase: a catalogue's wording often differs a little.
        val words = java.text.Normalizer.normalize(album, java.text.Normalizer.Form.NFD).replace(NameText.MARKS, "")
            .replace(NameText.NOT_WORD, " ").trim().ifBlank { album.replace("\"", "") }
        val q = "release:($words)" + (artist?.let { " AND artist:\"${it.replace("\"", "")}\"" } ?: "")
        val body = ask("https://musicbrainz.org/ws/2/release/?query=${enc(q)}&fmt=json&limit=5")
            ?: return emptyList()
        val releases = runCatching { JSONObject(body).optJSONArray("releases") }.getOrNull() ?: return emptyList()
        val out = ArrayList<Reference>()
        for (i in 0 until minOf(releases.length(), 3)) {
            val r = releases.optJSONObject(i) ?: continue
            if (!nearTitle(album, r.optString("title"))) continue
            val page = ask("https://musicbrainz.org/ws/2/release/${r.optString("id")}?inc=recordings+artist-credits&fmt=json") ?: continue
            val rel = runCatching { JSONObject(page) }.getOrNull() ?: continue
            val media = rel.optJSONArray("media") ?: continue
            val tracks = ArrayList<Track>()
            for (m in 0 until media.length()) {
                val disc = media.optJSONObject(m) ?: continue
                val list = disc.optJSONArray("tracks") ?: continue
                for (t in 0 until list.length()) {
                    val tr = list.optJSONObject(t) ?: continue
                    val credit = tr.optJSONArray("artist-credit")?.let { ac -> (0 until ac.length()).joinToString("") { i -> ac.optJSONObject(i)?.let { c -> c.optString("name") + c.optString("joinphrase") }.orEmpty() } }
                    tracks += Track(disc.optInt("position", m + 1), tr.optInt("position", t + 1), tr.optString("title"), (tr.optLong("length") / 1000).toInt().takeIf { it > 0 }, credit?.takeIf { it.isNotBlank() })
                }
            }
            val art = if (rel.optJSONObject("cover-art-archive")?.optBoolean("front") == true) "https://coverartarchive.org/release/${rel.optString("id")}/front-1200" else null
            if (tracks.isNotEmpty()) out += Reference("MusicBrainz", tracks, art)
        }
        return out
    }

    /** Discogs (only with your token, from Settings › Account and integrations). */
    private fun discogs(album: String, artist: String?): List<Reference> {
        val token = AppSettings.discogsToken.value.trim().ifBlank { return emptyList() }
        val q = "release_title=${enc(album)}" + (artist?.let { "&artist=${enc(it)}" } ?: "")
        val body = get("https://api.discogs.com/database/search?$q&type=release&per_page=5&token=${enc(token)}") ?: return emptyList()
        val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: return emptyList()
        val out = ArrayList<Reference>()
        for (i in 0 until minOf(results.length(), 3)) {
            val r = results.optJSONObject(i) ?: continue
            val title = r.optString("title").substringAfter(" - ")
            if (!nearTitle(album, title)) continue
            val page = get("https://api.discogs.com/releases/${r.optLong("id")}?token=${enc(token)}") ?: continue
            val rel = runCatching { JSONObject(page) }.getOrNull() ?: continue
            val list = rel.optJSONArray("tracklist") ?: continue
            var lastDisc = 1
            var n = 0
            val tracks = ArrayList<Track>()
            for (t in 0 until list.length()) {
                val tr = list.optJSONObject(t) ?: continue
                if (tr.optString("type_") != "track") continue
                val pos = tr.optString("position")
                val disc = Regex("""^(\d+)[-.]""").find(pos)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                if (disc != lastDisc) { lastDisc = disc; n = 0 }
                n++
                val len = tr.optString("duration").split(':').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 }?.let { it[0] * 60 + it[1] }
                tracks += Track(disc, n, tr.optString("title"), len)
            }
            val images = rel.optJSONArray("images")
            val art = images?.let { im -> (0 until im.length()).mapNotNull { im.optJSONObject(it) }.let { all -> all.firstOrNull { it.optString("type") == "primary" } ?: all.firstOrNull() } }
                ?.optString("uri")?.takeIf { it.startsWith("http") }
            if (tracks.isNotEmpty()) out += Reference("Discogs", tracks, art)
        }
        return out
    }

    // ── A missing track, found to play ──

    private val JUNK_KIND = Regex("""(?i)\b(karaoke|instrumental|off[\s_-]*vocal|minus[\s_-]*one|music\s*box|orgel)\b|カラオケ|インスト|オルゴール|オフボーカル""")

    /**
     * BitChord Audio: selects the best matching playable candidate for [missing] from [hits].
     * When [allowArtistInTitle] is true (e.g. Internet Archive / bilibili addons where the uploader
     * differs from the performer), accepts a hit whose title or album names one of [missing]'s
     * bilingual artist variants.
     */
    internal fun pickPlayableCandidate(
        missing: Song,
        hits: List<Song>,
        allowArtistInTitle: Boolean = false,
    ): Song? {
        if (hits.isEmpty()) return null
        val want = secondsOf(missing)
        val keys = OwnFileMatcher.allKeys(missing.title) + key(missing.title)
        val live = OwnFileMatcher.isLiveRelease(missing.albumName.orEmpty())
        val wantJunk = JUNK_KIND.containsMatchIn(missing.title)
        val artistVariants = ArtistTopTracks.nameVariants(missing.artist).map { it.lowercase() }.filter { it.length >= 2 }
        return hits.sortedBy { key(it.artist) != key(missing.artist) }.firstOrNull { s ->
            val k = OwnFileMatcher.allKeys(s.title) + key(s.title)
            val titleMatch = k.any { it.isNotEmpty() && it in keys }
            if (!titleMatch) return@firstOrNull false
            if (!wantJunk && JUNK_KIND.containsMatchIn(s.title)) return@firstOrNull false
            val hay = "${s.title} ${s.albumName.orEmpty()}".lowercase()
            val artistMatch = OwnFileMatcher.sameArtist(missing.artist, s.artist) ||
                (allowArtistInTitle && artistVariants.any { it in hay })
            if (!artistMatch) return@firstOrNull false
            val lengthOk = want == null || secondsOf(s)?.let { kotlin.math.abs(it - want) <= 6 } != false
            if (!lengthOk) return@firstOrNull false
            val kindsOk = live || OwnFileMatcher.kindsOf(s.title, null) == OwnFileMatcher.kindsOf(missing.title, null)
            val liveOk = !live || OwnFileMatcher.isLiveRelease(s.title) || OwnFileMatcher.isLiveRelease(s.albumName.orEmpty()) ||
                OwnFileMatcher.sameAlbum(missing.albumName, s.albumName)
            kindsOk && liveOk
        }
    }

    /** Somewhere [missing] plays: YouTube Music first, then all enabled plugins/sources (addons, JioSaavn, SoundCloud, bilibili). */
    suspend fun findPlayable(missing: Song): Song? = withContext(Dispatchers.IO) {
        // BitChord Audio: the album's place among the kept lists (its name and artist) is in the id.
        val albumKey = missing.videoId.removePrefix(MISSING).substringBefore(':')
        val trackKey = missing.videoId.removePrefix(MISSING).substringAfter(':')
        // A talk between songs ("MC", "トーク") is no song to find elsewhere.
        if (TALK.containsMatchIn(missing.title)) return@withContext null
        // Listed by YouTube Music: its own track there.
        cachedAt(albumKey)?.tracks?.firstOrNull { "${it.disc}:${it.number}" == trackKey && it.videoId != null }?.let { t ->
            return@withContext missing.copy(videoId = t.videoId!!)
        }
        synchronized(cache) { cache.optJSONObject(albumKey)?.takeIf { it.optInt("v") == VERSION }?.optJSONObject("p")?.optJSONObject(trackKey) }?.let { p ->
            return@withContext missing.copy(videoId = p.optString("v"), title = p.optString("t", missing.title), artist = p.optString("a", missing.artist))
        }
        val cleanArtist = ArtistTopTracks.nameVariants(missing.artist).firstOrNull() ?: missing.artist
        val cleanTitle = ArtistTopTracks.nameVariants(missing.title).firstOrNull() ?: missing.title
        val q = "${missing.title} ${missing.artist}".trim()
        val live = OwnFileMatcher.isLiveRelease(missing.albumName.orEmpty())
        // 1. YouTube Music first (for a live album the concert's own name is asked first).
        val ytHits = (if (live) listOf("$q ${missing.albumName}", q) else listOf(q)).flatMap { query ->
            YtMusicRepository.search(query, SearchFilter.SONGS).getOrNull().orEmpty().mapNotNull { (it as? SearchResult.Track)?.song }
        }.distinctBy { it.videoId }
        var matchedFrom = "YouTube Music"
        var found = pickPlayableCandidate(missing, ytHits, allowArtistInTitle = false)

        // 2. Fallback: search every enabled non-YouTube / non-pCloud source (addons, JioSaavn, SoundCloud, bilibili).
        if (found == null) {
            val queries = listOf("$cleanTitle $cleanArtist".trim(), q, "$cleanTitle".trim())
                .filter { it.isNotBlank() }
                .distinct()
            val sources = runCatching {
                com.music.bitchord.data.sources.SourceRegistry.active().filter {
                    it.kind != com.music.bitchord.data.sources.SourceKind.YOUTUBE &&
                        it.kind != com.music.bitchord.data.sources.SourceKind.MY_LIBRARY
                }
            }.getOrDefault(emptyList())
            outer@ for (source in sources) {
                val allowInTitle = source.kind == com.music.bitchord.data.sources.SourceKind.ADDON ||
                    source.kind == com.music.bitchord.data.sources.SourceKind.BILIBILI
                for (sq in queries.take(2)) {
                    val hits = withTimeoutOrNull(6_000) {
                        runCatching { source.search(sq, limit = 8) }.getOrNull()
                    }.orEmpty()
                    if (hits.isEmpty()) continue
                    val hit = pickPlayableCandidate(missing, hits, allowArtistInTitle = allowInTitle)
                    if (hit != null) {
                        found = hit
                        matchedFrom = source.displayName
                        break@outer
                    }
                }
            }
        }

        TrackLog.d(TAG, "missing '${missing.title}': " + (found?.let { s -> "plays from $matchedFrom (${s.videoId})" } ?: "nowhere found"))
        if (found != null) {
            synchronized(cache) {
                val entry = cache.optJSONObject(albumKey)?.takeIf { it.optInt("v") == VERSION }
                    ?: JSONObject().put("v", VERSION).put("at", 0L).also { cache.put(albumKey, it) }
                val p = entry.optJSONObject("p") ?: JSONObject().also { entry.put("p", it) }
                p.put(trackKey, JSONObject().put("v", found.videoId).put("t", found.title).put("a", found.artist))
            }
            save()
        }
        found?.let {
            missing.copy(
                videoId = it.videoId,
                title = it.title.ifBlank { missing.title },
                artist = it.artist.ifBlank { missing.artist },
                thumbnailUrl = it.thumbnailUrl ?: missing.thumbnailUrl,
            )
        }
    }

    /**
     * [songs] ready to play: the tapped [start] track resolves first with its own timeout so it is
     * never starved by siblings; each remaining greyed track resolves in parallel across YouTube
     * Music and all enabled plugins/sources. Tracks found nowhere are left out.
     */
    suspend fun playable(songs: List<Song>, start: Int): Pair<List<Song>, Int> {
        if (songs.none(::isMissing)) return songs to start
        val found = HashMap<String, Song?>()
        val startSong = songs.getOrNull(start)?.takeIf(::isMissing)
        if (startSong != null) {
            found[startSong.videoId] = withTimeoutOrNull(10_000) {
                runCatching { findPlayable(startSong) }.getOrNull()
            }
        }
        val others = songs.filter { isMissing(it) && it.videoId != startSong?.videoId }
        if (others.isNotEmpty()) {
            val rest = withTimeoutOrNull(12_000) {
                kotlinx.coroutines.coroutineScope {
                    others.map { m -> async { m.videoId to runCatching { findPlayable(m) }.getOrNull() } }.map { it.await() }.toMap()
                }
            }.orEmpty()
            found.putAll(rest)
        }
        val out = ArrayList<Song>()
        var at = 0
        songs.forEachIndexed { i, s ->
            val real = if (isMissing(s)) found[s.videoId] else s
            if (i == start) at = out.size
            if (real != null) out += real
        }
        TrackLog.d(TAG, "album play: ${songs.count(::isMissing)} you lack, ${found.values.count { it != null }} found to play")
        return out to at.coerceAtMost((out.size - 1).coerceAtLeast(0))
    }
}
