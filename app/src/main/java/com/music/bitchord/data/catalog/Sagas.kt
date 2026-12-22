package com.music.bitchord.data.catalog

import com.music.bitchord.data.catalog.SeriesV3.Item
import com.music.bitchord.data.catalog.SeriesV3.Saga
import com.music.bitchord.data.catalog.SeriesV3.Show

/**
 * BitChord Audio: a page of many games and series ("Tales of"), whose `page.json` gathers its
 * `shows` in `sagas` (SERIES_PAGES_SPEC.md §3.1). Every tab lists them saga by saga, in the
 * page's order, under up to three names: the saga, the game or series, and its season.
 */
object Sagas {

    /**
     * [items] in the order of [shows], each show's kept as they are, with the names that change
     * from one show to the next above it. Items of no known show go last, without a name. As they
     * are when the page has no [sagas], or none of them says its show.
     */
    fun arrange(items: List<Item>, sagas: List<Saga>, shows: List<Show>): List<Item> {
        if (sagas.isEmpty()) return items
        val place = shows.withIndex().associate { (i, s) -> s.id to i }
        if (items.none { it !is Item.Heading && it.show in place }) return items
        val out = ArrayList<Item>()
        var above = emptyList<String>()
        val sorted = items.filter { it !is Item.Heading }.sortedBy { place[it.show] ?: Int.MAX_VALUE }
        for (item in sorted) {
            val path = place[item.show]?.let { pathOf(shows[it], sagas, shows) }.orEmpty()
            if (path != above) {
                // The first name that differs, and all those under it.
                val same = path.zip(above).takeWhile { (a, b) -> a == b }.size
                for (level in same until path.size) out += Item.Heading(path[level], item.show, item.lang, level + 1)
                above = path
            }
            out += item
        }
        return out
    }

    /** The names above [show]'s songs. A saga of a single show has just its own, if they are the same. */
    fun pathOf(show: Show, sagas: List<Saga>, shows: List<Show>): List<String> {
        val saga = sagas.firstOrNull { it.id == show.saga } ?: return listOf(show.heading)
        val path = listOfNotNull(saga.title, show.group, show.heading)
        val alone = shows.count { it.saga == saga.id } == 1
        return if (alone && path.last() == saga.title) listOf(saga.title) else path
    }

    /** The shows a chip stands for: those of the saga [id], or the show [id] itself. */
    fun showsOf(id: String, shows: List<Show>): Set<String> =
        shows.filter { it.saga == id }.map { it.id }.toSet().ifEmpty { setOf(id) }

    /** [rows] without the headings left with nothing under them; [level] is null for what isn't a heading. */
    fun <T> withoutEmpty(rows: List<T>, level: (T) -> Int?): List<T> {
        val out = ArrayList<T>(rows.size)
        // From the end: the level of the heading that follows, or past any of them when a song does.
        var next = 0
        for (r in rows.asReversed()) {
            val l = level(r)
            if (l != null && next <= l) continue
            out += r
            next = l ?: Int.MAX_VALUE
        }
        return out.asReversed().toList()
    }
}
