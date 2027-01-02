package com.music.bitchord.data.covers

import android.content.Context
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.library.CloudDocs
import com.music.bitchord.data.library.Releases
import com.music.bitchord.data.model.ArtworkOverrides
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.PreferredSource
import com.music.bitchord.data.sources.SongOrigins
import com.music.bitchord.data.sources.SourceMap
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import com.music.bitchord.playback.LiveTrackDuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the cover you picked for a song, by its title and artist —
 * so the YouTube song, your file and JioSaavn's copy all show it, in lists,
 * the player and the lock screen. Kept on the phone and on the sync server
 * ([com.music.bitchord.data.library.CloudDocs]; without one, in pCloud's
 * `<CloudFolder>/covers.json`), so another install has them too.
 */
object CoverOverrides {

    private const val FILE = "covers.json"
    private const val DOC = "covers"
    private const val SAVED_AT = "_savedAt"

    private val covers = ConcurrentHashMap<String, String>()
    private val _version = MutableStateFlow(0)

    /** Bumped on every change, for screens to draw again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile
    private var local: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("CoverOverrides"))

    fun init(context: Context) {
        local = File(context.filesDir, FILE)
        ArtworkOverrides.lookup = { song -> if (covers.isEmpty()) null else get(song) }
        ArtworkOverrides.display = { song -> runCatching { pickedCopyOf(song) }.getOrNull() }
        scope.launch {
            var moved = false
            val localText = runCatching { local?.takeIf { it.isFile }?.readText() }.getOrNull()
            localText?.let { read(it, replace = true) }
            if (!CloudDocs.active(DOC)) com.music.bitchord.data.webdav.CloudFolder.ready()
            val remoteText = if (CloudDocs.active(DOC)) null else remoteUrl()?.let { url ->
                WebDavClient.readText(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, 4 * 1024 * 1024).getOrNull()
            }
            // BitChord Audio: the newer copy wins whole. Merging the pCloud copy in name by name
            // brought back every cover changed or removed since it was last written — a cover
            // picked again went back to the old one on the next start.
            val localAt = localText?.let(::savedAt) ?: 0L
            val remoteAt = remoteText?.let(::savedAt) ?: 0L
            when {
                remoteText == null -> Unit
                remoteAt > maxOf(localAt, lastSaved) -> { covers.clear(); read(remoteText, replace = true) }
                localAt > remoteAt -> push()
                localAt == 0L -> read(remoteText, replace = false)
            }
            // Picks made before pictures were kept to last.
            covers.entries.toList().forEach { (k, v) -> lasting(v).takeIf { it != v }?.let { covers[k] = it; moved = true } }
            if (moved) changed()
            initialized = true
            runCatching { OfflineCovers.forgetPicks(covers.values.toList()) }
            _version.value++
            CloudDocs.register(DOC, doc)
        }
        scope.launch {
            combine(LikedMusicCache.likedSongs, LocalLikes.liked) { l, loc -> l.size to loc.size }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (covers.keys.any { k -> k != SAVED_AT && !k.startsWith(ID) && '@' !in k }) {
                        legacyIndex = null
                        answers.clear()
                        _version.value++
                    }
                }
        }
    }

    @Volatile
    private var libraryIndex: Pair<List<Song>, Map<String, Song>>? = null

    /**
     * The copy you picked by hand for [song] (your file, JioSaavn's), shown in
     * its place in lists — its title, artist and cover — or null.
     */
    fun pickedCopyOf(song: Song): Song? {
        if (WebDavConfig.isWebDavId(song.videoId) || com.music.bitchord.data.sources.SourceRegistry.parseTrackKey(song.videoId) != null) return null
        val copy = when (val c = PreferredSource.get(song)) {
            is PreferredSource.File -> {
                com.music.bitchord.data.webdav.WebDavRepository.song(c.id)
            }
            is PreferredSource.Chosen -> c.song
            else -> null
        } ?: return null
        return copy.copy(isVideo = false)
    }

    /**
     * BitChord Audio: a cover is picked for one version of a song — the song on that album
     * ("Lacrimosa" on the live album), not every song of that name: the studio take on its
     * own album keeps its cover. Covers picked before this were by title and artist alone;
     * they still show where no version of the song has one of its own, and go when one is
     * picked again.
     */
    private fun albumKey(s: Song): String? = s.albumName?.takeIf { it.isNotBlank() }
        ?.let { com.music.bitchord.data.sources.OwnFileMatcher.key(it) }?.takeIf { it.isNotEmpty() }

