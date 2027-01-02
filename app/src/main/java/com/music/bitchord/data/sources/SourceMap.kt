package com.music.bitchord.data.sources

import android.content.Context
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.library.CloudDocs
import com.music.bitchord.data.text.NameText
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: where each Liked Music song plays from, worked out once and
 * kept — on the phone and in pCloud (`<CloudFolder>/source_map.json`), so a
 * new install, a reinstall or another phone starts with it.
 *
 * For each YouTube song: your best matching file (by [OwnFileMatcher]) with
 * its quality, or that there is none. Playback reads the entry instead of
 * matching again; only songs not in the map yet — new likes — are matched,
 * and songs with no file are looked at again only when the library itself
 * has changed (files added or removed). An entry whose file is gone is
 * dropped and matched again.
 */
object SourceMap {

    private const val TAG = "BitChord"
    private const val FILE = "source_map.json"
    private const val DOC = "source-map"

    /**
     * [file] null: no file of yours is this song (as of library [gen]).
     * [saavn]: JioSaavn's copy (a track key, its 320 kbps tier), once
     * [saavnChecked]; null after a check means JioSaavn hasn't it.
     */
    data class Entry(
        val file: String?,
        val kbps: Int,
        val lossless: Boolean,
        val gen: Int,
        val saavn: String? = null,
        val saavnChecked: Boolean = false,
        /** Which JioSaavn matching found (or missed) [saavn]: a miss is looked at again when it improves. */
        val saavnVersion: Int = 0,
    )

    /** Bumped when JioSaavn matching improves: songs it missed are looked up again. */
    private const val SAAVN_VERSION = 4

    /** JioSaavn's tier for every row it returns: 320 kbps AAC. */
    const val SAAVN_KBPS = 320

    /** The raw entry, JioSaavn part included, without the library checks. */
    // BitChord Audio: a file link made by an older matcher is not trusted (it may be another
    // recording — a live take for the studio cut): only JioSaavn's part is kept until re-matched.
    fun entry(videoId: String): Entry? = libraryEntry(videoId)
        ?: entries[videoId]?.let { e ->
            if (e.gen % 100 != MATCHER_VERSION || (e.file != null && NotSame.blocked(videoId, e.file))) e.copy(file = null) else e
        }

    /**
     * BitChord Audio: the song's file in the Mac's clean library (Biblioteca), from the song
     * links ([com.music.bitchord.data.library.LibraryLinks]) — before any match of the old
     * library: the same recording, by its reference, whatever its file is called now.
     * What JioSaavn said is kept.
     */
    private fun libraryEntry(videoId: String, song: Song? = null): Entry? {
        val links = com.music.bitchord.data.library.LibraryLinks
        val file = links.libraryFileFor(videoId, song)?.takeIf { it != videoId && !NotSame.blocked(videoId, it) } ?: return null
        val kbps = links.recFor(videoId)?.kbps ?: 0
        val e = entries[videoId]
        return Entry(
            file = file,
            kbps = kbps,
            lossless = false,
            gen = MATCHER_VERSION,
            saavn = e?.saavn,
            saavnChecked = e?.saavnChecked ?: false,
            saavnVersion = e?.saavnVersion ?: 0,
        )
    }

    /** BitChord Audio: the YouTube ids matched to your file [fileId] (cheap; no library matching). */
    fun idsForFile(fileId: String): List<String> =
        (entries.filterValues { it.file == fileId && it.gen % 100 == MATCHER_VERSION }.keys +
            com.music.bitchord.data.library.LibraryLinks.youTubeIdsOf(fileId))
            .filterNot { NotSame.blocked(fileId, it) }
            .distinct()

    @Volatile private var audited = false

