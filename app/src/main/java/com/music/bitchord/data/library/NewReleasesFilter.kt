package com.music.bitchord.data.library

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.Normalizer
import java.util.Locale

/**
 * BitChord Audio: transparent local filtering for YouTube Music's "New albums & singles"
 * (`FEmusic_new_releases` / `FEmusic_explore`) shelf on Home.
 *
 * YouTube Music returns a raw discovery feed; this filter hides unfollowed artists (not present in
 * Biblioteca, likes, or listening history), likely AI-generated releases, and albums/artists you
 * dismissed with "Not interested". Everything stays local and editable from the Filters sheet.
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
        "novedades",
    )

    private val AI_PATTERNS = listOf(
        Regex("""\b(suno|udio|mubert|boomy)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(artificial\s+intelligence|ai[-\s]?generated|ai\s+music|ai\s+cover|ai\s+song|ai\s+album|ai\s+remix|ai\s+band|ai\s+lofi|ai\s+beats|ai\s+project|ai\s+radio)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(hecho\s+con\s+ia|generado\s+con\s+ia|m[uú]sica\s+ia|creado\s+con\s+ia|ia\s+generativa)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bA\.?I\.?\b"""),
    )

    private val AI_CONTEXT = Regex("""\b(music|cover|song|album|remix|band|lofi|lo-fi|radio|beats?|project|generated|vocal|sing|orchestra|symphony|m[uú]sica|canci[oó]n|[aá]lbum|ia)\b""", RegexOption.IGNORE_CASE)

    private val TYPE_TOKENS = setOf("album", "álbum", "single", "sencillo", "ep", "playlist", "video")
    private val YEAR_ONLY = Regex("""^\d{4}$""")

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _config.value = Config(
            onlyFollowed = p.getBoolean(KEY_ONLY_FOLLOWED, true),
            hideAi = p.getBoolean(KEY_HIDE_AI, true),
            dismissedAlbums = p.getStringSet(KEY_DISMISSED_ALBUMS, emptySet()).orEmpty().toSet(),
            dismissedArtists = p.getStringSet(KEY_DISMISSED_ARTISTS, emptySet()).orEmpty().toSet(),
            aiArtists = p.getStringSet(KEY_AI_ARTISTS, emptySet()).orEmpty().toSet(),
        )
    }

    fun isNewReleasesShelf(title: String): Boolean =
        title.trim().lowercase(Locale.ROOT) in SHELF_TITLES

    internal fun key(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}]+"""), "")

    internal fun albumKey(item: ShelfItem): String =
        item.browseId?.takeIf { it.isNotBlank() }
            ?: "${key(item.title)}|${key(artistOf(item))}"

    internal fun artistOf(item: ShelfItem): String {
        val parsed = InnertubeParser.artistFromSubtitle(item.subtitle).trim()
        if (parsed.isNotBlank() && parsed.lowercase(Locale.ROOT) !in TYPE_TOKENS && !YEAR_ONLY.matches(parsed)) {
            return parsed
        }
        return item.subtitle.split('•', '·')
            .map { it.trim() }
            .firstOrNull { seg ->
                seg.isNotBlank() &&
                    seg.lowercase(Locale.ROOT) !in TYPE_TOKENS &&
                    !YEAR_ONLY.matches(seg)
            }.orEmpty()
    }

    internal fun isLikelyAi(title: String, subtitle: String, flaggedAiArtists: Set<String> = _config.value.aiArtists): Boolean {
        val combined = "$title $subtitle"
        val artist = key(InnertubeParser.artistFromSubtitle(subtitle))
        if (artist.isNotEmpty() && artist in flaggedAiArtists) return true
        // First 3 regexes are high-confidence AI music markers
        for (i in 0..2) {
            if (AI_PATTERNS[i].containsMatchIn(combined)) return true
        }
        // Bare "AI"/"A.I." only counts when accompanied by music/AI context words
        return AI_PATTERNS[3].containsMatchIn(combined) && AI_CONTEXT.containsMatchIn(combined)
    }

    internal fun matchesKnownArtist(artist: String, knownKeys: Set<String>, knownRaw: Collection<String>): Boolean {
        if (artist.isBlank() || knownKeys.isEmpty()) return false
        val primary = LibraryFiling.credited(artist).ifEmpty { listOf(artist) }
        for (part in primary) {
            val k = key(part)
            if (k.isNotEmpty() && k in knownKeys) return true
        }
        return primary.any { part -> knownRaw.any { OwnLibrary.samePerson(part, it) } }
    }

    fun filter(
        shelves: List<HomeShelf>,
        knownArtists: Collection<String>,
        cfg: Config = _config.value,
    ): List<HomeShelf> {
        val hasTarget = shelves.any { isNewReleasesShelf(it.title) }
        if (!hasTarget) return shelves
        val knownRaw = knownArtists.filter { it.isNotBlank() }.distinct()
        val knownKeys = knownRaw.mapNotNull { key(it).takeIf(String::isNotEmpty) }.toSet()

        var fromYtm = 0
        var kept = 0
        var hiddenUnfollowed = 0
        var hiddenAi = 0
        var hiddenDismissed = 0

        val out = shelves.map { shelf ->
            if (!isNewReleasesShelf(shelf.title)) return@map shelf
            val keptItems = shelf.items.filter { item ->
                fromYtm++
                val artist = artistOf(item)
                val ak = albumKey(item)
                val ark = key(artist)
                when {
                    ak in cfg.dismissedAlbums || (ark.isNotEmpty() && ark in cfg.dismissedArtists) -> {
                        hiddenDismissed++; false
                    }
                    cfg.hideAi && isLikelyAi(item.title, item.subtitle, cfg.aiArtists) -> {
                        hiddenAi++; false
                    }
                    cfg.onlyFollowed && knownKeys.isNotEmpty() && !matchesKnownArtist(artist, knownKeys, knownRaw) -> {
                        hiddenUnfollowed++; false
                    }
                    else -> {
                        kept++; true
                    }
                }
            }
            shelf.copy(items = keptItems)
        }
        _stats.value = Stats(
            fromYtm = fromYtm,
            kept = kept,
            hiddenUnfollowed = hiddenUnfollowed,
            hiddenAi = hiddenAi,
            hiddenDismissed = hiddenDismissed,
            knownArtistCount = knownKeys.size,
        )
        return out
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

    fun dismissAlbum(item: ShelfItem) = update { it.copy(dismissedAlbums = it.dismissedAlbums + albumKey(item)) }
    fun dismissAlbumKey(albumKey: String) = update { it.copy(dismissedAlbums = it.dismissedAlbums + albumKey) }
    fun dismissArtist(artist: String) {
        val k = key(artist).takeIf { it.isNotEmpty() } ?: return
        update { it.copy(dismissedArtists = it.dismissedArtists + k) }
    }
    fun markAiArtist(artist: String) {
        val k = key(artist).takeIf { it.isNotEmpty() } ?: return
        update { it.copy(aiArtists = it.aiArtists + k) }
    }

    fun restoreAlbum(albumKey: String) = update { it.copy(dismissedAlbums = it.dismissedAlbums - albumKey) }
    fun restoreArtist(artistKey: String) = update { it.copy(dismissedArtists = it.dismissedArtists - artistKey) }
    fun restoreAiArtist(artistKey: String) = update { it.copy(aiArtists = it.aiArtists - artistKey) }
    fun clearAll() = update { it.copy(dismissedAlbums = emptySet(), dismissedArtists = emptySet(), aiArtists = emptySet()) }
}
