package com.music.bitchord.data.webdav

import android.content.Context
import com.music.bitchord.data.BackgroundHours
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.download.Downloads
import com.music.bitchord.playback.smart.AudioCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * BitChord Audio: the phone's side of the tidy library on pCloud (the Mac app's).
 *
 * The library keeps MP3 320 or AAC/M4A 320 (or lossless). So:
 *  - [isKeepable]: MP3, AAC/M4A or lossless, by the file's name;
 *  - [upgradeNight]: a download that isn't MP3 320, AAC/M4A >= 250 kbps or lossless is replaced by the
 *    library's file of the same recording — checked by fingerprint, and the old file
 *    deleted only once the new one is in place. Quietly, at night, on Wi-Fi; each pair
 *    tried once;
 *  - [writeTodo]: the downloads the library has no good copy of yet go to
 *    `<CloudFolder>/todo-phone.json` on pCloud, for the Mac app's to-do list.
 */
object LibraryQuality {

    private const val TAG = "BitChord"
    private const val PREFS = "bitchord_library_quality"
    private const val LAST_NIGHT_DATE = "last_night_date"
    private val GOOD_EXT = setOf("mp3", "m4a", "aac", "flac", "wav", "aiff", "aif", "alac")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("LibraryQuality"))
    @Volatile private var job: Job? = null
    @Volatile private var app: Context? = null

    /** MP3, AAC/M4A or lossless, by the file's name (or its saved format). */
    fun isKeepable(name: String?, format: String? = null): Boolean {
        val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (ext.isNotEmpty() && ext.length <= 5) return ext in GOOD_EXT
        val f = format?.lowercase().orEmpty()
        return f.startsWith("mp3") || "m4a" in f || "aac" in f || "mp4a" in f || "flac" in f || "lossless" in f || "alac" in f || "wav" in f
    }

    /** A saved download's quality is already what the library wants. */
    internal fun isFinal(format: String?): Boolean {
        val f = format?.lowercase() ?: return false
        if ("flac" in f || "lossless" in f || "alac" in f || "wav" in f) return true
        val kbps = Regex("""(\d{3})\s*kbps""").find(f)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (f.startsWith("mp3")) return kbps >= 315
        if ("m4a" in f || "aac" in f || "mp4a" in f) return kbps >= 250
        return false
    }

    private fun seconds(s: Song): Int? = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    /** The library's MP3 or lossless file of [s]'s recording, if it has one. */
    private fun libraryCopy(s: Song): Song? {
        val sec = seconds(s)
        return runCatching { OwnFileMatcher.matches(s.title, s.artist, sec, s.albumName) }.getOrDefault(emptyList())
            .filter { WebDavConfig.isWebDavId(it.videoId) && isKeepable(it.videoId.substringBefore('?')) }
            // BitChord Audio: never a FLAC (or other lossless file) onto the phone: Biblioteca keeps
            // none, and the FLACs pCloud still has elsewhere are not the library's copies.
            .filter { !losslessName(it.videoId) }
            .firstOrNull { f -> val fs = seconds(f); sec == null || fs == null || kotlin.math.abs(fs - sec) <= 2 }
    }

    fun start(context: Context) {
        app = context.applicationContext
        if (job?.isActive == true) return
        job = scope.launch {
            delay(5 * 60_000L)
            while (true) {
                val today = java.time.LocalDate.now().toString()
                val prefs = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                // BitChord Audio: run at most once per night instead of repeating a full pass every 3 hours.
                if (prefs?.getString(LAST_NIGHT_DATE, null) != today) {
                    com.music.bitchord.data.NightShift.work("downloads from your library") {
                        if (AppSettings.meteredConnection.value == false && WebDavRepository.isConfigured()) {
                            runCatching { correctNight() }.onFailure { TrackLog.w(TAG, "library quality: corrections: ${it.message}") }
                            runCatching {
                                com.music.bitchord.data.sources.HeardLinks.review(com.music.bitchord.data.LikedMusicCache.likedSongs.value, LINKS_A_NIGHT) { com.music.bitchord.data.NightShift.breathe() }
                            }.onFailure { TrackLog.w(TAG, "library quality: links: ${it.message}") }
                            runCatching { upgradeNight() }.onFailure { TrackLog.w(TAG, "library quality: ${it.message}") }
                            runCatching { writeTodo() }.onFailure { TrackLog.w(TAG, "library quality: to-do not written: ${it.message}") }
                            prefs?.edit()?.putString(LAST_NIGHT_DATE, today)?.apply()
                        }
                    }
                }
                delay(3 * 60 * 60_000L)
            }
        }
    }

    /** The downloads of songs once heard with another recording's sound, heard again ([correct]). */
    private suspend fun correctNight() {
        val ctx = app ?: return
        var n = 0
        // BitChord Audio: and those taken back by their file's name, a few a night, which nothing
        // else ever listens to ('風 - Kaze' took back the Digimon ending under its name).
        val adopted = runCatching { Downloads.adoptedToHear() }.getOrDefault(emptySet())
        var heardAdopted = 0
        var tried = 0
        var adoptedWrong = 0
        var stopped = false
        val songs = Downloads.savedMetadataSongs()
        // BitChord Audio: those taken back by name first, and a line in the log every night: on the
        // 26th the pass ran for 325 minutes and no "heard tonight" line came out at all.
        for (s in songs) {
            if (s.videoId !in adopted || tried >= ADOPTED_A_NIGHT) continue
            if (!com.music.bitchord.data.NightShift.breathe() || AppSettings.meteredConnection.value != false) { stopped = true; break }
            // BitChord Audio: already confirmed by the Mac's song-links.json — no need to fetch 3 MB and decode PCM.
            val mappedId = com.music.bitchord.data.library.LibraryLinks.libraryFileFor(s.videoId, s)
            if (mappedId != null && com.music.bitchord.data.library.LibraryLinks.surelySame(s.videoId, mappedId)) {
                Downloads.heardAdopted(s.videoId)
                heardAdopted++
                continue
            }
            tried++
            val putRight = hearAdopted(ctx, s) ?: continue
            heardAdopted++
            if (putRight) { n++; adoptedWrong++ }
            delay(2_500)
        }
        if (adopted.isNotEmpty()) {
            TrackLog.d(TAG, "taken back by name: $heardAdopted heard tonight of $tried tried, $adoptedWrong were another song (their files left where they are, no longer used); " +
                "${adopted.size - heardAdopted} still to hear${if (stopped) " (the night's turn ended first)" else ""}")
        }
        if (!stopped) for (s in songs) {
            if (!AudioCheck.doubted(s.videoId) || s.videoId in adopted) continue
            if (!com.music.bitchord.data.NightShift.breathe() || AppSettings.meteredConnection.value != false) break
            if (runCatching { correct(ctx, s) }.getOrDefault(false)) n++
        }
        if (n > 0) TrackLog.d(TAG, "library quality: $n downloads that were another recording put right")
    }

    private val hearing = kotlinx.coroutines.sync.Mutex()

    /**
     * The download of [s], taken back by its file's name, heard against the song and off the list
     * of those to hear. True: it was another song, and has been put right. Null: it couldn't be
     * heard, or it is another song and nothing took its place: it stays on the list.
     */
    private suspend fun hearAdopted(ctx: Context, s: Song): Boolean? = hearing.withLock {
        if (s.videoId !in Downloads.adoptedToHear()) return null
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = Downloads.savedEntry(s.videoId)?.first ?: return null
        val times = Downloads.timesTakenBack(s.videoId)
        // Heard for what it is now, whatever was heard under this id before.
        prefs.edit().remove("heard:" + s.videoId).apply()
        val putRight = try {
            correct(ctx, s, takenBack = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "download check: '${s.title}' failed: ${e.message}")
            false
        }
        if (!putRight && prefs.getString("heard:" + s.videoId, null) == null) return null
        // Downloaded again, and another file taken back by its name: that one is still to be heard.
        if (Downloads.timesTakenBack(s.videoId) == times) Downloads.heardAdopted(s.videoId)
        if (putRight) Downloads.refuse(s.videoId, old)
        putRight
    }

    /**
     * BitChord Audio: the download [uri] as it may go to pCloud. One taken back by its file's name
     * is heard first, now rather than at night, and what took its place is given when it was
     * another song. Null: not known to be the song.
     */
    suspend fun heard(context: Context, uri: String): String? {
        if (unsure(uri)) return null
        val id = Downloads.unheard(uri) ?: return heardOnce(context.applicationContext, uri)
        if (AppSettings.meteredConnection.value != false) return null
        val s = Downloads.savedMetadataSongs().firstOrNull { it.videoId == id } ?: return null
        hearAdopted(context.applicationContext, s)
        return Downloads.savedEntry(id)?.first?.takeIf { Downloads.unheard(it) == null && !Downloads.refused(it) && !unsure(it) }
    }

    /**
     * BitChord Audio: the download [uri], which wasn't taken back by its name, as it may go to
     * pCloud. One a source found by title, artist and length (or that nobody knows where it came
     * from) is heard against the song on YouTube Music: on Wi-Fi, and once, for what was heard is
     * kept. Another song is downloaded again, from YouTube this time, and its file is left unused.
     */
    private suspend fun heardOnce(ctx: Context, uri: String): String? = hearing.withLock {
        val s = Downloads.savedMetadataSongs().firstOrNull { it.localUri == uri } ?: return uri.takeUnless(Downloads::refused)
        val origin = Downloads.originOf(s.videoId)
        if (!Downloads.refused(uri)) {
            if (!com.music.bitchord.data.LocalLikes.isYouTubeId(s.videoId) || com.music.bitchord.download.DownloadOrigin.isSure(origin, Downloads.savedEntry(s.videoId)?.second)) return uri
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getString(SURE + s.videoId, null) == uri) return uri
            if (AppSettings.meteredConnection.value != false || com.music.bitchord.data.YouTubeLimit.active()) return null
            val youTube = java.io.File(ctx.cacheDir, "library-hear-${s.videoId}.audio")
            val ber = try {
                if (!AudioCheck.fetchYouTube(s.videoId, youTube)) return null
                AudioCheck.berBetween(ctx, android.net.Uri.parse(uri), youTube) ?: run {
                    TrackLog.w(TAG, "download check: '${s.title}' couldn't be heard: ${AudioCheck.whyUnread(ctx, android.net.Uri.parse(uri), youTube)}")
                    return null
                }
            } finally {
                youTube.delete()
            }
            TrackLog.d(TAG, "download check: '${s.title}' from ${origin ?: "nobody knows where"}: bit error ${"%.2f".format(ber)} against YouTube Music's")
            if (ber <= AudioCheck.REPLACE_BELOW) {
                prefs.edit().putString(SURE + s.videoId, uri).apply()
                return uri
            }
            if (isUnsure(ber)) {
                noteUnsure(ctx, s, uri, ber)
                return null
            }
            Downloads.refuse(s.videoId, uri)
            Downloads.askOnlyYouTube(s.videoId)
        }
        // Another song: heard already, so only the right one is looked for.
        if (AppSettings.meteredConnection.value != false) return null
        TrackLog.d(TAG, "download check: '${s.title}' has another song's sound: downloaded again from YouTube, not sent to pCloud")
        if (!com.music.bitchord.download.DownloadUpgrader.again(ctx, s, keepOld = true)) return null
        Downloads.savedEntry(s.videoId)?.takeIf { !Downloads.refused(it.first) && com.music.bitchord.download.DownloadOrigin.isSure(Downloads.originOf(s.videoId), it.second) }?.first
    }

    private const val SURE = "sure:"
    private const val UNSURE = "unsure"

    /**
     * BitChord Audio: the download [uri] was heard, and is neither clearly the song nor clearly
     * another: a karaoke of it (0.19–0.32 in the library's own), or another mix or master (up to
     * 0.35). It is left as it is: not downloaded again, not sent to pCloud.
     */
    fun unsure(uri: String): Boolean =
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getStringSet(UNSURE, emptySet()).orEmpty().contains(uri)

    internal fun isUnsure(ber: Double): Boolean = ber > AudioCheck.REPLACE_BELOW && ber <= AudioCheck.OTHER_ABOVE

    private fun noteUnsure(ctx: Context, s: Song, uri: String, ber: Double) {
        if (!isUnsure(ber)) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putStringSet(UNSURE, prefs.getStringSet(UNSURE, emptySet()).orEmpty() + uri).apply()
        TrackLog.d(TAG, "download check: '${s.title}' may be another version of the song (bit error ${"%.2f".format(ber)}): left as it is, not sent to pCloud")
    }

    /**
     * BitChord Audio: the library's file of [s], whose sound is in [uri], that its length alone
     * leaves out: a release with some seconds more of silence is the same recording ('イデア' went up
     * twice beside its own file, two seconds shorter). Its names must agree, and then its sound.
     */
    suspend fun alreadyThere(context: Context, s: Song, uri: String): Song? {
        val sec = seconds(s) ?: return null
        val close = OwnFileMatcher.matches(s.title, s.artist, null)
            .filter { f -> WebDavConfig.isWebDavId(f.videoId) && seconds(f)?.let { kotlin.math.abs(it - sec) in 1..OTHER_SILENCE_SEC } == true }.take(3)
        return soundingLike(context, s.videoId, uri, close)
    }

    /**
     * BitChord Audio: the one of the library's files [ids] with the sound in [uri], whatever it is
     * called there: a title in kanji and the same in romaji are the same song. Only those as long as
     * it ([sec]) are heard, and a few of them.
     */
    suspend fun sameSound(context: Context, id: String, sec: Int?, uri: String, ids: List<String>): Song? {
        if (sec == null) return null
        val close = LibraryIndex.songs(ids).mapNotNull { f -> seconds(f)?.let { f to kotlin.math.abs(it - sec) } }
            .filter { it.second <= 1 }.sortedBy { it.second }.take(SAME_LENGTH_HEARD).map { it.first }
        return soundingLike(context, id, uri, close)
    }

    private suspend fun soundingLike(context: Context, id: String, uri: String, close: List<Song>): Song? {
        for (f in close) {
            val url = WebDavConfig.fileUrlOf(f.videoId) ?: continue
            val head = java.io.File(context.cacheDir, "library-there-$id.audio")
            try {
                head.writeBytes(WebDavClient.readHead(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, HEAD_BYTES).getOrThrow())
                val apart = AudioCheck.berBetween(context, android.net.Uri.parse(uri), head) ?: continue
                TrackLog.d(TAG, "in the library? $id and ${url.substringAfterLast('/')}: bit error ${"%.2f".format(apart)}")
                if (apart <= AudioCheck.REPLACE_BELOW) return f
            } finally {
                head.delete()
            }
        }
        return null
    }

    /** The most two releases of a recording differ in length. */
    private const val OTHER_SILENCE_SEC = 10
    private const val SAME_LENGTH_HEARD = 6

    private val correcting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** A doubted download is playing: put right as soon as another song is on, not at night. */
    fun correctAfterPlaying(context: Context, videoId: String) {
        // BitChord Audio: a download taken back by its file's name is heard the first time it plays,
        // not only on its night: '風 - Kaze' went on playing the Digimon ending all morning.
        val takenBack = runCatching { videoId in Downloads.adoptedToHear() }.getOrDefault(false)
        if ((!AudioCheck.doubted(videoId) && !takenBack) || !correcting.add(videoId)) return
        scope.launch {
            try {
                val s = Downloads.savedMetadataSongs().firstOrNull { it.videoId == videoId } ?: return@launch
                if (takenBack) {
                    val putRight = hearAdopted(context.applicationContext, s)
                    TrackLog.d(TAG, "taken back by name: '${s.title}' heard after playing — " +
                        when (putRight) { true -> "another song, put right"; false -> "the song"; null -> "not heard yet" })
                    return@launch
                }
                correct(context.applicationContext, s)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                TrackLog.w(TAG, "download check: '$videoId' failed: ${e.message}")
            } finally {
                correcting -= videoId
            }
        }
    }

    /**
     * BitChord Audio: a download can be another song altogether — made from a library file with
     * the wrong sound under the right name. Its quality is already the best, so nothing ever
     * looked at it again, not even once the library's file was corrected. Here the library's
     * file of today takes its place when the ear says all of it: the download does not sound
     * like the library's file, and the library's file does sound like the song on YouTube Music.
     * Once per version of the library's file.
     */
    private suspend fun correct(ctx: Context, s: Song, takenBack: Boolean = false): Boolean {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val (current, _) = Downloads.savedEntry(s.videoId) ?: return false
        val id = com.music.bitchord.data.library.LibraryLinks.libraryFileFor(s.videoId, s) ?: return downloadAgain(ctx, s, current, takenBack)
        val url = WebDavConfig.fileUrlOf(id) ?: return false
        if (losslessName(id)) return takenBack && downloadAgain(ctx, s, current, takenBack = true) // No FLAC onto the phone.
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val name = java.net.URLDecoder.decode(url.substringAfterLast('/').replace("+", "%2B"), "UTF-8")
        val listed = (WebDavClient.listFiles(url.substringBeforeLast('/') + "/", user, pass).getOrNull() ?: return false)
            .firstOrNull { nfc(it.displayName) == nfc(name) } ?: return takenBack && downloadAgain(ctx, s, current, takenBack = true)
        val done = "heard:" + s.videoId
        val version = "$current|${listed.size}|${listed.modified}"
        if (prefs.getString(done, null) == version) return false
        val work = java.io.File(ctx.cacheDir, "library-correct/${s.videoId}").apply { mkdirs() }
        try {
            val head = java.io.File(work, "head.audio")
            head.writeBytes(WebDavClient.readHead(url, user, pass, HEAD_BYTES).getOrNull() ?: return false)
            val apart = AudioCheck.berBetween(ctx, android.net.Uri.parse(current), head) ?: return false
            if (apart <= AudioCheck.OTHER_ABOVE) {
                // The download is the library's file, right or wrong: nothing better to put there.
                if (takenBack) noteUnsure(ctx, s, current, apart)
                prefs.edit().putString(done, version).apply()
                return false
            }
            if (com.music.bitchord.data.YouTubeLimit.active()) return false
            val youTube = java.io.File(work, "yt.audio")
            if (!AudioCheck.fetchYouTube(s.videoId, youTube)) return false
            val toSong = AudioCheck.berBetween(head, youTube) ?: return false
            if (toSong >= AudioCheck.SAME_BELOW) {
                // The library's file says nothing of this one: heard against the song itself.
                if (takenBack) return downloadAgain(ctx, s, current, takenBack = true)
                prefs.edit().putString(done, version).apply()
                TrackLog.d(TAG, "download check: '${s.title}' — the library's file isn't the song either (bit error ${"%.2f".format(toSong)}); kept")
                return false
            }
            val whole = java.io.File(work, name.replace(Regex("""[\\/:*?"<>|]"""), " "))
            val got = WebDavClient.download(url, user, pass, whole).getOrNull() ?: return false
            if (got != listed.size) return false
            val kbps = bitrateOf(whole)
            val ext = whole.extension.lowercase()
            val format = if (ext in GOOD_EXT && ext != "mp3") "${ext.uppercase()} · lossless (your library)" else "${ext.uppercase()} · ${kbps ?: "?"} kbps (your library)"
            // Never under the music.
            while (com.music.bitchord.download.DownloadUpgrader.playing == s.videoId) delay(5_000)
            if (Downloads.savedEntry(s.videoId)?.first != current) return false
            if (!Downloads.replaceWith(ctx, s.videoId, whole, format, keepOld = true)) return false
            com.music.bitchord.download.DownloadUpgrader.refreshQueued?.let { refresh ->
                kotlinx.coroutines.withContext(Dispatchers.Main) { runCatching { refresh(s.videoId) } }
            }
            TrackLog.d(TAG, "download put right: '${s.title}' was another recording (bit error ${"%.2f".format(apart)}); now the library's $name (${"%.2f".format(toSong)} from YouTube Music's)")
            return true
        } finally {
            work.deleteRecursively()
        }
    }

    /**
     * BitChord Audio: a doubted download of a song the library has no file of (its file was another
     * song, and is no longer linked): when it doesn't sound like the song on YouTube Music, the
     * song is downloaded again, and the old file goes once the new one is saved. Heard once a song.
     */
    private suspend fun downloadAgain(ctx: Context, s: Song, current: String, takenBack: Boolean = false): Boolean {
        if (!com.music.bitchord.data.LocalLikes.isYouTubeId(s.videoId) || com.music.bitchord.data.YouTubeLimit.active()) return false
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val done = "heard:" + s.videoId
        // BitChord Audio: heard once a song, not once a file — the file downloaded again is what the
        // sources give for the song, and hearing that one too only downloaded it again (4 songs,
        // twice a night, on 24 Dec).
        if (prefs.getString(done, null).let { it != null && (!takenBack || it == current) }) return false
        val youTube = java.io.File(ctx.cacheDir, "library-correct-${s.videoId}.audio")
        try {
            if (!AudioCheck.fetchYouTube(s.videoId, youTube)) return false
            val apart = AudioCheck.berBetween(ctx, android.net.Uri.parse(current), youTube) ?: return false
            prefs.edit().putString(done, current).apply()
            if (apart <= AudioCheck.OTHER_ABOVE) {
                if (takenBack) noteUnsure(ctx, s, current, apart)
                return false
            }
            TrackLog.d(TAG, "download check: '${s.title}' is another recording (bit error ${"%.2f".format(apart)}) and the library has none: downloaded again")
            // BitChord Audio: the old file is never deleted here, and the new one is heard too: on the
            // 26th 'El Ultimo Vals (Directo Primera Fila)' and 'Wish (Live)', live takes, came back as
            // the studio songs the sources map them to, and the live files were gone.
            // From YouTube this time: the source gave the same wrong sound again ("zodiacal sign", 31 Dec).
            Downloads.askOnlyYouTube(s.videoId)
            val again = com.music.bitchord.download.DownloadUpgrader.again(ctx, s, keepOld = true)
            if (!again) {
                // Still the wrong song: not one that has been heard and is right.
                if (takenBack) prefs.edit().remove(done).apply()
                return false
            }
            val made = Downloads.savedEntry(s.videoId)?.first ?: return true
            val now = AudioCheck.berBetween(ctx, android.net.Uri.parse(made), youTube)
            if (now != null && now > AudioCheck.OTHER_ABOVE) {
                // No nearer the song than the old one: the old one stays the download; the new file
                // is left beside it, unused.
                Downloads.relocate(made, current)
                prefs.edit().putString(done, current).apply()
                TrackLog.d(TAG, "download check: '${s.title}' downloaded again is no nearer the song (bit error ${"%.2f".format(now)}); the old download stays")
                return false
            }
            return true
        } finally {
            youTube.delete()
        }
    }

    /** BitChord Audio: downloads taken back by name heard in one night, at most. */
    private const val ADOPTED_A_NIGHT = 20
    /** Links made by name heard in one turn, at most (some 15 s each, the pauses included). */
    private const val LINKS_A_NIGHT = 20

    private fun losslessName(id: String): Boolean =
        java.net.URLDecoder.decode(id.substringBefore('?').replace("+", "%2B"), "UTF-8").substringAfterLast('.').lowercase() in setOf("flac", "wav", "aiff", "aif", "alac")

    /** ~75 s of a 320 kbps file (AudioCheck only analyzes the first 75 s). */
    private const val HEAD_BYTES = 3 shl 20
    private fun nfc(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC)

    /**
     * Downloads replaced by the library's better file of the same recording, safely:
     *  1. the library's file is downloaded beside the current download (nothing touched yet);
     *  2. it must really be better — lossless, or an MP3 of 315 kbps or more;
     *  3. both are fingerprinted, as the link check does: only a bit error under 0.33
     *     (the same recording) goes on;
     *  4. the new file is put in place and recorded, and only then is the old one deleted.
     * Any step that fails leaves the current download exactly as it was. A song playing
     * right now waits for the next round.
     */
    private suspend fun upgradeNight() {
        val ctx = app ?: return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val work = java.io.File(ctx.cacheDir, "library-upgrade").apply { mkdirs() }
        var n = 0
        for (s in Downloads.savedMetadataSongs()) {
            if (!com.music.bitchord.data.NightShift.breathe() || AppSettings.meteredConnection.value != false) break
            if (WebDavConfig.isWebDavId(s.videoId)) continue
            val (current, format) = Downloads.savedEntry(s.videoId) ?: continue
            if (isFinal(format)) continue
            val copy = libraryCopy(s) ?: continue
            val tried = "tried:" + s.videoId + "|" + copy.videoId
            if (prefs.getBoolean(tried, false)) continue
            // Not while it plays.
            if (com.music.bitchord.data.lyrics.CurrentLyrics.lines.value?.first == s.videoId) continue
            val url = WebDavConfig.fileUrlOf(copy.videoId) ?: continue
            val ext = java.net.URLDecoder.decode(url.substringAfterLast('/'), "UTF-8").substringAfterLast('.', "mp3").lowercase()
            val name = java.net.URLDecoder.decode(url.substringAfterLast('/'), "UTF-8").replace(Regex("""[\\/:*?"<>|]"""), " ")
            val tmp = java.io.File(work, name.ifBlank { "copy.$ext" })
            try {
                // 1. Fetched beside the current one.
                if (WebDavClient.download(url, user, pass, tmp).isFailure || tmp.length() <= 0) continue
                // 2. Really better.
                val kbps = bitrateOf(tmp)
                val lossless = ext in setOf("flac", "wav", "aiff", "aif", "alac")
                val goodLossy = (ext == "mp3" && (kbps ?: 0) >= 315) || ((ext == "m4a" || ext == "aac") && (kbps ?: 0) >= 250)
                if (!lossless && !goodLossy) {
                    prefs.edit().putBoolean(tried, true).apply()
                    TrackLog.d(TAG, "download upgrade: '${s.title}' — the library's file is ${ext.uppercase()} ${kbps ?: "?"} kbps, not better; kept")
                    continue
                }
                // 3. The same recording, by ear.
                val ber = com.music.bitchord.playback.smart.AudioCheck.berBetween(ctx, android.net.Uri.parse(current), tmp)
                if (ber == null || ber > com.music.bitchord.playback.smart.AudioCheck.REPLACE_BELOW) {
                    prefs.edit().putBoolean(tried, true).apply()
                    TrackLog.d(TAG, "download upgrade: '${s.title}' — fingerprint ${ber?.let { "%.2f".format(it) } ?: ("unreadable: " + AudioCheck.whyUnread(ctx, android.net.Uri.parse(current), tmp))}, under 80 % alike, not provably the same recording; kept")
                    continue
                }
                // 4. In place first, the old one deleted after.
                val newFormat = if (lossless) "${ext.uppercase()} · lossless (your library)" else "${ext.uppercase()} · ${kbps} kbps (your library)"
                if (Downloads.replaceWith(ctx, s.videoId, tmp, newFormat)) {
                    prefs.edit().putBoolean(tried, true).apply()
                    n++
                    TrackLog.d(TAG, "download upgraded: '${s.title}' ${format ?: "?"} → $newFormat (fingerprint ${"%.2f".format(ber)})")
                }
            } finally {
                tmp.delete()
            }
            delay(2_000)
        }
        if (n > 0) TrackLog.d(TAG, "library quality: $n downloads replaced by your library's copies")
    }

    /** The file's bitrate in kbps, from its header (or its size and length). */
    private fun bitrateOf(f: java.io.File): Int? = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(f.path)
            r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.let { it / 1000 }
                ?: r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
                    ?.let { ms -> (f.length() * 8 / ms).toInt() }
        } finally {
            r.release()
        }
    }.getOrNull()

    /** What the phone has that the library still lacks in good quality → the Mac app's to-do. */
    private suspend fun writeTodo() {
        val items = JSONArray()
        for (s in Downloads.savedMetadataSongs()) {
            if (WebDavConfig.isWebDavId(s.videoId)) continue
            val format = Downloads.savedEntry(s.videoId)?.second
            if (isFinal(format) || libraryCopy(s) != null || com.music.bitchord.data.library.LibraryLinks.libraryFileFor(s.videoId, s) != null) continue
            items.put(
                JSONObject()
                    .put("title", s.title).put("artist", s.artist).put("album", s.albumName ?: "")
                    .put("duration", s.durationText ?: "").put("format", format ?: "").put("id", s.videoId),
            )
        }
        val base = CloudFolder.base() ?: return
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        WebDavClient.ensureCollection(base, user, pass)
        val body = JSONObject().put("savedAt", System.currentTimeMillis()).put("songs", items).toString().toByteArray()
        WebDavClient.putFile("${base}todo-phone.json", body.inputStream(), body.size.toLong(), "application/json", user, pass, overwrite = true)
            .onSuccess { TrackLog.d(TAG, "library quality: ${items.length()} songs on the phone's to-do for the library") }
    }
}