    /**
     * BitChord Audio: once a run — every link between a liked song and a file of yours made
     * by the older, looser matcher, weighed again by the same-recording rule; the ones that
     * were two recordings (a live take for the studio cut, one concert for another, lengths
     * apart) are logged and dropped, the rest re-matched as songs play.
     */
    fun audit(liked: List<Song>) {
        if (audited || liked.isEmpty()) return
        if (WebDavRepository.count() == 0) return
        audited = true
        // BitChord Audio: each linked file read on its own, not the whole library at once.
        val byId = liked.associateBy { it.videoId }
        var kept = 0
        val wrong = ArrayList<String>()
        for ((id, e) in entries.entries.toList()) {
            val fileId = e.file ?: continue
            val song = byId[id] ?: continue
            val file = WebDavRepository.song(fileId) ?: continue
            // A music video runs longer than the song (intro, outro): its length isn't the test.
            val video = runCatching { com.music.bitchord.data.SongVersions.looksLikeVideo(song) }.getOrDefault(false)
            val ok = OwnFileMatcher.sameRecording(
                song.title, song.albumName, seconds(song.durationText),
                file.title, file.albumName, seconds(file.durationText),
                lengthsChecked = video,
                artist = file.artist.ifBlank { song.artist },
            )
            if (ok) {
                kept++
                if (e.gen % 100 != MATCHER_VERSION) entries[id] = e.copy(gen = gen())
            } else {
                wrong += "'${song.title}' (${song.albumName ?: "?"}, ${song.durationText ?: "?"}) ≠ '${file.title}' (${file.albumName ?: "?"}, ${file.durationText ?: "?"})"
                entries[id] = e.copy(file = null, gen = -1)
            }
        }
        counterparts.clear()
        noCounterpart.clear()
        TrackLog.d(TAG, "library audit: ${wrong.size} links were other recordings, $kept are the same song")
        wrong.take(200).forEach { TrackLog.d(TAG, "library audit: unlinked $it") }
        if (wrong.isNotEmpty()) save()
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    /** BitChord Audio: the liked track ↔ your file links the current matcher made. */
    fun fileLinks(): Map<String, String> =
        entries.filterValues { it.file != null && it.gen % 100 == MATCHER_VERSION }.mapValues { it.value.file!! }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("SourceMap"))
    private var job: Job? = null

    @Volatile
    private var local: File? = null

    fun init(context: Context) {
        local = File(context.filesDir, FILE)
        scope.launch {
            val loaded = runCatching { local?.takeIf { it.isFile }?.readText() }.getOrNull()
            if (loaded != null) read(loaded)
            // Nothing here yet: the copy on the sync server, or in pCloud, from another install.
            if (entries.isEmpty() && CloudDocs.ready()) CloudDocs.blob(DOC)?.let {
                read(it)
                TrackLog.d(TAG, "source map: ${entries.size} songs from the sync server")
            }
            if (entries.isEmpty()) com.music.bitchord.data.webdav.CloudFolder.ready()
            if (entries.isEmpty()) remoteUrl()?.let { url ->
                WebDavClient.readText(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, 16 * 1024 * 1024)
                    .getOrNull()?.let {
                        read(it)
                        TrackLog.d(TAG, "source map: ${entries.size} songs from pCloud")
                    }
            }
        }
    }

    /** The library's generation: changes when files are added or removed. */
    private fun gen(): Int = WebDavRepository.count() * 100 + MATCHER_VERSION

    /** Bumped when matching improves: songs with no file then get another look. */
    // 8: the same-recording rule (live/acoustic/… both ways, the same live, 2 s) — everything re-matched.
    private const val MATCHER_VERSION = 8

    /** The entry for [videoId], if it still holds for the library as it is. */
    fun lookup(videoId: String, song: Song? = null): Entry? {
        libraryEntry(videoId, song)?.let { return it }
        val e = entries[videoId] ?: return null
        // Matched by an older matcher: matched again (keeping what JioSaavn said).
        if (e.gen % 100 != MATCHER_VERSION) return null
        if (e.file == null) return e.takeIf { it.gen == gen() }
        if (NotSame.blocked(videoId, e.file)) return null
        // A file that has gone is matched again.
        return e.takeIf { WebDavRepository.has(e.file) }
            ?: run { entries.remove(videoId); null }
    }


    private val counterparts = ConcurrentHashMap<String, String>()
    private val noCounterpart: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What [noCounterpart] was worked out against. */
    private class NoneAsOf(val liked: List<Song>, val links: Int, val notSame: Int)
    @Volatile private var noneAsOf: NoneAsOf? = null

