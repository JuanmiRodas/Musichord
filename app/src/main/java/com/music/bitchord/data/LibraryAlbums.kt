package com.music.bitchord.data

import com.music.bitchord.data.library.LibraryNames
import com.music.bitchord.data.library.Releases
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository

/**
 * BitChord Audio: which albums the Library tab shows — the ones you like at least
 * [LIKED_PERCENT] % of, and the ones you saved in YouTube Music. No singles, nothing twice, no
 * folder's name passed off as an album. The rest of pCloud is behind a filter
 * ([AppSettings.libraryAllAlbums]).
 */
object LibraryAlbums {

    /** How much of an album you have to like for it to be shown. */
    const val LIKED_PERCENT = 40

    /** With no official track list, how many songs of it you need for it to count as an album. */
    const val MIN_TRACKS = 4

    /** An album of yours (pCloud, uploads), as kept for the shelf: its card and which songs it has. */
    class Own(
        val card: ShelfItem,
        val artist: String,
        /** Its different songs by its official track list; null when none is known. */
        val official: Int?,
        val single: Boolean,
        /** Its release, where the Mac linked it: "MPREb_…" or "dir:…". */
        val release: String?,
        /** Each file ([keyOf]), and beside it which song it is. */
        val files: LongArray,
        val titles: IntArray,
    ) {
        val songs: Int by lazy { titles.distinct().size }
        fun liked(likes: Set<Long>): Int = files.indices.filter { files[it] in likes }.distinctBy { titles[it] }.size
    }

    /** An album with songs you like, as YouTube Music has it. */
    class Liked(val card: ShelfItem, val artist: String, val liked: Int, val official: Int?, val single: Boolean)

    /** Whether [liked] songs are enough of an album of [official] songs, or of [have] when that isn't known. */
    fun enough(liked: Int, official: Int?, have: Int, percent: Int = LIKED_PERCENT): Boolean {
        val total = official ?: have.takeIf { it >= MIN_TRACKS } ?: return false
        return liked > 0 && liked * 100 >= percent * total
    }

    /** A file's id as a number, whatever way its address is written. */
    fun keyOf(id: String): Long {
        var h = -0x340d631b7bdddcdbL
        for (c in WebDavConfig.pathKey(id)) h = (h xor c.code.toLong()) * 0x100000001b3L
        return h
    }

    /**
     * The shelf's cards, those with the most liked songs first. [saved] are YouTube Music's own;
     * [likedOf] tells how many songs of one you like.
     */
    fun pick(
        saved: List<ShelfItem>,
        own: List<Own>,
        youTube: List<Liked>,
        likes: Set<Long>,
        likedOf: (ShelfItem) -> Int,
        percent: Int = LIKED_PERCENT,
    ): List<ShelfItem> {
        class Row(val card: ShelfItem, val artist: String?, val liked: Int, val release: String?)
        val rows = ArrayList<Row>()
        fun shown(card: ShelfItem, artist: String, release: String?) = rows.any { r ->
            r.card.browseId == card.browseId || release != null && (r.release == release || r.card.browseId == release) ||
                OwnLibrary.sameAlbum(r.card.title, card.title) &&
                (r.artist?.let { OwnLibrary.sameName(it, artist) } ?: r.card.subtitle.split('•', '·').any { OwnLibrary.sameName(it.trim(), artist) })
        }
        saved.filterNot { isSingle(it) }.forEach { rows += Row(it, null, likedOf(it), it.browseId) }
        val mine = own.asSequence().filterNot { it.single }.map { it to it.liked(likes) }
            .filter { (o, n) -> enough(n, o.official, o.songs, percent) }
            .map { (o, n) -> Row(o.card, o.artist, n, o.release) }
        val theirs = youTube.asSequence().filter { !it.single && it.official != null && enough(it.liked, it.official, 0, percent) }
            .map { Row(it.card, it.artist, it.liked, it.card.browseId) }
        // Yours before YouTube Music's of the same album: they play from your files.
        for (r in mine.sortedByDescending { it.liked } + theirs.sortedByDescending { it.liked }) {
            if (!shown(r.card, r.artist!!, r.release)) rows += r
        }
        return rows.sortedByDescending { it.liked }.map { it.card }
    }

    /** "Single • Artist": an EP is a record of its own. */
    private fun isSingle(card: ShelfItem) = card.subtitle.split('•', '·').any { SINGLE.matches(it.trim()) }
    private val SINGLE = Regex("(?i)single|sencillo|シングル")

    /** Whether [name] is where songs are kept, not a release of [artists] ("Unsorted", or a series' own name over many singers). */
    fun isNoAlbum(name: String, artists: Int): Boolean =
        !WebDavRepository.named(name) || WebDavRepository.discFolder(name) || LibraryNames.isSorting(name) ||
            OwnFileMatcher.key(name) in PLACES || artists >= 3 && LibraryNames.isSeries(name)

    private val PLACES = setOf("unsorted", "unknownalbum", "sinalbum", "downloads", "download", "descargas", "misc", "sueltas", "cancionessueltas")

