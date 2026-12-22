package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.sources.OwnFileMatcher
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * BitChord Audio: where a release goes on an artist's page — among their albums, their singles,
 * or in "Also appears on" when it isn't theirs — and each release once.
 *
 * Counted over the release's whole track list where one is known (the Mac's, the catalogues',
 * YouTube Music's), never only over the files that happen to be in the library.
 */
object ArtistReleases {

    enum class Place { ALBUM, SINGLE, APPEARS }

    /** What is known of a release, for one artist. */
    class Facts(
        /** Its tracks, all of them; null when no whole list is known. */
        val total: Int?,
        /** How many are the artist's. */
        val theirs: Int,
        /** Whether [total] is a whole track list's, not only the files at hand. */
        val whole: Boolean = false,
        /** Whether [theirs] was counted over the whole list, not only over the songs at hand. */
        val counted: Boolean = false,
        /** Whose release it says it is: the artist's (true), somebody else's or several artists' (false), not known (null). */
        val credited: Boolean? = null,
        /** "album", "single", "ep", "compilation"… where a catalogue says so. */
        val type: String? = null,
        /** Its different songs: instrumentals and mixes of one count once. */
        val songs: Int? = null,
        /** Filed, or named, as a single. */
        val asSingle: Boolean = false,
    )

    /** Different songs from which a release is an album, whatever it is sold as. */
    private const val ALBUM_SONGS = 7
    private const val SINGLE_TRACKS = 3
    private val SINGLE_TYPE = Regex("""(?i)\b(single|ep)\b|シングル""")
    /** "…SPECIAL SINGLE", and not "Single Collection", which holds many. */
    private val SINGLE_NAME = Regex("""(?iu)\bsingle\b(?!\s*(collection|best|history))|シングル(?!\s*[・]?(コレクション|ベスト|集))""")

    /** Whether a release's (or its folder's) [name] says it is a single. */
    fun namedSingle(name: String): Boolean = SINGLE_NAME.containsMatchIn(name)

    private val VERSION = Regex("""\s*([(\[（【~〜～]|\s[-–—]\s).*$""")

    /** How many different songs [titles] are ("X", "X (Instrumental)" and "X -remix-" are one). */
    fun differentSongs(titles: List<String>): Int = titles.map { t ->
        OwnFileMatcher.key(t.replace(VERSION, "")).ifEmpty { OwnFileMatcher.key(t) }
    }.distinct().size

    fun place(f: Facts): Place {
        val total = f.total?.takeIf { it > 0 }
        if (total != null) {
            val under20 = f.theirs * 5 < total
            // Said to be theirs: only a count over its whole list says otherwise.
            if (under20 && (f.counted || f.credited != true)) return Place.APPEARS
            // Somebody else's, or a compilation: theirs only when half of it is.
            if (f.credited == false && f.theirs * 2 < total) return Place.APPEARS
        }
        return if (isSingle(f)) Place.SINGLE else Place.ALBUM
    }

    private fun isSingle(f: Facts): Boolean = when {
        (f.songs ?: 0) >= ALBUM_SONGS -> false
        !f.type.isNullOrBlank() -> SINGLE_TYPE.containsMatchIn(f.type)
        f.asSingle -> true
        else -> f.total != null && f.total <= SINGLE_TRACKS && f.whole
    }

    /**
     * Whether [more] songs of yours are really tracks of a release YouTube Music leaves out: it
     * lists [shown], of which you have [both]. A name in common isn't enough: a single, the album
     * after it and a folder can all be called as the artist. A release it shows nothing of is
     * your songs of it; a single is whole as listed.
     */
    fun completes(shown: Int, both: Int, more: Int, single: Boolean): Boolean =
        more > 0 && (shown == 0 || !single && both >= more)

    /** Whether a page's or a card's line ("Single • 2019") says it is a single or an EP. */
    fun saysSingle(line: String): Boolean = line.split('•', '·').any { KIND.matches(it.trim()) }

    // ── One release, one card ──

    private val YEAR = Regex("""(?<!\d)(19[5-9]\d|20[0-4]\d)(?!\d)""")
    private fun year(i: ShelfItem) = YEAR.findAll(i.subtitle).lastOrNull()?.value
    internal val ALBUM_SHELF = Regex("(?iu)album|álbum|アルバム")
    internal val SINGLE_SHELF = Regex("(?i)single|sencillo|シングル|\\beps?\\b")
    private val KIND = Regex("""(?i)^\s*(single|sencillo|ep|シングル)(?=\s*[•·]|\s*$)""")

    internal fun albumShelf(sections: List<HomeShelf>) =
        sections.indexOfFirst { it.layout == ShelfLayout.CARDS && ALBUM_SHELF.containsMatchIn(it.title) }

