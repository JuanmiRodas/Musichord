package com.music.bitchord.data.library

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.TopPick
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.Normalizer
import java.util.Locale

/**
 * BitChord Audio: transparent local filtering for YouTube Music's "New albums & singles"
 * (`FEmusic_new_releases` / `FEmusic_explore`) shelf and global "Not interested" / AI blocking
 * across Home recommendations and Top Picks.
 */
object NewReleasesFilter {
    private const val PREFS = "bitchord_new_releases_filter"
    private const val KEY_ONLY_FOLLOWED = "only_followed"
    private const val KEY_HIDE_AI = "hide_ai"
    private const val KEY_DISMISSED_ALBUMS = "dismissed_albums"
    private const val KEY_DISMISSED_ARTISTS = "dismissed_artists"
    private const val KEY_AI_ARTISTS = "ai_artists"

    data class Config(
        val onlyFollowed: Boolean = true,
        val hideAi: Boolean = true,
        val dismissedAlbums: Set<String> = emptySet(),
        val dismissedArtists: Set<String> = emptySet(),
        val aiArtists: Set<String> = emptySet(),
    )

    data class Stats(
        val fromYtm: Int = 0,
        val kept: Int = 0,
        val hiddenUnfollowed: Int = 0,
        val hiddenAi: Int = 0,
        val hiddenDismissed: Int = 0,
        val knownArtistCount: Int = 0,
    )

    data class Context(
        val followedArtists: Set<String> = emptySet(),
        val subscribedArtists: Set<String> = emptySet(),
        val likedSongByArtist: Map<String, String> = emptyMap(),
        val listenedArtists: Set<String> = emptySet(),
        val reasonLikedSong: (String) -> String = { "Porque te gusta «$it»" },
        val reasonFollowed: (String) -> String = { "Porque sigues a $it" },
        val reasonLibrary: (String) -> String = { "Porque tienes música de $it en Biblioteca" },
        val reasonListened: (String) -> String = { "Porque escuchas a $it" },
        val reasonNewYtm: String = "Novedad en YouTube Music",
    ) {
        val allKnownArtists: Set<String>
            get() = buildSet {
                addAll(subscribedArtists)
                addAll(followedArtists)
                addAll(listenedArtists)
                addAll(likedSongByArtist.keys)
            }

        internal val likedSongByKey: Map<String, String> by lazy {
            buildMap {
                for ((rawKey, song) in likedSongByArtist) {
                    if (rawKey.isBlank() || song.isBlank()) continue
                    putIfAbsent(rawKey, song)
                    val norm = key(rawKey)
                    if (norm.isNotEmpty()) putIfAbsent(norm, song)
                    for (ak in artistKeys(rawKey)) putIfAbsent(ak, song)
                }
            }
        }

        internal val subscribedKeys: Set<String> by lazy {
            subscribedArtists.flatMapTo(HashSet()) { artistKeys(it) }
        }

        internal val followedKeys: Set<String> by lazy {
            followedArtists.flatMapTo(HashSet()) { artistKeys(it) }
        }

        internal val listenedKeys: Set<String> by lazy {
            listenedArtists.flatMapTo(HashSet()) { artistKeys(it) }
        }

        internal val allKnownKeys: Set<String> by lazy {
            HashSet<String>(subscribedKeys.size + followedKeys.size + listenedKeys.size + likedSongByKey.size).apply {
                addAll(subscribedKeys)
                addAll(followedKeys)
                addAll(listenedKeys)
                addAll(likedSongByKey.keys)
            }
        }
    }

    private var prefs: SharedPreferences? = null
    private val _config = MutableStateFlow(Config())
    val config: StateFlow<Config> = _config.asStateFlow()

    private val _stats = MutableStateFlow(Stats())
    val stats: StateFlow<Stats> = _stats.asStateFlow()

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private val SHELF_TITLES = setOf(
        "new albums & singles",
        "albums & singles",
        "new releases",
        "nuevos álbumes y sencillos",
        "álbumes y singles nuevos",
        "álbumes y sencillos nuevos",
        "novedades",
    )