    @Volatile
    private var likedIndex: Pair<List<Song>, Map<String, List<Song>>>? = null

    /**
     * The Liked Music song a file of yours is, so playing the file — from
     * search, a folder, anywhere — shows the song's heart. First the song the
     * map plays this file for; else the liked song with the same title (in
     * any spelling — romaji or Japanese) and artist, within 2 seconds. Only the
     * same recording: a live take, a tribute or covers album, a remix or an
     * acoustic version is a song of its own, with its own heart.
     */
    fun likedSongFor(file: Song): Song? {
        // BitChord Audio: "not liked" holds only while your likes and the links stay as they are:
        // kept for the whole run, a song liked later (or looked at while the list was loading)
        // went on showing an empty star on its other copies.
        val liked = LikedMusicCache.likedSongs.value
        val asOf = NoneAsOf(liked, com.music.bitchord.data.library.LibraryLinks.version.value, NotSame.version.value)
        noneAsOf.let { if (it == null || it.liked !== asOf.liked || it.links != asOf.links || it.notSame != asOf.notSame) { noCounterpart.clear(); noneAsOf = asOf } }
        if (file.videoId in noCounterpart) return null
        return likedSongFor(file, strict = true).also { if (it == null && liked.isNotEmpty()) noCounterpart += file.videoId }
    }

    /**
     * For a copy playing in a Liked Music queue: it is there because a liked
     * song is — so the liked song with its title (any spelling) and artist,
     * whatever its length or release.
     */
    fun likedSongInQueue(file: Song): Song? = likedSongFor(file, strict = true) ?: likedSongFor(file, strict = false)

    private fun likedSongFor(asked: Song, strict: Boolean): Song? {
        // BitChord Audio: a file weighed by its own album and length, not those of the list it is in.
        val file = RecordingIdentity.of(asked).copy(title = asked.title, artist = asked.artist)
        val liked = LikedMusicCache.load(LikedMusicCache.lastProfile)?.songs.orEmpty()
        if (liked.isEmpty()) return null
        // BitChord Audio: the song links say which recording this is, and which liked song.
        com.music.bitchord.data.library.LibraryLinks.youTubeIdsOf(file.videoId).firstNotNullOfOrNull { id ->
            liked.firstOrNull { it.videoId == id }?.takeIf { it.videoId != file.videoId && !NotSame.blocked(file.videoId, it.videoId) }
        }?.let { return it }
        counterparts[file.videoId]?.takeUnless { NotSame.blocked(file.videoId, it) }
            ?.let { id -> liked.firstOrNull { it.videoId == id }?.let { return it } }
        val mapped = entries.entries.firstOrNull { it.value.file == file.videoId && !NotSame.blocked(file.videoId, it.key) }?.key
        val byMap = mapped?.let { id -> liked.firstOrNull { it.videoId == id } }
            ?.takeIf { s ->
                OwnFileMatcher.sameRecording(
                    s.title, s.albumName, seconds(s.durationText),
                    file.title, file.albumName, seconds(file.durationText),
                    artist = file.artist.ifBlank { s.artist },
                )
            }
        val found = byMap ?: run {
            val index = likedIndex?.takeIf { it.first === liked }?.second ?: buildIndex(liked)
            val keys = OwnFileMatcher.titleKeys(file.title) + runCatching { OwnFileMatcher.soundKeys(file.title) }.getOrDefault(emptySet())
            val seconds = seconds(file.durationText)
            keys.flatMap { index[it].orEmpty() }.distinct()
                .filter { !NotSame.blocked(file.videoId, it.videoId) }
                .filter { OwnFileMatcher.sameArtist(file.artist, it.artist) || ArtistLinks.linked(it.artist, file.artist) }
                // BitChord Audio: the same recording, both ways (see OwnFileMatcher.sameRecording).
                // In a Liked Music queue the length may differ (another upload), never the kind.
                .filter { s ->
                    if (strict) {
                        OwnFileMatcher.sameRecording(
                            s.title, s.albumName, seconds(s.durationText),
                            file.title, file.albumName, seconds,
                            artist = file.artist.ifBlank { s.artist },
                        )
                    } else {
                        // Another upload may differ in length; more than this and it is another take.
                        val its = seconds(s.durationText).takeUnless { s.isVideo || com.music.bitchord.data.SongVersions.looksLikeVideo(s) }
                        (its == null || seconds == null || kotlin.math.abs(its - seconds) <= HeardLinks.MAX_APART_SEC) &&
                            OwnFileMatcher.kindsOf(s.title, s.albumName) == OwnFileMatcher.kindsOf(file.title, file.albumName) &&
                            !AlbumVersionContext.areIncompatibleAlbums(file.artist.ifBlank { s.artist }, s.albumName, file.albumName)
                    }
                }
                .minByOrNull { s -> kotlin.math.abs((seconds(s.durationText) ?: 0) - (seconds ?: 0)) }
        }
        // Only a strict match is kept: one found for a Liked Music queue (whatever its length) is no
        // answer for an album page.
        if (found != null && strict) counterparts[file.videoId] = found.videoId
        return found
    }

