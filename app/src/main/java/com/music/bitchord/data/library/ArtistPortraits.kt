package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.AppleCatalogue
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.canvas.AppleArtistArtRepository
import com.music.bitchord.data.model.HomeShelf

/**
 * BitChord Audio: the picture behind an artist's page (Apple Music's, else YouTube Music's), kept
 * for the cards that open it: an artist's projects. Asked again when the page with those cards
 * opens, so a new picture shows without going into each.
 */
object ArtistPortraits {
    private const val PREFS = "bitchord_artist_portraits"
    private const val EVERY_MS = 10 * 60_000L

    @Volatile private var prefs: android.content.SharedPreferences? = null
    private val asked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        if (prefs == null) prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    /** The picture last seen behind the page of the laid-out artist [key]. */
    fun of(key: String): String? = prefs?.getString("art:$key", null)

    /** Asks for the pictures of [artists] again. Returns whether any changed. */
    suspend fun refresh(artists: List<ArtistPages.Artist>): Boolean {
        var changed = false
        for (artist in artists) if (runCatching { refresh(artist) }.getOrDefault(false)) changed = true
        return changed
    }

    private suspend fun refresh(artist: ArtistPages.Artist): Boolean {
        val p = prefs ?: return false
        val now = System.currentTimeMillis()
        if (now - (asked[artist.key] ?: 0L) < EVERY_MS) return false
        val id = artist.channel ?: p.getString("id:${artist.key}", null)
            ?: YtMusicRepository.findArtistPageId(artist.name).getOrNull()?.also { p.edit().putString("id:${artist.key}", it).apply() }
            ?: return false
        val page = YtMusicRepository.artistLanding(id).getOrNull() ?: return false
        asked[artist.key] = now
        val apple = AppleArtistArtRepository.artFor(id, artist.name, again = true) { AppleCatalogue.titlesOf(page.songs, page.sections) }
        val before = of(artist.key)
        // Apple didn't answer: the picture there is stays, not YouTube's in its place for a while.
        if (apple == null && before != null && !AppleArtistArtRepository.settled(id)) return false
        val url = apple?.heroUrl ?: page.thumbnailUrl ?: return false
        if (url == before) return false
        p.edit().putString("art:${artist.key}", url).apply()
        TrackLog.d("BitChord", "artist pages: picture of '${artist.name}' ${if (before == null) "found" else "changed"} (${if (apple != null) "Apple Music" else "YouTube Music"})")
        return true
    }

    /** [sections] with the pictures known now on the cards of [projects]. */
    fun on(sections: List<HomeShelf>, projects: List<ArtistPages.Artist>): List<HomeShelf> {
        val art = projects.mapNotNull { a -> of(a.key)?.let { ArtistPages.pageIdOf(a) to it } }.toMap()
        if (art.isEmpty()) return sections
        return sections.map { s ->
            if (s.items.none { it.browseId in art }) s else s.copy(items = s.items.map { i -> art[i.browseId]?.let { i.copy(thumbnailUrl = it) } ?: i })
        }
    }
}
