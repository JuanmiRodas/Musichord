package com.music.bitchord.data

import com.music.bitchord.data.catalog.CatalogSongs
import com.music.bitchord.data.model.Song

/**
 * BitChord Audio: what kind of version a song is, for leaving kinds out of an artist's or a
 * series' Shuffle (held down). The catalog says it of its songs; any other song is read from
 * its title ("Instrumental", "Off Vocal", "Karaoke", "TV Size", "Remix", "Live").
 */
object ShuffleFilter {

    /** The kinds that can be left out, in the order the sheet lists them. */
    val CATEGORIES = listOf("instrumental", "karaoke", "tv_size", "remix", "live")

    /** [song]'s kind of version, or null for an original vocal version. */
    fun versionOf(song: Song): String? =
        CatalogSongs.versionOf(song.videoId)?.let(::categoryOf)?.takeIf { it in CATEGORIES } ?: fromTitle(song.title)

    /** A catalog version as one of [CATEGORIES] ("off_vocal" → "karaoke"). */
    fun categoryOf(version: String): String = when (version.lowercase()) {
        "off_vocal", "offvocal", "karaoke", "backing" -> "karaoke"
        "instrumental", "bgm" -> "instrumental"
        "tv_size", "tv", "short" -> "tv_size"
        "remix", "mix" -> "remix"
        "live" -> "live"
        else -> version.lowercase()
    }

    private val KARAOKE = Regex("(?i)\\b(off[ -]?vocal|karaoke|backing track|オフボーカル|カラオケ)\\b|オフボーカル|カラオケ")
    private val INSTRUMENTAL = Regex("(?i)\\b(instrumental|inst\\.?|bgm)(\\b|\\))|インスト")
    private val TV = Regex("(?i)\\b(tv[ -]?(size|ver\\.?|version|edit))\\b")
    private val REMIX = Regex("(?i)\\b(remix|re-mix|mix ver)\\b")
    private val LIVE = Regex("(?i)(\\(|\\[|- )live\\b|\\blive (at|in|from|ver)")

    private fun fromTitle(title: String): String? = when {
        KARAOKE.containsMatchIn(title) -> "karaoke"
        INSTRUMENTAL.containsMatchIn(title) -> "instrumental"
        TV.containsMatchIn(title) -> "tv_size"
        REMIX.containsMatchIn(title) -> "remix"
        LIVE.containsMatchIn(title) -> "live"
        else -> null
    }
}