    private fun keyOf(s: Song): String? {
        val base = PreferredSource.keyOf(s.title, s.artist) ?: return null
        return albumKey(s)?.let { "$base@$it" } ?: base
    }

    /**
     * The very copy a cover was picked on, whatever album, title or spelling the list showing it
     * gives it: the same file is named one way on a series page and another in the player.
     */
    private fun idKey(s: Song): String? = s.videoId.takeIf { it.isNotBlank() }?.let { ID + WebDavConfig.pathKey(it) }

    private const val ID = "id:"

    fun get(title: String, artist: String): String? = PreferredSource.keyOf(title, artist)?.let { covers[it] }

    /** Answers by song, worked out once (rows, the queue and the player ask on every frame). */
    private val answers = ConcurrentHashMap<String, String>()
    private const val NONE = "\u0000"
    @Volatile private var scopedBases: Set<String>? = null

    internal data class AlbumEntry(val key: String, val raw: String)

    internal data class TrackHint(
        val albumKey: String?,
        val albumName: String?,
        val durationSec: Int?,
        val kinds: Set<String>,
    )

    private class LegacyIndex(
        val likedRef: List<Song>,
        val localRef: Map<String, Song>,
        val inferredByUrl: Map<String, List<AlbumEntry>>,
        val tracksByBase: Map<String, List<TrackHint>>,
    )

    @Volatile private var legacyIndex: LegacyIndex? = null
    private val legacyLookedUpIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private const val MAX_LEGACY_TRACKED = 512

    private fun isStudioOfficialAlbum(raw: String): Boolean =
        OwnFileMatcher.kindsOf("", raw).isEmpty() && !Releases.isUnofficialName(raw)

    /**
     * BitChord Audio: infers which album(s) a legacy unscoped cover URL actually belongs to by
     * voting across all peer keys sharing that URL in covers.json (explicit `base@album` keys
     * plus the albums of matching liked/local tracks). Prevents a cover saved for one album
     * (e.g. "Lo que te conté mientras te hacías la dormida" / Paris) from bleeding onto other
     * recordings that share the same title+artist (e.g. "Más Guapa" 4:02 maqueta).
     */
    internal fun inferLegacyUrlAlbums(
        entries: Map<String, String>,
        tracksByBase: Map<String, List<TrackHint>>,
    ): Map<String, List<AlbumEntry>> {
        val byUrl = HashMap<String, MutableList<String>>()
        for ((k, v) in entries) {
            if (k == SAVED_AT || k.startsWith(ID)) continue
            byUrl.getOrPut(v) { ArrayList(2) } += k
        }
        val out = HashMap<String, List<AlbumEntry>>()
        for ((url, keys) in byUrl) {
            val explicit = LinkedHashMap<String, String>()
            val distinctBases = HashSet<String>()
            val counts = HashMap<String, Int>()
            val rawNames = HashMap<String, String>()
            val isOfficialStudio = HashMap<String, Boolean>()
            for (k in keys) {
                val at = k.indexOf('@')
                if (at > 0) {
                    val b = k.substring(0, at)
                    val alb = k.substring(at + 1)
                    if (alb.isEmpty()) continue
                    explicit[alb] = alb
                    if (distinctBases.add(b)) {
                        counts[alb] = (counts[alb] ?: 0) + 1
                        rawNames.putIfAbsent(alb, alb)
                        isOfficialStudio.putIfAbsent(alb, true)
                    }
                } else if (distinctBases.add(k)) {
                    val seenAlbums = HashSet<String>()
                    for (t in tracksByBase[k].orEmpty()) {
                        val ak = t.albumKey ?: continue
                        if (!seenAlbums.add(ak)) continue
                        val raw = t.albumName ?: ak
                        counts[ak] = (counts[ak] ?: 0) + 1
                        rawNames.putIfAbsent(ak, raw)
                        isOfficialStudio[ak] = isStudioOfficialAlbum(raw)
                    }
                }
            }
            val allowed = LinkedHashMap(explicit)
            if (distinctBases.size >= 2 && counts.isNotEmpty()) {
                val studioCounts = counts.filter { (k, v) -> v >= 2 && isOfficialStudio[k] == true }
                val pool = if (studioCounts.isNotEmpty()) studioCounts else counts
                val top = pool.values.maxOrNull() ?: 0
                if (top >= 2) {
                    val thresh = maxOf(2, (top + 1) / 2)
                    for ((alb, c) in pool) {
                        if (c >= thresh) allowed.putIfAbsent(alb, rawNames[alb] ?: alb)
                    }
                }
            }
            if (allowed.isNotEmpty()) {
                out[url] = allowed.entries.map { AlbumEntry(it.key, it.value) }
            }
        }
        return out
    }