    private val AI_PATTERNS = listOf(
        Regex("""\b(suno|udio|mubert|boomy)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(artificial\s+intelligence|ai[-\s]?generated|ai\s+music|ai\s+cover|ai\s+song|ai\s+album|ai\s+remix|ai\s+band|ai\s+lofi|ai\s+beats|ai\s+project|ai\s+radio|ai\s+slop|ai\s+artist)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(hecho\s+con\s+ia|generado\s+con\s+ia|m[uú]sica\s+ia|creado\s+con\s+ia|ia\s+generativa|artista\s+ia|banda\s+ia)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bA\.?I\.?\b"""),
    )

    private val AI_CONTEXT = Regex("""\b(music|cover|song|album|remix|band|lofi|lo-fi|radio|beats?|project|generated|vocal|sing|orchestra|symphony|artist|slop|m[uú]sica|canci[oó]n|[aá]lbum|artista|banda|ia)\b""", RegexOption.IGNORE_CASE)

    private val TYPE_TOKENS = setOf("album", "álbum", "single", "sencillo", "ep", "playlist", "video", "song", "canción", "artist", "artista")
    private val YEAR_ONLY = Regex("""^\d{4}$""")

    fun init(context: android.content.Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        prefs = p
        _config.value = Config(
            onlyFollowed = p.getBoolean(KEY_ONLY_FOLLOWED, true),
            hideAi = p.getBoolean(KEY_HIDE_AI, true),
            dismissedAlbums = p.getStringSet(KEY_DISMISSED_ALBUMS, emptySet()).orEmpty().toSet(),
            dismissedArtists = p.getStringSet(KEY_DISMISSED_ARTISTS, emptySet()).orEmpty().toSet(),
            aiArtists = p.getStringSet(KEY_AI_ARTISTS, emptySet()).orEmpty().toSet(),
        )
    }

