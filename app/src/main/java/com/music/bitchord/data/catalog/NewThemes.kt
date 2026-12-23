package com.music.bitchord.data.catalog

import com.music.bitchord.data.video.AnimeThemes

/**
 * BitChord Audio: which openings and endings of AnimeThemes a series page hasn't got, and where
 * each one goes. Only what comes after the last one the page has of each anime: a hole further
 * back is how the page was made, not something new.
 */
object NewThemes {

    /** A song the page lists: its season, its label, its videos on AnimeThemes and every name it goes by. */
    class Listed(val show: String?, val slot: String?, val ending: Boolean, val videos: Set<String>, val names: List<String>)

    /** A season of the page, by all its names. */
    class Season(val id: String, val names: List<String>)

    /** [aired] goes on the page as [slot] of [show]; [season]: the anime, when the page hasn't got that season. */
    class Found(val anime: AnimeThemes.Anime, val aired: AnimeThemes.Aired, val show: String?, val slot: String, val season: AnimeThemes.Anime?)

    /** An anime this many years old or less can start a season of the page, or its first endings. */
    private const val RECENT_YEARS = 1

    /** What a series airs as; its films, OVAs and specials have their own places. */
    private val SEASONS = setOf("TV", "ONA")

    private val VIDEO = Regex("^(.+)-(OP|ED)(\\d*)(?=[^0-9]|$)")

    /** The video "OnePiece-OP28v2.webm" is of: "OnePiece", an opening, the 28th. */
    class Video(val anime: String, val ending: Boolean, val number: Int)

    fun videoOf(name: String): Video? = VIDEO.find(name)?.let { m ->
        Video(m.groupValues[1], m.groupValues[2] == "ED", m.groupValues[3].toIntOrNull() ?: 1)
    }

    fun recent(anime: AnimeThemes.Anime, thisYear: Int): Boolean = anime.year != null && anime.year >= thisYear - RECENT_YEARS

    /**
     * The themes of [animes] missing from [listed]. [sameTitle]: whether a song that goes by some
     * names is a theme. [seasonId]: the id a new season gets.
     */
    fun find(
        listed: List<Listed>,
        animes: List<AnimeThemes.Anime>,
        seasons: List<Season>,
        thisYear: Int,
        sameTitle: (List<String>, AnimeThemes.Theme) -> Boolean,
    ): List<Found> {
        val out = ArrayList<Found>()
        val taken = listed.mapTo(HashSet()) { place(it.show, it.ending, ThemeEdits.numberOf(it.slot)) }
        for (anime in animes.sortedBy { it.year ?: 0 }) {
            val own = anime.themes.flatMapTo(HashSet()) { t -> t.videos.mapNotNull { videoOf(it)?.anime } }
            // The page's songs that are this anime's, each with its number there.
            val pairs = listed.mapNotNull { e ->
                val videos = e.videos.mapNotNull(::videoOf)
                val number = videos.firstOrNull { it.anime in own && it.ending == e.ending }?.number
                    ?: if (videos.isEmpty()) anime.themes.firstOrNull { it.ending == e.ending && sameTitle(e.names, it.theme) }?.number else null
                number?.let { e to it }
            }
            for (ending in listOf(false, true)) {
                val themes = anime.themes.filter { it.ending == ending }.distinctBy { it.number }.sortedBy { it.number }
                if (themes.isEmpty()) continue
                val last = pairs.filter { it.first.ending == ending }.maxByOrNull { it.second }
                val show: String?
                val ahead: Int
                val after: Int
                var season: AnimeThemes.Anime? = null
                if (last != null) {
                    show = last.first.show
                    after = last.second
                    // "Theme", "OP-SNES": a page with labels of its own isn't numbered from here.
                    ahead = (ThemeEdits.numberOf(last.first.slot) ?: continue) - after
                } else {
                    if (!recent(anime, thisYear)) continue
                    val known = pairs.maxByOrNull { it.second }?.first
                    val named = if (known == null) seasonOf(anime, seasons) else null
                    if (known == null && named == null) {
                        if (anime.format !in SEASONS) continue
                        season = anime
                    }
                    show = when {
                        known != null -> known.show
                        named == null -> seasonId(anime)
                        // The songs that say no season are the first one's.
                        named === seasons.first() && listed.any { it.show == null } -> null
                        else -> named.id
                    }
                    // Songs there that can't be told to be this anime's or not: left alone.
                    if (listed.any { it.show == show && it.ending == ending }) continue
                    after = 0
                    ahead = 0
                }
                for (t in themes) {
                    if (t.number <= after) continue
                    val number = t.number + ahead
                    if (number < 1 || listed.any { it.show == show && it.ending == ending && sameTitle(it.names, t.theme) }) continue
                    if (!taken.add(place(show, ending, number))) continue
                    out += Found(anime, t, show, (if (ending) "ED" else "OP") + number, season)
                }
            }
        }
        return out
    }

    fun seasonId(anime: AnimeThemes.Anime): String = anime.slug.lowercase().replace('_', '-')

    private fun place(show: String?, ending: Boolean, number: Int?) = Triple(show, ending, number)

    private fun seasonOf(anime: AnimeThemes.Anime, seasons: List<Season>): Season? {
        val names = anime.names.mapTo(HashSet(), ::nameKey) - ""
        return seasons.firstOrNull { it.id == seasonId(anime) } ?: seasons.firstOrNull { s -> s.names.any { nameKey(it) in names } }
    }

    /** A title as it is compared: its letters and digits, of any script. */
    fun nameKey(s: String): String = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "").lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }
}