    // ── What you like ──

    /** Your files that are liked, or share the heart of a liked song. */
    private fun likedFiles(): Set<Long> {
        val out = HashSet<Long>()
        for ((id, of) in LocalLikes.links.value) if (WebDavConfig.isWebDavId(id) && LocalLikes.hasLike(of)) out += keyOf(id)
        for (id in LocalLikes.liked.value.keys + LikedMusicCache.likedIds.value) if (LocalLikes.hasLike(id)) out += keyOf(id)
        return out
    }

    private fun likedByAlbum(): Map<String, List<Song>> = LikedMusicCache.likedSongs.value
        .filter { !it.isVideo && it.albumId?.startsWith("MPREb") == true && !it.albumName.isNullOrBlank() }
        .groupBy { it.albumId!! }

    private fun likedAlbums(byAlbum: Map<String, List<Song>>): List<Liked> = byAlbum.mapNotNull { (id, songs) ->
        val n = ArtistReleases.differentSongs(songs.map { it.title })
        if (n < 2) return@mapNotNull null
        val name = songs.first().albumName!!.trim()
        val by = songs.groupingBy { it.artist }.eachCount().maxByOrNull { it.value }!!.key
        val mapped = Releases.cachedAlbum(id)
        val listing = ArtistReleases.kept(id)
        val official = listing?.songs ?: mapped?.tracks?.takeIf { it.isNotEmpty() }?.let { t -> ArtistReleases.differentSongs(t.map { it.title }) }
        Liked(
            card = ShelfItem(name, by, OwnLibrary.albumCover(name, songs), null, id),
            artist = OwnLibrary.mainName(by),
            liked = n,
            official = official,
            single = ArtistReleases.place(ArtistReleases.Facts(listing?.tracks ?: mapped?.tracks?.size, n, whole = true, type = mapped?.type, songs = official, asSingle = ArtistReleases.namedSingle(name))) == ArtistReleases.Place.SINGLE,
        )
    }

    /** BitChord Audio: the last answer, and what it was worked out from. */
    private class Made(val saved: List<ShelfItem>, val own: List<Own>, val likes: Set<Long>, val byAlbum: Map<String, Int>, val at: Long, val items: List<ShelfItem>)
    @Volatile private var made: Made? = null
    private const val MADE_KEPT_MS = 60 * 60_000L

    /**
     * YouTube Music's Albums shelf ([saved], null when it has none) as the Library shows it, or
     * null when there is nothing to show.
     */
    @Synchronized
    fun shelf(saved: HomeShelf?, title: String): HomeShelf? {
        val own = OwnLibrary.ownAlbums()
        val mine = saved?.items.orEmpty()
        val items = if (AppSettings.libraryAllAlbums.value) {
            val names = mine.map { it.title }.distinct()
            mine + own.map { it.card }.filter { a -> names.none { OwnLibrary.sameAlbum(it, a.title) } }
        } else {
            val likes = likedFiles()
            val byAlbum = likedByAlbum()
            // The likes that arrive while the app opens mostly change none of this.
            val counts = byAlbum.mapValues { it.value.size }
            val now0 = System.currentTimeMillis()
            made?.takeIf { it.own === own && it.saved == mine && it.byAlbum == counts && it.likes == likes && now0 - it.at in 0 until MADE_KEPT_MS }?.let {
                return if (it.items.isEmpty()) null else (saved ?: HomeShelf(title = title, items = emptyList())).copy(items = it.items)
            }
            val theirs = likedAlbums(byAlbum)
            val picked = pick(mine, own, theirs, likes, { c -> byAlbum[c.browseId]?.size ?: 0 })
            // How many more or fewer another share would show.
            val at = listOf(30, 50).joinToString { p -> "$p %: " + (own.count { !it.single && enough(it.liked(likes), it.official, it.songs, p) }) }
            val now = own.count { !it.single && enough(it.liked(likes), it.official, it.songs) }
            TrackLog.d("BitChord", "library albums: ${picked.size} shown, of ${own.size} in pCloud and ${mine.size} saved; $now of pCloud's by $LIKED_PERCENT % liked ($at); ${theirs.count { it.official == null }} on YouTube Music with no track list yet; ${likes.size} liked files")
            made = Made(mine, own, likes, counts, now0, picked)
            picked
        }
        if (items.isEmpty()) return null
        return (saved ?: HomeShelf(title = title, items = emptyList())).copy(items = items)
    }

    /**
     * At night: the track lists of the YouTube Music albums you like two songs or more of, which
     * is what tells how much of each you like. One at a time, each asked for once.
     */
    suspend fun learnLists() {
        val wanted = likedByAlbum().filterValues { l -> l.distinctBy { OwnFileMatcher.key(it.title) }.size >= 2 }.keys.filter { ArtistReleases.kept(it) == null }
        for (id in wanted) {
            if (!NightShift.breathe()) return
            ArtistReleases.fetch(listOf(id))
            kotlinx.coroutines.delay(4_000)
        }
    }
}