    fun isNewReleasesShelf(title: String): Boolean {
        val s = Normalizer.normalize(title.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        if (s in SHELF_TITLES) return true
        val hasAlbum = "album" in s || "álbum" in s
        val hasSingle = "single" in s || "sencillo" in s
        return (hasAlbum && hasSingle) || "new release" in s || "novedad" in s || "lanzamiento" in s
    }

    internal fun key(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}]+"""), "")

    /**
     * BitChord Audio: expands an artist name or bilingual credit into normalized O(1) lookup keys
     * (full, Latin, CJK, and official Latin alias when present).
     */
    internal fun artistKeys(name: String): Set<String> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>(6)
        val parts = LibraryFiling.credited(trimmed).ifEmpty { listOf(trimmed) }
        fun addVariants(raw: String) {
            val k = key(raw)
            if (k.isNotEmpty()) out += k
            out.addAll(OwnLibrary.artistIndexKeys(raw))
        }
        addVariants(trimmed)
        for (part in parts) {
            val p = part.trim()
            if (p.isEmpty()) continue
            addVariants(p)
            val official = runCatching {
                com.music.bitchord.data.names.OfficialNames
                    .get(com.music.bitchord.data.names.OfficialNames.Kind.ARTIST, p, null)
                    ?.takeIf { it.source.official }
                    ?.latin
            }.getOrNull()
            if (!official.isNullOrBlank()) addVariants(official)
        }
        return out
    }

    internal fun titleArtistKey(title: String, artist: String): String =
        "${key(title)}|${key(artist)}"

    internal fun albumKey(item: ShelfItem): String =
        item.browseId?.takeIf { it.isNotBlank() }
            ?: titleArtistKey(item.title, artistOf(item))

    internal fun artistOf(item: ShelfItem): String {
        val segments = item.subtitle.split('•', '·')
            .map { it.trim() }
            .filter { seg ->
                seg.isNotBlank() &&
                    seg.lowercase(Locale.ROOT) !in TYPE_TOKENS &&
                    !YEAR_ONLY.matches(seg)
            }
        if (segments.isNotEmpty()) return segments.first()
        val parsed = InnertubeParser.artistFromSubtitle(item.subtitle).trim()
        return if (parsed.isNotBlank() && parsed.lowercase(Locale.ROOT) !in TYPE_TOKENS && !YEAR_ONLY.matches(parsed)) {
            parsed
        } else {
            ""
        }
    }

    internal fun artistParts(item: ShelfItem): List<String> {
        val raw = LinkedHashSet<String>()
        val main = artistOf(item)
        if (main.isNotBlank()) {
            LibraryFiling.credited(main).ifEmpty { listOf(main) }.forEach { raw += it }
        }
        val parsed = InnertubeParser.artistFromSubtitle(item.subtitle).trim()
        if (parsed.isNotBlank() && parsed.lowercase(Locale.ROOT) !in TYPE_TOKENS && !YEAR_ONLY.matches(parsed)) {
            LibraryFiling.credited(parsed).ifEmpty { listOf(parsed) }.forEach { raw += it }
        }
        return raw.mapNotNull { key(it).takeIf(String::isNotEmpty) }.distinct()
    }

    internal fun isLikelyAi(title: String, subtitle: String, flaggedAiArtists: Set<String> = _config.value.aiArtists): Boolean {
        val parts = artistParts(ShelfItem(title, subtitle, null, null, null))
        if (parts.any { it in flaggedAiArtists }) return true
        val combined = "$title $subtitle"
        for (i in 0..2) {
            if (AI_PATTERNS[i].containsMatchIn(combined)) return true
        }
        return AI_PATTERNS[3].containsMatchIn(combined) && AI_CONTEXT.containsMatchIn(combined)
    }

    internal fun isDismissed(item: ShelfItem, cfg: Config = _config.value): Boolean {
        if (item.browseId != null && item.browseId in cfg.dismissedAlbums) return true
        val artist = artistOf(item)
        if (titleArtistKey(item.title, artist) in cfg.dismissedAlbums) return true
        val parts = artistParts(item)
        return parts.any { it in cfg.dismissedArtists }
    }

    internal fun matchesKnownArtist(artist: String, knownKeys: Set<String>): Boolean {
        if (artist.isBlank() || knownKeys.isEmpty()) return false
        return artistKeys(artist).any { it in knownKeys }
    }

    internal fun reasonFor(item: ShelfItem, ctx: Context): String {
        val artistDisplay = artistOf(item)
        val primaryParts = if (artistDisplay.isNotBlank()) {
            LibraryFiling.credited(artistDisplay).ifEmpty { listOf(artistDisplay) }
        } else {
            emptyList()
        }
        val normParts = artistParts(item)
        val partKeys = primaryParts.map { it to artistKeys(it) }
        val allItemKeys = LinkedHashSet<String>().apply {
            addAll(normParts)
            for ((_, keys) in partKeys) addAll(keys)
        }

        // 1. Liked song by this artist
        for (k in allItemKeys) {
            ctx.likedSongByKey[k]?.takeIf { it.isNotBlank() }?.let { songTitle ->
                return ctx.reasonLikedSong(songTitle)
            }
        }
        // 2. YouTube Music subscribed artist
        for ((idx, entry) in partKeys.withIndex()) {
            val (part, keys) = entry
            if (keys.any { it in ctx.subscribedKeys }) {
                return ctx.reasonFollowed(part.ifBlank { artistDisplay })
            }
            if (idx == 0 && normParts.any { it in ctx.subscribedKeys }) {
                return ctx.reasonFollowed(artistDisplay.ifBlank { part })
            }
        }
        // 3. Artist in Biblioteca
        for ((idx, entry) in partKeys.withIndex()) {
            val (part, keys) = entry
            if (keys.any { it in ctx.followedKeys }) {
                return ctx.reasonLibrary(part.ifBlank { artistDisplay })
            }
            if (idx == 0 && normParts.any { it in ctx.followedKeys }) {
                return ctx.reasonLibrary(artistDisplay.ifBlank { part })
            }
        }
        // 4. Recently listened artist
        for ((part, keys) in partKeys) {
            if (keys.any { it in ctx.listenedKeys }) {
                return ctx.reasonListened(part.ifBlank { artistDisplay })
            }
        }
        return ctx.reasonNewYtm
    }

    /** Backwards-compatible overload taking a flat list of known artist names. */
    fun filter(
        shelves: List<HomeShelf>,
        knownArtists: Collection<String>,
        cfg: Config = _config.value,
    ): List<HomeShelf> = filter(
        shelves = shelves,
        ctx = Context(followedArtists = knownArtists.toSet()),
        cfg = cfg,
    )

    fun filter(
        shelves: List<HomeShelf>,
        ctx: Context,
        cfg: Config = _config.value,
    ): List<HomeShelf> {
        val knownKeys = ctx.allKnownKeys
        val hasTarget = shelves.any { isNewReleasesShelf(it.title) }

        var fromYtm = 0
        var kept = 0
        var hiddenUnfollowed = 0
        var hiddenAi = 0
        var hiddenDismissed = 0

        val out = shelves.map { shelf ->
            val isNewRel = isNewReleasesShelf(shelf.title)
            val keptItems = shelf.items.mapNotNull { item ->
                val artist = artistOf(item)
                val dismissed = isDismissed(item, cfg)
                val ai = cfg.hideAi && isLikelyAi(item.title, item.subtitle, cfg.aiArtists)
                if (isNewRel) {
                    fromYtm++
                    when {
                        dismissed -> { hiddenDismissed++; null }
                        ai -> { hiddenAi++; null }
                        cfg.onlyFollowed && !matchesKnownArtist(artist, knownKeys) -> {
                            hiddenUnfollowed++; null
                        }
                        else -> {
                            kept++
                            item.copy(reason = reasonFor(item, ctx))
                        }
                    }
                } else {
                    if (dismissed || ai) null else item
                }
            }
            if (isNewRel) {
                shelf.copy(items = keptItems, layout = ShelfLayout.LARGE_CARDS)
            } else {
                shelf.copy(items = keptItems)
            }
        }

        if (hasTarget) {
            _stats.value = Stats(
                fromYtm = fromYtm,
                kept = kept,
                hiddenUnfollowed = hiddenUnfollowed,
                hiddenAi = hiddenAi,
                hiddenDismissed = hiddenDismissed,
                knownArtistCount = knownKeys.size,
            )
        }
        return out
    }

    /** Filters Top Picks cards using the same dismissed albums/artists and AI blocking rules. */
    fun filterTopPicks(picks: List<TopPick>?, cfg: Config = _config.value): List<TopPick>? {
        if (picks == null) return null
        return picks.filterNot { pick ->
            val artist = pick.artistName.orEmpty()
            val fakeItem = ShelfItem(pick.title, artist, null, null, pick.browseId)
            isDismissed(fakeItem, cfg) || (cfg.hideAi && isLikelyAi(pick.title, artist, cfg.aiArtists))
        }
    }

    private fun update(transform: (Config) -> Config) {
        val next = transform(_config.value)
        _config.value = next
        prefs?.edit()
            ?.putBoolean(KEY_ONLY_FOLLOWED, next.onlyFollowed)
            ?.putBoolean(KEY_HIDE_AI, next.hideAi)
            ?.putStringSet(KEY_DISMISSED_ALBUMS, next.dismissedAlbums)
            ?.putStringSet(KEY_DISMISSED_ARTISTS, next.dismissedArtists)
            ?.putStringSet(KEY_AI_ARTISTS, next.aiArtists)
            ?.apply()
        _version.value++
    }

    fun setOnlyFollowed(on: Boolean) = update { it.copy(onlyFollowed = on) }
    fun setHideAi(on: Boolean) = update { it.copy(hideAi = on) }

    fun dismissAlbum(item: ShelfItem) = dismissAlbum(item.browseId, item.title, item.subtitle)

    fun dismissAlbum(browseId: String?, title: String, subtitle: String) {
        val keys = LinkedHashSet<String>()
        if (!browseId.isNullOrBlank()) keys += browseId
        val artist = artistOf(ShelfItem(title, subtitle, null, null, browseId))
        if (title.isNotBlank()) keys += titleArtistKey(title, artist)
        if (keys.isEmpty()) return
        update { it.copy(dismissedAlbums = it.dismissedAlbums + keys) }
    }

    fun dismissAlbumKey(albumKey: String) = update { it.copy(dismissedAlbums = it.dismissedAlbums + albumKey) }

    fun dismissArtist(artist: String) {
        val parts = artistParts(ShelfItem("", artist, null, null, null))
        if (parts.isEmpty()) return
        update { it.copy(dismissedArtists = it.dismissedArtists + parts) }
    }

    fun markAiArtist(artist: String) {
        val parts = artistParts(ShelfItem("", artist, null, null, null))
        if (parts.isEmpty()) return
        update { it.copy(aiArtists = it.aiArtists + parts) }
    }

    fun restoreAlbum(albumKey: String) = update { it.copy(dismissedAlbums = it.dismissedAlbums - albumKey) }
    fun restoreArtist(artistKey: String) = update { it.copy(dismissedArtists = it.dismissedArtists - artistKey) }
    fun restoreAiArtist(artistKey: String) = update { it.copy(aiArtists = it.aiArtists - artistKey) }
    fun clearAll() = update { it.copy(dismissedAlbums = emptySet(), dismissedArtists = emptySet(), aiArtists = emptySet()) }
}