    private fun buildIndex(liked: List<Song>): Map<String, List<Song>> {
        val map = HashMap<String, MutableList<Song>>()
        liked.forEach { s ->
            val keys = OwnFileMatcher.titleKeys(s.title) + runCatching { OwnFileMatcher.soundKeys(s.title) }.getOrDefault(emptySet())
            keys.forEach { map.getOrPut(it) { ArrayList() }.add(s) }
        }
        likedIndex = liked to map
        return map
    }

    private fun seconds(text: String?): Int? = text?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
        ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }

    fun fileSong(id: String): Song? = WebDavRepository.song(id)
        // BitChord Audio: a file of the Mac's library (not listed on the phone), from the song links.
        ?: com.music.bitchord.data.library.LibraryLinks.songFor(id)?.takeIf { it.videoId == id }

    /** BitChord Audio: JioSaavn's copy found for [videoId] is another song. */
    fun forgetSaavn(videoId: String) {
        val old = entries[videoId] ?: return
        entries[videoId] = old.copy(saavn = null, saavnChecked = true, saavnVersion = SAAVN_VERSION)
        save()
    }

    fun saavnKeyOf(videoId: String): String? = entries[videoId]?.saavn

    /** BitChord Audio: what [videoId] was matched to is wrong — matched again next time. */
    fun forget(videoId: String) {
        counterparts.remove(videoId)
        counterparts.entries.removeIf { it.value == videoId }
        noCounterpart.remove(videoId)
        var changed = entries.remove(videoId) != null
        for ((k, e) in entries.entries.toList()) {
            if (e.file == videoId) {
                entries.remove(k)
                changed = true
            }
        }
        if (changed) save()
    }

    fun record(videoId: String, file: Song?) {
        if (!WebDavConfig.isConfigured(AppSettings.webdavUrl.value)) return
        // BitChord Audio: a file heard to be another recording is never this song.
        val heard = file?.takeIf { !com.music.bitchord.playback.smart.AudioCheck.rejected(videoId, it.videoId) }
        val rank = heard?.let { OwnFileMatcher.qualityRank(it) } ?: 0
        val old = entries[videoId]
        entries[videoId] = Entry(
            heard?.videoId, if (rank >= 9_000) 0 else rank, rank >= 9_000, gen(),
            saavn = old?.saavn, saavnChecked = old?.saavnChecked == true,
        )
    }

    /**
     * Matches the Liked Music songs not in the map yet, in the background,
     * then saves the map here and in pCloud. Called when the library has
     * loaded; quick when there is nothing new.
     */
    fun fill() {
        if (job?.isActive == true) return
        job = scope.launch {
            com.music.bitchord.data.NightShift.work("source map") {
            val songs = LikedMusicCache.load(LikedMusicCache.lastProfile)?.songs.orEmpty()
            if (songs.isEmpty()) return@work
            // No pCloud library (yet): JioSaavn's copies are still worth knowing.
            if (WebDavRepository.count() == 0) {
                fillSaavn(songs)
                return@work
            }
            val todo = songs.filter { lookup(it.videoId) == null }
            if (todo.isEmpty()) {
                fillSaavn(songs)
                return@work
            }
            // Japanese titles are matched by reading; wait for the dictionary.
            JapaneseReading.prepare()
            TrackLog.d(TAG, "source map: matching ${todo.size} of ${songs.size} liked songs")
            todo.forEachIndexed { i, s ->
                if (!com.music.bitchord.data.NightShift.breathe()) {
                    save()
                    return@work
                }
                val sec = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
                    ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }
                val best = runCatching { OwnFileMatcher.matches(s.title, s.artist, sec, s.albumName).firstOrNull() }.getOrNull()
                record(s.videoId, best)
                if (i % 10 == 9) kotlinx.coroutines.yield()
                if (i % 250 == 249) save()
            }
            save()
            upload()
            TrackLog.d(TAG, "source map: ${entries.count { it.value.file != null }} of ${entries.size} songs have a file of yours")
            fillSaavn(songs)
            }
        }
    }

    /**
     * JioSaavn's copy of each liked song, looked up once: on Wi-Fi, a song
     * every half second or so, saved as it goes and synced to pCloud at the
     * end. Strict, because JioSaavn files different recordings under one
     * name: the same title (any of its names), the artist, and the length to
     * 3 seconds.
     */
    private suspend fun fillSaavn(songs: List<Song>) {
        if (!saavnUsable()) return
        val saavnConfig = SourceRegistry.configs.value.firstOrNull { it.kind == SourceKind.JIOSAAVN } ?: return
        val saavn = SourceRegistry.instance(saavnConfig.id) ?: return
        val todo = songs.filter { s ->
            val e = entries[s.videoId]
            e?.saavnChecked != true || (e.saavn == null && e.saavnVersion < SAAVN_VERSION)
        }
        if (todo.isEmpty()) return
        TrackLog.d(TAG, "source map: looking up ${todo.size} liked songs on JioSaavn")
        var found = 0
        todo.forEachIndexed { i, s ->
            if (AppSettings.meteredConnection.value != false || !com.music.bitchord.data.NightShift.breathe()) {
                save(); upload(); return
            }
            val hit = saavnCopyOf(s, saavn) ?: run {
                if (lastLookupFailed) return@forEachIndexed
                null
            }
            if (hit != null) found++
            val old = entries[s.videoId] ?: Entry(null, 0, false, gen())
            entries[s.videoId] = old.copy(saavn = hit?.videoId, saavnChecked = true, saavnVersion = SAAVN_VERSION)
            if (i % 100 == 99) save()
            kotlinx.coroutines.delay(400)
        }
        save()
        TrackLog.d(TAG, "source map: JioSaavn has $found of ${todo.size} liked songs checked")
        found += albumPass(songs, saavnConfig.id)
        save()
        upload()
    }

    /** Set when the last [saavnCopyOf] couldn't ask JioSaavn at all (offline, an error). */
    @Volatile
    private var lastLookupFailed = false

    /**
     * JioSaavn's copy of [s], strictly matched (title in any of its names,
     * artist, length to 3 seconds), asked by its romaji and then its Japanese
     * names; null when JioSaavn hasn't it.
     */
    private suspend fun saavnCopyOf(s: Song, saavn: MusicSource): Song? {
        lastLookupFailed = false
        val sec = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
            ?.fold(0) { acc, p -> acc * 60 + p }?.takeIf { it > 0 }
        val target = TrackMatcher.Target(title = s.title, artist = s.artist, album = s.albumName, durationSec = sec)
        val query = TrackMatcher.queries(target).firstOrNull() ?: "${s.title} ${s.artist}"
        val rows = runCatching { saavn.search(query, limit = 8) }.getOrNull() ?: run { lastLookupFailed = true; return null }
        val keys = OwnFileMatcher.titleKeys(s.title) + runCatching { OwnFileMatcher.soundKeys(s.title) }.getOrDefault(emptySet())
        fun same(row: Song, japaneseArtists: List<String>): Boolean {
            val rowSec = row.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }
                ?.fold(0) { acc, p -> acc * 60 + p }
            val rowKeys = OwnFileMatcher.titleKeys(row.title) + runCatching { OwnFileMatcher.soundKeys(row.title) }.getOrDefault(emptySet())
            return !NotSame.blocked(s.videoId, row.videoId) && sec != null && rowSec != null && kotlin.math.abs(sec - rowSec) <= 3 &&
                (OwnFileMatcher.sameArtist(s.artist, row.artist) || ArtistLinks.linked(s.artist, row.artist) ||
                    japaneseArtists.any { OwnFileMatcher.sameArtist(it, row.artist) }) &&
                rowKeys.any { it in keys }
        }
        var hit = (TrackMatcher.ranked(rows, target) + rows).firstOrNull { same(it, emptyList()) }
        // Not found by its romaji: asked again by its Japanese names (see JapaneseNames).
        if (hit == null && (JapaneseNames.mayHaveJapanese(s.title) || !JapaneseReading.isJapanese(s.artist))) {
            val names = runCatching { JapaneseNames.of(s) }.getOrDefault(JapaneseNames.Names.NONE)
            if (!names.isEmpty) {
                for (q in names.queries(s.artist).take(2)) {
                    val more = runCatching { saavn.search(q, limit = 12) }.getOrNull().orEmpty()
                    hit = more.firstOrNull { same(it, names.artists) }
                    if (hit != null) {
                        JapaneseNames.learn(s.title, s.artist, hit.title.takeIf(JapaneseReading::isJapanese), hit.artist.takeIf(JapaneseReading::isJapanese))
                        if (!OwnFileMatcher.sameArtist(s.artist, hit.artist)) ArtistLinks.learn(s.artist, hit.artist)
                        TrackLog.d(TAG, "source map: JioSaavn has '${s.title}' as '${hit.title}' ('$q')")
                        break
                    }
                    kotlinx.coroutines.delay(300)
                }
            }
        }
        return hit
    }

    private val ensuring = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Unit>>()
    private val saavnMeta = ConcurrentHashMap<String, Pair<String?, String?>>()
    private const val MAX_SAAVN_META = 2_000

    /**
     * Makes sure the map knows whether JioSaavn has [song] — asked now when it
     * hasn't been yet — so your file is never chosen over a better JioSaavn
     * copy just because the background lookup hadn't reached the song.
     */
    suspend fun ensureSaavn(song: Song) {
        val e = entries[song.videoId]
        if (e != null && e.saavnChecked && (e.saavn != null || e.saavnVersion >= SAAVN_VERSION)) return
        if (!saavnUsable()) return
        val config = SourceRegistry.configs.value.firstOrNull { it.kind == SourceKind.JIOSAAVN } ?: return
        val saavn = SourceRegistry.instance(config.id) ?: return
        val job = ensuring.getOrPut(song.videoId) {
            scope.async {
                try {
                    val hit = saavnCopyOf(song, saavn)
                    if (!lastLookupFailed) {
                        if (hit != null) {
                            if (saavnMeta.size >= MAX_SAAVN_META) saavnMeta.clear()
                            saavnMeta[hit.videoId] = hit.albumName to hit.durationText
                        }
                        val old = entries[song.videoId] ?: Entry(null, 0, false, gen())
                        entries[song.videoId] = old.copy(saavn = hit?.videoId, saavnChecked = true, saavnVersion = SAAVN_VERSION)
                        save()
                    }
                } finally {
                    ensuring.remove(song.videoId)
                }
            }
        }
        kotlinx.coroutines.withTimeoutOrNull(3_500) { job.await() }
    }

    /**
     * Whether JioSaavn's strictly matched copies may play: JioSaavn set up,
     * and on for playback or allowed for downloads (where the same strict
     * match is trusted).
     */
    fun saavnUsable(): Boolean {
        if (SourceRegistry.configs.value.none { it.kind == SourceKind.JIOSAAVN }) return false
        return AppSettings.jioSaavnDownloadsOn || SourceRegistry.activeForPlayback().any { it.kind == SourceKind.JIOSAAVN }
    }

    /**
     * Whether a JioSaavn copy can actually play: JioSaavn switched on for
     * playback (a queued JioSaavn row is refused while it is off).
     */
    fun saavnPlayable(): Boolean = SourceRegistry.activeForPlayback().any { it.kind == SourceKind.JIOSAAVN }

    /** For the source picker: what the map knows about JioSaavn and [videoId], in a few words. */
    fun saavnStatus(videoId: String): String = when {
        SourceRegistry.configs.value.none { it.kind == SourceKind.JIOSAAVN } -> "not set up"
        !saavnPlayable() -> "off for playback (Settings → Sources) — its copies can't play automatically"
        else -> when (val e = entries[videoId]) {
            null -> "not looked up yet"
            else -> when {
                e.saavn != null -> "has this song (320 kbps)"
                !e.saavnChecked -> "not looked up yet"
                else -> "not found by name, artist and length"
            }
        }
    }

    /**
     * JioSaavn's copy of YouTube song [song] as a song to queue, when the map
     * has (or, asked now, finds) one; null when JioSaavn hasn't it.
     */
    suspend fun saavnSongFor(song: Song): Song? {
        if (!saavnPlayable()) return null
        ensureSaavn(song)
        val key = entries[song.videoId]?.saavn ?: return null
        if (!saavnMayPlay(song.videoId, song.title, key)) return null
        val meta = saavnMeta[key]
        return song.copy(
            videoId = key,
            albumName = song.albumName ?: meta?.first,
            durationText = song.durationText ?: meta?.second,
            sourceQuality = "MP3 $SAAVN_KBPS kbps",
            localUri = null,
            isVideo = false,
        )
    }

    /** Whether JioSaavn's [key], found by name, artist and length, was heard to be [videoId]; if not known, it is heard for next time. */
    fun saavnMayPlay(videoId: String, title: String, key: String): Boolean {
        val copy = Song(videoId = key, title = title, artist = "", thumbnailUrl = null)
        val answer = HeardLinks.answer(videoId, null, null, copy)
        if (answer == HeardLinks.Answer.ASK) HeardLinks.ask(videoId, title, key)
        return answer == HeardLinks.Answer.YES
    }

    /** What was playing turned out to be JioSaavn's copy of [videoId] (track key [saavnKey]). */
    fun recordSaavn(videoId: String, saavnKey: String) {
        if (NotSame.blocked(videoId, saavnKey)) return
        val old = entries[videoId] ?: Entry(null, 0, false, gen())
        if (old.saavn == saavnKey) return
        entries[videoId] = old.copy(saavn = saavnKey, saavnChecked = true, saavnVersion = SAAVN_VERSION)
        save()
    }

    /**
     * The songs JioSaavn search missed, looked for on their album instead: an
     * album JioSaavn has is there whole, so a song of it is matched among the
     * album's tracks even when its name differs a little (another
     * romanisation, a "(2022 Remaster)", a typo) — as long as the length
     * agrees. Albums are found by name and artist; each is fetched once.
     */
    private suspend fun albumPass(songs: List<Song>, configId: String): Int {
        val missing = songs.filter { s ->
            val e = entries[s.videoId]
            e != null && e.saavnChecked && e.saavn == null && !s.albumName.isNullOrBlank()
        }
        if (missing.isEmpty()) return 0
        var found = 0
        val groups = missing.groupBy { OwnFileMatcher.key(it.albumName.orEmpty()) + "|" + OwnFileMatcher.key(it.artist.substringBefore(',')) }
        for ((_, group) in groups) {
            if (AppSettings.meteredConnection.value != false || !com.music.bitchord.data.NightShift.breathe()) break
            val sample = group.first()
            val album = sample.albumName.orEmpty()
            val hits = runCatching {
                com.music.bitchord.data.jiosaavn.JioSaavnService.searchAlbums("$album ${sample.artist.substringBefore(',')}")
            }.getOrDefault(emptyList())
            val hit = hits.firstOrNull { h ->
                OwnFileMatcher.sameAlbum(album, h.title) && (h.artists.isBlank() || OwnFileMatcher.sameArtist(sample.artist, h.artists))
            } ?: hits.firstOrNull { h -> OwnFileMatcher.sameAlbum(album, h.title) }
            if (hit == null) {
                kotlinx.coroutines.delay(300)
                continue
            }
            val tracks = runCatching { com.music.bitchord.data.jiosaavn.JioSaavnService.albumSongs(hit.id) }.getOrDefault(emptyList())
            for (s in group) {
                val sec = seconds(s.durationText)
                val keys = OwnFileMatcher.titleKeys(s.title) + runCatching { OwnFileMatcher.soundKeys(s.title) }.getOrDefault(emptySet())
                val best = tracks.mapNotNull { t ->
                    val tSec = t.moreInfo.duration.toIntOrNull() ?: return@mapNotNull null
                    val drift = if (sec == null) 0 else kotlin.math.abs(sec - tSec)
                    if (drift > 3) return@mapNotNull null
                    val tKeys = OwnFileMatcher.titleKeys(t.title) + runCatching { OwnFileMatcher.soundKeys(t.title) }.getOrDefault(emptySet())
                    val score = when {
                        tKeys.any { it in keys } -> 3
                        OwnFileMatcher.nearSpelling(s.title, t.title) -> 2
                        wordOverlap(s.title, t.title) >= 0.5 -> 1
                        // Same album, same length to the second: the same song by another name.
                        sec != null && drift <= 1 -> 1
                        else -> 0
                    }
                    if (score == 0) null else Triple(t, score, drift)
                }.sortedWith(compareByDescending<Triple<com.music.bitchord.data.jiosaavn.RawSongItem, Int, Int>> { it.second }.thenBy { it.third }).firstOrNull()
                if (best != null) {
                    val raw = best.first
                    entries[s.videoId] = entries[s.videoId]!!.copy(saavn = SourceRegistry.trackKey(configId, raw.id), saavnVersion = SAAVN_VERSION)
                    found++
                }
            }
            kotlinx.coroutines.delay(400)
        }
        TrackLog.d(TAG, "source map: JioSaavn albums found $found more liked songs")
        return found
    }

    private fun wordOverlap(a: String, b: String): Double {
        fun words(s: String) = s.lowercase().split(NameText.NOT_WORD).filter { it.length > 1 }.toSet()
        val x = words(a)
        val y = words(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        return x.intersect(y).size.toDouble() / minOf(x.size, y.size)
    }

    private fun read(text: String) = runCatching {
        val o = JSONObject(text)
        o.keys().forEach { k ->
            val e = o.getJSONObject(k)
            entries[k] = Entry(
                file = if (e.has("f") && !e.isNull("f")) e.getString("f") else null,
                kbps = e.optInt("k"),
                lossless = e.optBoolean("l"),
                gen = e.optInt("g"),
                saavn = if (e.has("s") && !e.isNull("s")) e.getString("s") else null,
                saavnChecked = e.optBoolean("sc"),
                saavnVersion = e.optInt("sv"),
            )
        }
    }

    private fun text(): String {
        val o = JSONObject()
        entries.forEach { (k, e) ->
            o.put(k, JSONObject().apply {
                e.file?.let { put("f", it) }
                if (e.kbps > 0) put("k", e.kbps)
                if (e.lossless) put("l", true)
                put("g", e.gen)
                e.saavn?.let { put("s", it) }
                if (e.saavnChecked) put("sc", true)
                if (e.saavnVersion > 0) put("sv", e.saavnVersion)
            })
        }
        return o.toString()
    }

    private fun save() {
        val f = local ?: return
        runCatching {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }

    private fun remoteDir(): String? = com.music.bitchord.data.webdav.CloudFolder.base()

    private fun remoteUrl(): String? = remoteDir()?.let { it + FILE }

    private suspend fun upload() {
        if (CloudDocs.ready() && CloudDocs.putBlob(DOC, text())) return
        val dir = remoteDir() ?: return
        val u = AppSettings.webdavUsername.value
        val p = AppSettings.webdavPassword.value
        val bytes = text().toByteArray(Charsets.UTF_8)
        WebDavClient.ensureCollection(dir, u, p)
        WebDavClient.putFile(dir + FILE, bytes.inputStream(), bytes.size.toLong(), "application/json", u, p, overwrite = true)
            .onFailure { TrackLog.w(TAG, "source map: upload failed: ${it.message}") }
    }
}