    /**
     * BitChord Audio: whether a legacy unscoped title|artist cover may apply to [song].
     */
    internal fun allowsLegacy(
        song: Song,
        songAlbum: String?,
        songSec: Int?,
        inferredAlbums: List<AlbumEntry>?,
        knownTracks: List<TrackHint>,
        songIsLiked: Boolean,
    ): Boolean {
        fun matchesInferred(album: String, inferred: List<AlbumEntry>): Boolean {
            val ak = OwnFileMatcher.key(album)
            return inferred.any { it.key == ak || OwnFileMatcher.sameAlbum(album, it.raw) }
        }
        if (!inferredAlbums.isNullOrEmpty()) {
            if (!songAlbum.isNullOrBlank()) {
                return matchesInferred(songAlbum, inferredAlbums)
            }
            if (songSec != null && songSec > 0) {
                val inferredTracks = knownTracks.filter { t ->
                    t.durationSec != null && !t.albumName.isNullOrBlank() && matchesInferred(t.albumName, inferredAlbums)
                }
                if (inferredTracks.isNotEmpty() && inferredTracks.none { OwnFileMatcher.sameLength(songSec, it.durationSec!!) }) {
                    return false
                }
            } else {
                // BitChord Audio: without album OR duration yet (e.g. a Quick Picks row before decoding),
                // do not guess a legacy cover if the track isn't liked or has recordings on other albums.
                if (!songIsLiked || knownTracks.any { t -> !t.albumName.isNullOrBlank() && !matchesInferred(t.albumName, inferredAlbums) }) {
                    return false
                }
            }
        }
        val songKinds = OwnFileMatcher.kindsOf(song.title, songAlbum)
        if (songKinds.isNotEmpty()) {
            if (inferredAlbums.isNullOrEmpty()) {
                if (knownTracks.any { it.kinds.isEmpty() }) return false
            } else if (songAlbum.isNullOrBlank()) {
                if (inferredAlbums.none { OwnFileMatcher.kindsOf("", it.raw) == songKinds }) return false
            }
        }
        if (inferredAlbums.isNullOrEmpty() && songSec != null && songSec > 0 && !songIsLiked) {
            val timed = knownTracks.mapNotNull { it.durationSec }
            if (timed.isNotEmpty() && timed.none { OwnFileMatcher.sameLength(songSec, it) }) return false
        }
        return true
    }

    private fun secondsOf(text: String?): Int? = text?.split(':')
        ?.mapNotNull { it.trim().toIntOrNull() }
        ?.takeIf { it.isNotEmpty() }
        ?.fold(0) { acc, n -> acc * 60 + n }
        ?.takeIf { it > 0 }

    private fun legacyIndex(): LegacyIndex {
        val liked = LikedMusicCache.likedSongs.value
        val local = LocalLikes.liked.value
        legacyIndex?.takeIf { it.likedRef === liked && it.localRef === local }?.let { return it }
        val legacyBases = covers.keys.filterTo(HashSet()) { it != SAVED_AT && !it.startsWith(ID) && '@' !in it }
        if (legacyBases.isEmpty()) {
            return LegacyIndex(liked, local, emptyMap(), emptyMap()).also { legacyIndex = it }
        }
        val tracksByBase = HashMap<String, MutableList<TrackHint>>()
        fun indexSong(s: Song) {
            val base = PreferredSource.keyOf(s.title, s.artist) ?: return
            if (base !in legacyBases) return
            val albumName = s.albumName?.takeIf { it.isNotBlank() }
            val albumKey = albumName?.let(OwnFileMatcher::key)?.takeIf { it.isNotEmpty() }
            tracksByBase.getOrPut(base) { ArrayList(2) } += TrackHint(
                albumKey = albumKey,
                albumName = albumName,
                durationSec = secondsOf(s.durationText) ?: s.durationMillis().takeIf { it > 0 }?.let { (it / 1000L).toInt() },
                kinds = OwnFileMatcher.kindsOf(s.title, albumName),
            )
        }
        liked.forEach(::indexSong)
        local.values.forEach(::indexSong)
        val inferred = inferLegacyUrlAlbums(covers, tracksByBase)
        if (legacyIndex != null) answers.clear()
        return LegacyIndex(liked, local, inferred, tracksByBase).also { legacyIndex = it }
    }

