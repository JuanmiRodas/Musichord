package com.music.bitchord.data

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.delay

/**
 * BitChord Audio: keeps Liked Music one list with YouTube Music's.
 *
 * A song liked here that YouTube didn't seem to have when you liked it (your
 * pCloud file, a JioSaavn copy, a song whose name is spelt differently there)
 * is liked only on the phone. In the background, on Wi-Fi, each one is looked
 * for on YouTube Music again ([LocalLikes.findOnYouTube]: the Mac's song links
 * first; for those without one a search, then its artist's releases), and once found it is
 * liked there, so the YouTube Music app has it too, and the copy here is linked to it (its heart is that song's heart).
 * Each song is tried again once a week until found.
 */
object LikeLinker {

    private const val TAG = "BitChord"
    // "_3": those not found before the song links and the artists' releases were asked are tried again at once.
    private const val PREFS = "bitchord_like_linker_3"
    private const val RETRY_AFTER_MS = 7L * 24 * 60 * 60 * 1000

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    @Volatile
    private var running = false

    suspend fun run() {
        if (running) return
        running = true
        try {
            val now = System.currentTimeMillis()
            val local = LocalLikes.liked.value.values.filter { s ->
                LocalLikes.youTubeOf(s.videoId) == null &&
                    now - (prefs?.getLong(s.videoId, 0L) ?: 0L) > RETRY_AFTER_MS
            }
            if (local.isEmpty()) return
            TrackLog.d(TAG, "likes: looking for ${local.size} songs liked only here on YouTube Music")
            var linked = 0
            var refused = 0
            for (song in local) {
                if (AppSettings.meteredConnection.value != false) break
                // BitChord Audio: 54 songs took three and a half hours without letting any other job
                // of the night have its turn, and Liked Music wasn't read to its end.
                if (!NightShift.breathe()) break
                val yt = runCatching { LocalLikes.findOnYouTube(song, thorough = true) }.getOrNull()
                // BitChord Audio: un-liked while it was looked for: nothing to send.
                if (song.videoId !in LocalLikes.liked.value) continue
                if (yt == null) {
                    TrackLog.d(TAG, "likes: '${song.title}' · ${song.artist} (${song.durationText ?: "?"}) still not found on YouTube Music")
                    prefs?.edit()?.putLong(song.videoId, System.currentTimeMillis())?.apply()
                } else if (YtMusicRepository.rate(yt.videoId, LikeStatus.LIKE).isSuccess) {
                    LocalLikes.link(song, yt)
                    com.music.bitchord.data.library.LikeBook.move(song.videoId, yt)
                    LocalLikes.setLocal(song, false, share = false)
                    linked++
                    refused = 0
                } else {
                    // One song may be refused by itself (its label blocks it here): the rest go on.
                    TrackLog.d(TAG, "likes: YouTube Music didn't take the like of '${song.title}' (${yt.videoId})")
                    if (++refused >= 3) break // not signed in, or YouTube refusing them all: next time
                }
                delay(1_500)
            }
            TrackLog.d(TAG, "likes: $linked songs now liked on YouTube Music too")
        } finally {
            YouTubeCatalogue.forget()
            running = false
        }
    }
}
