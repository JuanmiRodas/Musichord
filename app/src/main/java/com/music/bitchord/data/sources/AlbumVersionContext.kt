package com.music.bitchord.data.sources

import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.webdav.LibraryIndex
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * BitChord Audio: album-context analysis per artist.
 *
 * Detects albums whose tracks share titles with other albums by the same artist
 * but mostly have different durations or version markers (re-recordings, alternate
 * versions, untagged live albums), so individual tracks whose duration happens to
 * match by coincidence or is unknown stay separated from the original recordings.
 *
 * True compilations / Greatest Hits / Deluxe editions holding the original studio
 * recordings stay compatible.
 */
object AlbumVersionContext {

    internal const val SAME_DRIFT_SEC = 3
    internal const val DIVERGENT_DRIFT_SEC = 4

    internal data class TrackInfo(
        val albumKey: String,
        val albumName: String,
        val title: String,
        val baseTitleKeys: Set<String>,
        val durationSec: Int?,
        val kinds: Set<String>,
    ) {
        private val titleKinds: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) { OwnFileMatcher.kindsOf(title, null) }

        /** What the title itself says of which version it is ("~tri.Version~", "Album version", "(Re-echoed by …)"), or "". */
        val named: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
            OwnFileMatcher.versionLabel(title).orEmpty() + titleKinds.sorted().joinToString("") + OwnFileMatcher.statedVersion(title)
        }

        /** Whether the title says the song was made anew: the mark of an album of new versions. */
        val madeAnew: Boolean get() = titleKinds.any { it == "anniversary" || it == "rerecord" || it == "edition" }
    }

    internal data class ArtistAlbumProfile(
        val alternateAlbums: Set<String>,
        val incompatiblePairs: Set<Pair<String, String>>,
    ) {
        companion object {
            val EMPTY = ArtistAlbumProfile(emptySet(), emptySet())
        }
    }

    private val NOTE_RE = Regex("""\s*[(\[（【][^)\]）】]*[)\]）】]\s*""")
    private val DASH_SUFFIX_RE = Regex("""\s+[-–—/／|｜]\s+.*$""")
    private val UNCLOSED_RE = Regex("""\s*[(\[（【][^)\]）】]*$""")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("AlbumVersionContext"))
    private val cache = ConcurrentHashMap<String, ArtistAlbumProfile>()
    private val testOverrides = ConcurrentHashMap<String, ArtistAlbumProfile>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var cacheLib: String = ""
    @Volatile private var cacheLiked: Int = -1
    @Volatile private var likedByArtist: Pair<List<com.music.bitchord.data.model.Song>, Map<String, List<com.music.bitchord.data.model.Song>>>? = null

    private fun artistKey(artist: String): String =
        OwnFileMatcher.key(artist.substringBefore(',').trim())

    private fun pairKey(a: String, b: String): Pair<String, String> =
        if (a <= b) a to b else b to a

    private fun durationSecOf(text: String?): Int? =
        text?.split(':')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.takeIf { it.isNotEmpty() }
            ?.fold(0) { acc, n -> acc * 60 + n }
            ?.takeIf { it > 0 }

    internal fun baseTitleKeys(title: String): Set<String> {
        val out = LinkedHashSet<String>()
        OwnFileMatcher.titleKeys(title).filter { it.length >= 3 }.forEach(out::add)
        val bare = title
            .replace(NOTE_RE, " ")
            .replace(UNCLOSED_RE, "")
            .replace(DASH_SUFFIX_RE, "")
            .trim()
        OwnFileMatcher.key(bare).takeIf { it.length >= 3 }?.let(out::add)
        val withoutNotes = title.replace(NOTE_RE, " ").replace(UNCLOSED_RE, "").trim()
        OwnFileMatcher.key(withoutNotes).takeIf { it.length >= 3 }?.let(out::add)
        return out
    }

    private fun sharesKey(a: TrackInfo, b: TrackInfo): Boolean =
        a.baseTitleKeys.any { it in b.baseTitleKeys }

    private fun isDivergent(a: TrackInfo, b: TrackInfo): Boolean =
        a.kinds != b.kinds ||
            (a.durationSec != null && b.durationSec != null && abs(a.durationSec - b.durationSec) > DIVERGENT_DRIFT_SEC)

    /**
     * BitChord Audio: divergent with nothing in the titles to say so, which is what makes an album
     * suspect. A compilation of songs that each say they are another version hides nothing: the
     * titles keep them apart, and its songs are the ones their singles and albums have.
     */
    private fun isUntoldDivergent(a: TrackInfo, b: TrackInfo): Boolean = a.kinds == b.kinds && a.named == b.named && isDivergent(a, b)

    /** An album's songs, each once: the library holds copies of a file, and your likes the song again. */
    private fun eachOnce(tracks: List<TrackInfo>): List<TrackInfo> {
        val out = ArrayList<TrackInfo>(tracks.size)
        for (t in tracks) {
            if (out.none { it.kinds == t.kinds && it.named == t.named && sharesKey(it, t) && !isDivergent(it, t) }) out += t
        }
        return out
    }

    private fun isSame(a: TrackInfo, b: TrackInfo): Boolean =
        a.kinds == b.kinds &&
            a.durationSec != null && b.durationSec != null &&
            abs(a.durationSec - b.durationSec) <= SAME_DRIFT_SEC

    internal fun analyze(tracks: List<TrackInfo>): ArtistAlbumProfile {
        val valid = tracks.filter { it.albumKey.isNotBlank() && it.baseTitleKeys.isNotEmpty() }
        if (valid.size < 2) return ArtistAlbumProfile.EMPTY

        val byAlbum = valid.groupBy { it.albumKey }.mapValues { (_, list) -> eachOnce(list) }
        if (byAlbum.size < 2) return ArtistAlbumProfile.EMPTY

        val albumKeys = byAlbum.keys.toList()
        val albumNames = byAlbum.mapValues { (_, list) -> list.first().albumName }

        // 1. Pairwise incompatibility between distinct albums sharing titles.
        val incompatiblePairs = LinkedHashSet<Pair<String, String>>()
        for (i in albumKeys.indices) {
            val aKey = albumKeys[i]
            val aName = albumNames.getValue(aKey)
            val aTracks = byAlbum.getValue(aKey)
            for (j in i + 1 until albumKeys.size) {
                val bKey = albumKeys[j]
                val bName = albumNames.getValue(bKey)
                if (OwnFileMatcher.sameAlbum(aName, bName)) continue
                val bTracks = byAlbum.getValue(bKey)

                var pairSame = 0
                var pairDiff = 0
                var untold = false
                for (tA in aTracks) {
                    val candidates = bTracks.filter { sharesKey(tA, it) }
                    if (candidates.isEmpty()) continue
                    val best = candidates.minWithOrNull(
                        compareBy<TrackInfo> { if (it.kinds == tA.kinds) 0 else 1 }
                            .thenBy { c ->
                                if (tA.durationSec != null && c.durationSec != null) {
                                    abs(tA.durationSec - c.durationSec)
                                } else {
                                    Int.MAX_VALUE
                                }
                            },
                    ) ?: continue
                    when {
                        // Told apart by the titles: no evidence against the other songs.
                        isUntoldDivergent(tA, best) -> {
                            pairDiff++
                            untold = true
                        }
                        isDivergent(tA, best) -> if (tA.madeAnew || best.madeAnew) pairDiff++
                        isSame(tA, best) -> pairSame++
                    }
                }
                if (untold && pairDiff >= 2 && pairDiff * 100 >= (pairDiff + pairSame) * 40) {
                    incompatiblePairs += pairKey(aKey, bKey)
                }
            }
        }

        // 2. Album-level alternate-version detection (covers career-spanning re-recordings
        //    and untagged live albums spanning multiple earlier releases).
        // BitChord Audio: index tracks by baseTitleKey so step 2 runs in O(N) instead of O(N^2),
        // and evaluate in two passes so unmistakable re-recording / live albums cannot poison
        // the original studio albums they cover.
        val byTitleKey = HashMap<String, MutableList<TrackInfo>>(valid.size * 2)
        for (t in valid) {
            for (k in t.baseTitleKeys) {
                byTitleKey.getOrPut(k) { ArrayList(2) } += t
            }
        }
        class AltStats(
            val sameCount: Int,
            val diffCount: Int,
            val untold: Boolean,
            val divergentOtherAlbums: Int,
            val explicitVersionTracks: Int,
            val totalTracks: Int,
        )
        fun evaluateAlternate(aKey: String, ignoredOtherAlbums: Set<String>): AltStats {
            val aTracks = byAlbum.getValue(aKey)
            val aName = albumNames.getValue(aKey)
            val explicitVersionTracks = aTracks.count { it.kinds.isNotEmpty() }
            var sameCount = 0
            var diffCount = 0
            var untold = false
            val divergentOtherAlbums = LinkedHashSet<String>()

            for (tA in aTracks) {
                val others = LinkedHashSet<TrackInfo>()
                for (k in tA.baseTitleKeys) {
                    val bucket = byTitleKey[k] ?: continue
                    for (other in bucket) {
                        if (other.albumKey != aKey &&
                            other.albumKey !in ignoredOtherAlbums &&
                            !OwnFileMatcher.sameAlbum(aName, other.albumName)
                        ) {
                            others += other
                        }
                    }
                }
                if (others.isEmpty()) continue
                if (others.any { isSame(tA, it) }) {
                    sameCount++
                } else {
                    // BitChord Audio: only what the titles don't explain, or this album's own
                    // word that its songs are new. A studio album whose songs have an
                    // instrumental, a remix or a live take elsewhere is no album of versions.
                    val divOthers = others.filter { isUntoldDivergent(tA, it) || tA.madeAnew && isDivergent(tA, it) }
                    if (divOthers.isNotEmpty()) {
                        diffCount++
                        if (divOthers.any { isUntoldDivergent(tA, it) }) untold = true
                        divOthers.forEach { divergentOtherAlbums += it.albumKey }
                    }
                }
            }
            return AltStats(sameCount, diffCount, untold, divergentOtherAlbums.size, explicitVersionTracks, aTracks.size)
        }

        // Pass 1: greedily pick unmistakable career-spanning re-recording / untagged live albums,
        // highest divergent ratio first, ignoring already-picked ones so a cover/re-recording album
        // cannot tie with or poison the original studio albums it draws from.
        val primaryAlternates = LinkedHashSet<String>()
        while (true) {
            var bestKey: String? = null
            var bestRatio = -1
            var bestAlbums = -1
            var bestDiff = -1
            for (aKey in albumKeys) {
                if (aKey in primaryAlternates || byAlbum.getValue(aKey).size < 2) continue
                val st = evaluateAlternate(aKey, primaryAlternates)
                val overlap = st.sameCount + st.diffCount
                if (st.untold && st.diffCount >= 3 &&
                    overlap > 0 && st.diffCount * 100 >= overlap * 70 &&
                    st.diffCount * 100 >= st.totalTracks * 50 &&
                    st.divergentOtherAlbums >= 2
                ) {
                    val ratio = st.diffCount * 100 / st.totalTracks
                    if (ratio > bestRatio ||
                        (ratio == bestRatio && st.divergentOtherAlbums > bestAlbums) ||
                        (ratio == bestRatio && st.divergentOtherAlbums == bestAlbums && st.diffCount > bestDiff)
                    ) {
                        bestKey = aKey
                        bestRatio = ratio
                        bestAlbums = st.divergentOtherAlbums
                        bestDiff = st.diffCount
                    }
                }
            }
            if (bestKey == null) break
            primaryAlternates += bestKey
        }

        // Pass 2: ignore primary alternates so they cannot poison the original studio albums.
        val alternateAlbums = LinkedHashSet<String>(primaryAlternates)
        for (aKey in albumKeys) {
            if (aKey in primaryAlternates || byAlbum.getValue(aKey).size < 2) continue
            val st = evaluateAlternate(aKey, primaryAlternates)
            val overlap = st.sameCount + st.diffCount
            if (st.untold && st.diffCount >= 2 &&
                overlap > 0 && st.diffCount * 100 >= overlap * 50 &&
                // BitChord Audio: two songs of fourteen that share a title with others ("Bonustrack") say nothing of the rest.
                st.diffCount * 100 >= st.totalTracks * 25 &&
                (st.divergentOtherAlbums >= 2 || st.explicitVersionTracks >= 2)
            ) {
                alternateAlbums += aKey
            }
        }

        return if (alternateAlbums.isEmpty() && incompatiblePairs.isEmpty()) {
            ArtistAlbumProfile.EMPTY
        } else {
            ArtistAlbumProfile(alternateAlbums, incompatiblePairs)
        }
    }

    private fun checkStamp() {
        val lib = runCatching { WebDavRepository.version() }.getOrDefault("")
        val liked = runCatching { LikedMusicCache.likedSongs.value.size }.getOrDefault(0)
        if (lib != cacheLib || liked != cacheLiked) {
            cacheLib = lib
            cacheLiked = liked
            cache.clear()
        } else if (cache.size > 500) {
            cache.clear()
        }
    }

    /** BitChord Audio: groups liked songs by artist string once per list snapshot (~600 keys vs ~4k songs). */
    private fun groupedLiked(): Map<String, List<com.music.bitchord.data.model.Song>> {
        val list = runCatching { LikedMusicCache.likedSongs.value }.getOrDefault(emptyList())
        likedByArtist?.takeIf { it.first === list }?.let { return it.second }
        val grouped = list.groupBy { it.artist }
        likedByArtist = list to grouped
        return grouped
    }

    private fun computeProfile(artist: String): ArtistAlbumProfile {
        val byId = LinkedHashMap<String, com.music.bitchord.data.model.Song>()
        runCatching { LibraryIndex.artist(artist) }.getOrDefault(emptyList())
            .forEach { s -> byId[s.videoId] = s }
        for ((groupArtist, songs) in groupedLiked()) {
            if (OwnFileMatcher.sameArtist(artist, groupArtist)) {
                for (s in songs) byId.putIfAbsent(s.videoId, s)
            }
        }

        // BitChord Audio: prefer LibraryLinks canonical titles (e.g. "(Maqueta)") over raw ID3 tags
        // so demos/live/acoustic cuts are never misread as untagged divergent studio recordings.
        val webdavIds = byId.keys.filter { com.music.bitchord.data.webdav.WebDavConfig.isWebDavId(it) }
        val recs = if (webdavIds.isNotEmpty()) {
            runCatching { com.music.bitchord.data.library.LibraryLinks.recsForBatch(webdavIds) }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }

        val tracks = byId.values.mapNotNull { s ->
            val album = s.albumName?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val aKey = OwnFileMatcher.key(album)
            if (aKey.isEmpty()) return@mapNotNull null
            val title = recs[s.videoId]?.title?.takeIf { it.isNotBlank() } ?: s.title
            val sec = s.durationMillis().takeIf { it > 0 }?.let { (it / 1000).toInt() }
                ?: durationSecOf(s.durationText)
            TrackInfo(
                albumKey = aKey,
                albumName = album,
                title = title,
                baseTitleKeys = baseTitleKeys(title),
                durationSec = sec,
                kinds = OwnFileMatcher.kindsOf(title, album),
            )
        }
        return analyze(tracks)
    }

    private fun isMainThread(): Boolean =
        runCatching { android.os.Looper.myLooper() == android.os.Looper.getMainLooper() }.getOrDefault(false)

    private fun profileFor(artist: String): ArtistAlbumProfile {
        val key = artistKey(artist)
        if (key.isEmpty()) return ArtistAlbumProfile.EMPTY
        testOverrides[key]?.let { return it }
        checkStamp()
        cache[key]?.let { return it }
        if (isMainThread()) {
            if (inFlight.add(key)) {
                scope.launch {
                    try {
                        checkStamp()
                        val profile = computeProfile(artist)
                        cache[key] = profile
                        if (profile.alternateAlbums.isNotEmpty() || profile.incompatiblePairs.isNotEmpty()) {
                            runCatching { AlbumAppearances.invalidate(clearContext = false) }
                        }
                    } finally {
                        inFlight.remove(key)
                    }
                }
            }
            return ArtistAlbumProfile.EMPTY
        }
        val profile = computeProfile(artist)
        cache[key] = profile
        return profile
    }

    fun isAlternateVersionAlbum(artist: String?, album: String?): Boolean {
        if (artist.isNullOrBlank() || album.isNullOrBlank()) return false
        val k = OwnFileMatcher.key(album)
        if (k.isEmpty()) return false
        return k in profileFor(artist).alternateAlbums
    }

    fun areIncompatibleAlbums(artist: String?, albumA: String?, albumB: String?): Boolean {
        if (artist.isNullOrBlank() || (albumA.isNullOrBlank() && albumB.isNullOrBlank())) return false
        if (!albumA.isNullOrBlank() && !albumB.isNullOrBlank() && OwnFileMatcher.sameAlbum(albumA, albumB)) return false
        val profile = profileFor(artist)
        if (profile.alternateAlbums.isEmpty() && profile.incompatiblePairs.isEmpty()) return false
        val kA = albumA?.let(OwnFileMatcher::key)?.takeIf { it.isNotEmpty() }
        val kB = albumB?.let(OwnFileMatcher::key)?.takeIf { it.isNotEmpty() }
        if (kA != null && kA in profile.alternateAlbums) return true
        if (kB != null && kB in profile.alternateAlbums) return true
        if (kA != null && kB != null && pairKey(kA, kB) in profile.incompatiblePairs) return true
        return false
    }

    fun invalidate() {
        cache.clear()
        likedByArtist = null
    }

    /** BitChord Audio: drops cached artist album profiles and liked grouping under memory pressure. */
    fun releaseCache() {
        cache.clear()
        likedByArtist = null
    }

    internal fun setProfileForTest(artist: String, profile: ArtistAlbumProfile?) {
        val key = artistKey(artist)
        if (key.isEmpty()) return
        if (profile == null) testOverrides.remove(key) else testOverrides[key] = profile
    }

    internal fun clearForTest() {
        cache.clear()
        testOverrides.clear()
        inFlight.clear()
        likedByArtist = null
        cacheLib = ""
        cacheLiked = -1
    }
}
