package com.music.bitchord.data.catalog

import com.music.bitchord.data.catalog.SeriesV3.Item

/**
 * BitChord Audio: how a series lists its openings and endings. With few of them, or few in each
 * season, they go together in one tab, as they aired: OP1, ED1, ED2, OP2, ED3… A long-running
 * series keeps a tab for each.
 */
object ThemeOrder {

    /** Fewer openings than this in the whole series: one tab, nothing between its seasons. */
    private const val SMALL_SERIES = 10
    /** Fewer openings than this in a season: its openings and endings go together. */
    private const val SHORT_SEASON = 6
    /** An ending this many episodes before the first opening is still listed after it (OP1 from episode 2). */
    private const val FIRST_OPENING_SLACK = 3

    /** [id]: how a page's `page.json` asks for it (`"themes"`), when the rule here isn't to decide. */
    enum class Layout(val id: String, val together: Boolean, val separated: Boolean) {
        /** Together, in one run. */
        ONE_RUN("together", true, false),
        /** Together, under each season's name. */
        BY_SEASON("together-by-season", true, true),
        /** A tab each, under each season's name. */
        APART("apart-by-season", false, true),
        /** A tab each, in one run. */
        APART_ONE_RUN("apart", false, false),
        ;

        companion object {
            /** The one [id] names; null when it names none. */
            fun of(id: String?): Layout? = entries.firstOrNull { it.id == id }
        }
    }

    /**
     * How a series lists them: as its page asks ([asked]), else by its [openings] in all; [perSeason] (how many each season
     * has) is only asked for when the total doesn't settle it. Mostly short seasons go together,
     * mostly long ones apart — by where most of the openings are, so one season over the limit
     * doesn't change the rest.
     */
    suspend fun layout(asked: Layout?, openings: Int, seasons: Int, perSeason: suspend () -> Collection<Int>): Layout {
        if (asked != null) return asked
        if (openings < SMALL_SERIES) return Layout.ONE_RUN
        if (seasons < 2) return Layout.APART
        val counts = perSeason()
        val short = counts.filter { it < SHORT_SEASON }.sum()
        return if (short * 2 > counts.sum()) Layout.BY_SEASON else Layout.APART
    }

    /**
     * [openings] and [endings] in one list: seasons from the oldest, and within each, songs as
     * they aired. [separated]: each season under its [title]; one with many openings has them
     * and its endings apart, each named ([openingsName], [endingsName]).
     */
    fun together(
        openings: List<Item.Track>,
        endings: List<Item.Track>,
        shows: List<String>,
        separated: Boolean,
        title: (String) -> String,
        openingsName: String,
        endingsName: String,
    ): List<Item> {
        val ops = openings.groupBy { it.show }
        val eds = endings.groupBy { it.show }
        val known = shows.filter { it in ops || it in eds }
        val all = known + (ops.keys + eds.keys).filter { it !in known }
        // A season's year is its first song's; without one, that of the season before it.
        var last = 0
        val years = all.associateWith { s ->
            ((ops[s].orEmpty() + eds[s].orEmpty()).firstNotNullOfOrNull { it.year } ?: last).also { last = it }
        }
        val out = ArrayList<Item>()
        for (s in all.sortedBy { years.getValue(it) }) {
            val o = ops[s].orEmpty()
            val e = eds[s].orEmpty()
            val name = s?.takeIf { separated }?.let(title)
            if (name != null && o.size >= SHORT_SEASON && e.isNotEmpty()) {
                out += Item.Heading("$name · $openingsName", s)
                out += o
                out += Item.Heading("$name · $endingsName", s)
                out += e
            } else {
                if (name != null) out += Item.Heading(name, s)
                out += interleave(o, e)
            }
        }
        return out
    }

    /** One season's openings and endings as they aired, each kept in its own order. */
    private fun interleave(ops: List<Item.Track>, eds: List<Item.Track>): List<Item.Track> {
        val out = ArrayList<Item.Track>(ops.size + eds.size)
        var i = 0
        var j = 0
        while (i < ops.size && j < eds.size) {
            if (endingFirst(ops, i, eds, j)) out += eds[j++] else out += ops[i++]
        }
        while (i < ops.size) out += ops[i++]
        while (j < eds.size) out += eds[j++]
        return out
    }

    /** By first episode; without both, by year; else as far into its list as each one is. The opening goes first on a tie. */
    private fun endingFirst(ops: List<Item.Track>, i: Int, eds: List<Item.Track>, j: Int): Boolean {
        val op = ops[i]
        val ed = eds[j]
        if (op.episode != null && ed.episode != null) {
            return ed.episode + (if (i == 0) FIRST_OPENING_SLACK else 0) < op.episode
        }
        if (op.year != null && ed.year != null && op.year != ed.year) return i > 0 && ed.year < op.year
        return j * ops.size < i * eds.size
    }

    /** The first episode of "1-26", "27-30, 39" or "1–82"; null for "special". */
    fun firstEpisode(episodes: String): Int? = Regex("^\\D{0,3}(\\d+)").find(episodes.trim())?.groupValues?.get(1)?.toIntOrNull()
}