    /** BitChord Audio: called when a playing track's decoded duration arrives, so legacy cover decisions re-check. */
    fun onDurationKnown(videoId: String) {
        if (legacyLookedUpIds.remove(videoId)) {
            answers.clear()
            _version.value++
        }
    }

    /**
     * BitChord Audio: true when [url] is the legacy title|artist cover for [song] that this
     * version no longer permits (e.g. baked into a saved LastPlayed row by an older build).
     */
    fun isRejectedLegacy(song: Song, url: String?): Boolean {
        if (url.isNullOrBlank() || covers.isEmpty()) return false
        val base = PreferredSource.keyOf(song.title, song.artist) ?: return false
        val legacy = covers[base] ?: return false
        return OfflineCovers.key(url) == OfflineCovers.key(legacy) && get(song) == null
    }

    private fun linkedLibrarySong(song: Song): Song? {
        val id = song.videoId.takeIf { it.isNotBlank() } ?: return null
        val targetId = runCatching { LocalLikes.links.value[id] }.getOrNull()
            ?: runCatching { SongOrigins.originOf(id)?.videoId }.getOrNull()
            ?: id
        val fileId = runCatching { SourceMap.entry(targetId)?.file }.getOrNull() ?: return null
        return runCatching { WebDavRepository.song(fileId) }.getOrNull()
    }

    private fun scoped(): Set<String> = scopedBases ?: covers.keys.mapNotNullTo(HashSet()) { k ->
        k.indexOf('@').takeIf { it > 0 }?.let { k.substring(0, it) }
    }.also { scopedBases = it }