    internal fun singleShelf(sections: List<HomeShelf>) =
        sections.indexOfFirst { it.layout == ShelfLayout.CARDS && SINGLE_SHELF.containsMatchIn(it.title) && !ALBUM_SHELF.containsMatchIn(it.title) }

    /** The cards that may be one release listed twice: the same name and year among albums and singles. */
    fun twins(sections: List<HomeShelf>): List<Pair<ShelfItem, ShelfItem>> {
        val albums = sections.getOrNull(albumShelf(sections))?.items.orEmpty()
        val singles = sections.getOrNull(singleShelf(sections))?.items.orEmpty()
        val byName = albums.filter { it.browseId != null }.groupBy { OwnFileMatcher.key(it.title) }
        return singles.filter { it.browseId != null }.mapNotNull { s ->
            byName[OwnFileMatcher.key(s.title).ifEmpty { return@mapNotNull null }]
                ?.firstOrNull { a -> year(a) == null || year(s) == null || year(a) == year(s) }?.let { it to s }
        }
    }

    /**
     * [sections] with each release once. [songsOn] gives a YouTube Music release's tracks and
     * different songs, or null when not known: a single and the album it named share a name and a
     * year, so only their track lists tell them from one release listed twice. A "single" of
     * seven songs or more is an album.
     */
    fun once(sections: List<HomeShelf>, albumWord: String, songsOn: (String) -> Pair<Int, Int>?): List<HomeShelf> {
        val ai = albumShelf(sections)
        val si = singleShelf(sections)
        if (si < 0) return sections
        val dropAlbum = HashSet<String>()
        val dropSingle = HashSet<String>()
        for ((a, s) in twins(sections)) {
            val ofA = songsOn(a.browseId!!) ?: continue
            val ofS = songsOn(s.browseId!!) ?: continue
            when {
                ofS.second >= ALBUM_SONGS -> dropSingle += s.browseId!!
                ofA.first == ofS.first -> dropAlbum += a.browseId!!
            }
        }
        val moved = if (ai < 0) emptyList() else sections[si].items.filter { i ->
            i.browseId != null && i.browseId !in dropSingle && (songsOn(i.browseId!!)?.second ?: 0) >= ALBUM_SONGS
        }
        val movedIds = moved.mapTo(HashSet()) { it.browseId }
        return sections.mapIndexed { n, shelf ->
            when (n) {
                ai -> shelf.copy(items = shelf.items.filter { it.browseId !in dropAlbum } + moved.map { it.copy(subtitle = it.subtitle.replace(KIND, albumWord)) })
                si -> shelf.copy(items = shelf.items.filter { it.browseId !in dropSingle && it.browseId !in movedIds })
                else -> shelf
            }
        }.filterIndexed { n, shelf -> shelf.items.isNotEmpty() || n != ai && n != si }
    }

    // ── YouTube Music's track lists ──

    /** A YouTube Music release: its tracks, its different songs and how many tracks each credit has. */
    class Listing(val tracks: Int, val songs: Int, val credits: Map<String, Int>)

    private const val PREFS = "bitchord_release_listings"
    private const val KEPT_MS = 60L * 24 * 3600 * 1000
    private const val MAX_KEPT = 1_500
    @Volatile private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    /** The listing of [id] kept here, or null. */
    fun kept(id: String): Listing? = runCatching {
        val o = JSONObject(prefs?.getString(id, null) ?: return null)
        if (System.currentTimeMillis() - o.optLong("at") > KEPT_MS) return null
        val c = o.getJSONObject("c")
        Listing(o.getInt("n"), o.getInt("s"), c.keys().asSequence().associateWith { c.getInt(it) })
    }.getOrNull()

    /** Asks YouTube Music for the listings of [ids] not kept yet: a few at a time, one after another, kept for the next visits. */
    suspend fun fetch(ids: List<String>, most: Int = 6, waitMs: Long = 6_000) {
        val wanted = ids.distinct().filter { it.startsWith("MPREb") && kept(it) == null }.take(most)
        if (wanted.isEmpty()) return
        withTimeoutOrNull(waitMs) {
            for (id in wanted) {
                val page = YtMusicRepository.browseSongs(id).getOrNull() ?: continue
                // Only a whole list counts.
                if (page.songs.isEmpty() || page.continuation != null) continue
                val credits = JSONObject()
                page.songs.groupingBy { it.artist }.eachCount().forEach { (a, n) -> credits.put(a, n) }
                val o = JSONObject().put("at", System.currentTimeMillis()).put("n", page.songs.size)
                    .put("s", differentSongs(page.songs.map { it.title })).put("c", credits)
                prefs?.let { p ->
                    val edit = p.edit()
                    if (p.all.size > MAX_KEPT) edit.clear()
                    edit.putString(id, o.toString()).apply()
                }
            }
        }
    }
}
