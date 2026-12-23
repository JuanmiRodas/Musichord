package com.music.bitchord.data.catalog

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.video.VideoRef

/**
 * BitChord Audio: the library's openings and endings linked to their videos on AnimeThemes,
 * `catalog/theme-videos.json`: `{ "videos": { "<BITCHORD_ID>": "Pokemon-OP1.webm" } }`, a song
 * the library has no file of under "ytm:<YouTube id>". Made on the Mac from the catalog, by series and title, so the phone has nothing to search for
 * them. Read once a session, the first time a video of an anime song is wanted.
 */
object ThemeVideos {
    private const val FILE = "theme-videos.json"
    private const val RETRY_MS = 10 * 60_000L

    @Volatile private var videos: Map<String, String>? = null
    @Volatile private var triedAt = 0L

    /** The video of the catalog song [rec] ("bc:…", "ytm:…"), when it is linked. */
    suspend fun of(rec: String): VideoRef? {
        val all = videos ?: read() ?: return null
        return all[keyOf(rec)]?.let(::refOf)
    }

    /** Every song linked, as [keyOf] writes it, to its video's file name; empty when they can't be read. */
    suspend fun all(): Map<String, String> = videos ?: read().orEmpty()

    /** A YouTube id as it is written: its capitals tell it apart from another. */
    internal fun keyOf(rec: String): String =
        rec.trim().let { if (it.startsWith("ytm:")) it else it.removePrefix("bc:").trim().lowercase() }

    private suspend fun read(): Map<String, String>? {
        if (System.currentTimeMillis() - triedAt < RETRY_MS) return null
        triedAt = System.currentTimeMillis()
        val o = CatalogStore.json(FILE)?.optJSONObject("videos") ?: return null
        val map = HashMap<String, String>(o.length() * 2)
        o.keys().forEach { k -> map[k] = o.getString(k) }
        videos = map
        TrackLog.d("VideoMode", "AnimeThemes: ${map.size} songs of the library linked to their videos")
        return map
    }

    internal fun refOf(name: String) = VideoRef(
        VideoRef.Site.ANIMETHEMES,
        "https://v.animethemes.moe/$name|https://a.animethemes.moe/${name.substringBeforeLast('.')}.ogg",
    )
}