    fun get(song: Song): String? {
        if (covers.isEmpty()) return null
        val origin = runCatching { SongOrigins.originOf(song.videoId) }.getOrNull()
        val linkedFile by lazy(LazyThreadSafetyMode.NONE) { linkedLibrarySong(song) }
        val effectiveAlbum = song.albumName?.takeIf { it.isNotBlank() }
            ?: origin?.albumName?.takeIf { it.isNotBlank() }
            ?: runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(song.videoId)?.album?.takeIf { it.isNotBlank() } }.getOrNull()
            ?: origin?.videoId?.let { oid -> runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(oid)?.album?.takeIf { it.isNotBlank() } }.getOrNull() }
            ?: linkedFile?.albumName?.takeIf { it.isNotBlank() }
        val effectiveSec = secondsOf(song.durationText)
            ?: song.durationMillis().takeIf { it > 0 }?.let { (it / 1000L).toInt() }
            ?: LiveTrackDuration.secondsOf(song.videoId)
            ?: origin?.let { o -> secondsOf(o.durationText) ?: LiveTrackDuration.secondsOf(o.videoId) }
            ?: runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(song.videoId)?.seconds?.takeIf { it > 0 }?.let { Math.round(it).toInt() } }.getOrNull()
            ?: linkedFile?.durationText?.let(::secondsOf)
        val cacheKey = song.videoId + "\u0001" + song.title + "\u0001" + song.artist + "\u0001" + effectiveAlbum.orEmpty() + "\u0001" + (effectiveSec ?: 0)
        answers[cacheKey]?.let { return it.takeIf { v -> v != NONE } }
        val found = run {
            val picked = idKey(song)?.let { covers[it] }
            val base = PreferredSource.keyOf(song.title, song.artist) ?: return@run picked
            val album = effectiveAlbum?.let(OwnFileMatcher::key)?.takeIf { it.isNotEmpty() }
            album?.let { a -> covers["$base@$a"]?.let { return@run it } }
            if (picked != null) return@run picked
            val legacy = covers[base] ?: return@run null
            // An old title-and-artist cover: not on a version that has its own elsewhere.
            if (album != null && base in scoped()) return@run null
            if (song.videoId.isNotBlank()) {
                if (legacyLookedUpIds.size >= MAX_LEGACY_TRACKED) legacyLookedUpIds.clear()
                legacyLookedUpIds += song.videoId
            }
            val idx = legacyIndex()
            val isLiked = runCatching { com.music.bitchord.data.LikeLookup.isLiked(song) }.getOrDefault(false)
            if (!allowsLegacy(song, effectiveAlbum, effectiveSec, idx.inferredByUrl[legacy], idx.tracksByBase[base].orEmpty(), isLiked)) {
                return@run null
            }
            legacy
        }
            ?.takeUnless(::isGone)
        if (answers.size > 20_000) answers.clear()
        answers[cacheKey] = found ?: NONE
        return found
    }

    /** A picture of this phone that is no longer here (another phone's, or let go of): no pick at all. */
    private fun isGone(url: String): Boolean = url.startsWith("file:") && !fileOf(url).let { it != null && it.isFile }

    private fun fileOf(url: String): File? = runCatching { File(java.net.URI(url)) }.getOrNull()

    /** [url] to last: a picture taken out of a file is in the cache, which is let go of when space runs out. */
    private fun lasting(url: String): String {
        val dir = local?.parentFile ?: return url
        val from = url.takeIf { it.startsWith("file:") }?.let(::fileOf)?.takeIf { it.isFile && !it.startsWith(dir) } ?: return url
        return runCatching {
            val to = File(dir, "picked-covers/${from.name}")
            to.parentFile?.mkdirs()
            from.copyTo(to, overwrite = true)
            android.net.Uri.fromFile(to).toString()
        }.getOrDefault(url)
    }

    fun set(songs: List<Song>, picture: String) {
        val url = lasting(picture)
        // BitChord Audio: a picture kept on the phone for this address may be another one.
        OfflineCovers.forget(url)
        val written = songs.mapNotNull(::keyOf).toSet()
        written.forEach { covers[it] = url }
        songs.mapNotNull(::idKey).forEach { covers[it] = url }
        // The old cover for every version of the name goes: it was the one spilling over. Not
        // when it is one just picked: a song with no album is filed by its name alone, and its
        // file's copy, which has an album, took the pick away again.
        songs.forEach { s ->
            if (albumKey(s) != null) PreferredSource.keyOf(s.title, s.artist)?.takeIf { it !in written }?.let { covers.remove(it) }
        }
        com.music.bitchord.data.TrackLog.d("BitChord", "cover picked for ${written.joinToString()}: ${url.take(160)}")
        changed()
    }

    fun clear(songs: List<Song>) {
        songs.forEach { s ->
            keyOf(s)?.let { covers.remove(it) }
            idKey(s)?.let { covers.remove(it) }
            PreferredSource.keyOf(s.title, s.artist)?.let { covers.remove(it) }
        }
        changed()
    }

    @Volatile private var initialized = false
    @Volatile private var lastSaved = 0L

    private fun savedAt(text: String): Long = runCatching { JSONObject(text).optLong(SAVED_AT, 0L) }.getOrDefault(0L)

    private fun text(): String = JSONObject(covers as Map<*, *>).apply { put(SAVED_AT, lastSaved) }.toString()

    private fun changed() {
        answers.clear()
        scopedBases = null
        legacyIndex = null
        legacyLookedUpIds.clear()
        _version.value++
        lastSaved = System.currentTimeMillis()
        val text = text()
        local?.let { f -> runCatching { f.writeText(text) } }
        push(text)
    }

    /** What your picks are now, the same from one run to the next until one changes. */
    fun stamp(): String = local?.let { "${it.length()}:${it.lastModified()}" }.orEmpty()

    private val doc = object : CloudDocs.Store {
        override fun snapshot(): Map<String, String> = HashMap(covers)
        override fun apply(changes: Map<String, String?>) {
            changes.forEach { (k, v) -> if (v == null) covers.remove(k) else covers[k] = v }
            answers.clear()
            scopedBases = null
            legacyIndex = null
            legacyLookedUpIds.clear()
            _version.value++
            lastSaved = System.currentTimeMillis()
            local?.let { f -> runCatching { f.writeText(text()) } }
        }
    }

    private fun push(text: String = text()) {
        CloudDocs.changed(DOC)
        if (CloudDocs.active(DOC)) return
        scope.launch {
            val dir = remoteDir() ?: return@launch
            val u = AppSettings.webdavUsername.value
            val p = AppSettings.webdavPassword.value
            val bytes = text.toByteArray(Charsets.UTF_8)
            WebDavClient.ensureCollection(dir, u, p)
            WebDavClient.putFile(dir + FILE, bytes.inputStream(), bytes.size.toLong(), "application/json", u, p, overwrite = true)
        }
    }

    private fun read(text: String, replace: Boolean) = runCatching {
        val o = JSONObject(text)
        o.optLong(SAVED_AT, 0L).takeIf { it > lastSaved }?.let { lastSaved = it }
        o.keys().forEach { k ->
            if (k == SAVED_AT) return@forEach
            if (replace) covers[k] = o.getString(k) else covers.putIfAbsent(k, o.getString(k))
        }
        answers.clear()
        scopedBases = null
        legacyIndex = null
        legacyLookedUpIds.clear()
    }

    private fun remoteDir(): String? = com.music.bitchord.data.webdav.CloudFolder.base()

    private fun remoteUrl(): String? = remoteDir()?.let { it + FILE }
}
