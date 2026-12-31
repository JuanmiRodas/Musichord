package com.music.bitchord.data.library

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import com.music.bitchord.data.JobCost
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.NightShift
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.CatalogStore
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.webdav.ChangedFiles
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import com.music.bitchord.data.webdav.WebDavRepository
import com.music.bitchord.download.Downloads
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.smart.WholeSound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * BitChord Audio: a file of the library that a better one replaced is kept in
 * `.bitchord-library/removed/` for six months, or until the new one was played five times on any
 * of your devices ([ReplacedLog]), and can be put back where it was from Settings.
 *
 * Who replaces a file writes it down in `.bitchord-library/replaced/` (REPLACED_FILES.md). What
 * isn't written there is never touched, and an old file only goes once the new one has been
 * downloaded whole and heard from start to end beside the old one ([WholeSound]): if it is missing,
 * doesn't play or has a stretch damaged, the old one stays.
 */
object ReplacedFiles {
    private const val TAG = "BitChord"
    private const val HIDDEN = ".bitchord-library/"
    private const val DIR = HIDDEN + "replaced/"
    private const val PREFS = "bitchord_replaced_files"
    private const val UNSENT = "unsent"
    private const val DAY = 24 * 3_600_000L
    private const val WEEK = 7 * DAY
    private const val A_NIGHT = 10
    private const val MAX_BYTES = 8 * 1024 * 1024

    data class Kept(val id: String, val title: String, val artist: String, val since: LocalDate, val until: LocalDate, val plays: Int)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + JobCost("ReplacedFiles"))
    private val lock = Mutex()
    @Volatile private var app: Context? = null
    private val prefs get() = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val zone: ZoneId get() = ZoneId.systemDefault()

    /** Null until they have been read. */
    private val _kept = MutableStateFlow<List<Kept>?>(null)
    val kept: StateFlow<List<Kept>?> = _kept.asStateFlow()
    private val _busy = MutableStateFlow<String?>(null)
    /** The one being put back now. */
    val busy: StateFlow<String?> = _busy.asStateFlow()

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        scope.launch {
            delay(10 * 60_000L)
            while (true) {
                NightShift.work("replaced files", quiet = true, ready = { AppSettings.meteredConnection.value == false }) {
                    val p = prefs
                    if (p != null && WebDavRepository.isConfigured() && System.currentTimeMillis() - p.getLong("looked", 0L) > DAY * 3 / 4) {
                        runCatching { clean() }.onSuccess { p.edit().putLong("looked", System.currentTimeMillis()).apply() }
                            .onFailure { if (it is CancellationException) throw it; TrackLog.w(TAG, "replaced files: ${it.message}") }
                    }
                }
                delay(60 * 60_000L)
            }
        }
    }

    /** Read again, for the list in Settings. */
    fun refresh() {
        scope.launch {
            runCatching { lock.withLock { show(ReplacedLog.kept(read(drive() ?: return@withLock))) } }
                .onFailure { if (it is CancellationException) throw it; TrackLog.w(TAG, "replaced files: not read: ${it.message}") }
        }
    }

    // ── What is written down ───────────────────────────────────────────────

    private fun drive(): StarredToLibrary.Drive? =
        SeriesCatalog.libraryUrl()?.let { StarredToLibrary.Drive(it, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value) }

    private val mine: File? get() = app?.let { File(File(it.filesDir, "replaced_files").apply { mkdirs() }, "phone-" + (Build.MODEL ?: "android").lowercase().replace(Regex("[^a-z0-9_-]+"), "_") + ".jsonl") }

    private fun parse(text: String): List<ReplacedLog.Line> = text.lineSequence().mapNotNull { l ->
        runCatching {
            val o = JSONObject(l)
            ReplacedLog.Line(
                o.getString("id"), o.getLong("at"), o.getString("op"), o.optString("of").ifBlank { null },
                nfc(o.optString("f")), nfc(o.optString("was")), nfc(o.optString("backup")), o.optDouble("s").takeIf { !it.isNaN() },
            )
        }.getOrNull()
    }.toList()

    private fun text(l: ReplacedLog.Line): String = JSONObject().put("id", l.id).put("at", l.at).put("op", l.op).apply {
        l.of?.let { put("of", it) }
        if (l.f.isNotEmpty()) put("f", l.f).put("was", l.was).put("backup", l.backup)
        l.seconds?.let { put("s", it) }
    }.toString()

    /** Every device's lines, with this phone's own that aren't sent yet. */
    private suspend fun read(d: StarredToLibrary.Drive): List<ReplacedLog.Line> {
        send(d)
        val dir = d.base + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"
        val files = WebDavClient.listFiles(dir, d.user, d.pass).getOrElse { if ("404" in it.message.orEmpty()) emptyList() else throw it }
            .filter { it.displayName.endsWith(".jsonl") && "conflicted" !in it.displayName }
        val there = files.flatMap { parse(WebDavClient.readText(it.url, d.user, d.pass, MAX_BYTES).getOrThrow()) }
        return (there + mine?.takeIf { it.isFile }?.let { parse(it.readText()) }.orEmpty()).distinctBy { it.id }
    }

    private fun note(vararg lines: ReplacedLog.Line) {
        prefs?.edit()?.putBoolean(UNSENT, true)?.commit()
        mine?.appendText(lines.joinToString("") { text(it) + "\n" })
    }

    /** This phone's lines into its own file in pCloud; what that has and the phone doesn't (the app installed again) is kept. */
    private suspend fun send(d: StarredToLibrary.Drive) {
        val f = mine ?: return
        if (prefs?.getBoolean(UNSENT, false) != true || !f.isFile) return
        val dir = d.base + SeriesCatalog.encodePath(DIR.trimEnd('/')) + "/"
        val listed = WebDavClient.listFiles(dir, d.user, d.pass).getOrElse { e ->
            if ("404" !in e.message.orEmpty()) throw e
            WebDavClient.ensureCollection(dir, d.user, d.pass).getOrThrow()
            emptyList()
        }
        val there = listed.firstOrNull { it.displayName == f.name }?.let { parse(WebDavClient.readText(it.url, d.user, d.pass, MAX_BYTES).getOrThrow()) }.orEmpty()
        val all = (there + parse(f.readText())).distinctBy { it.id }.sortedBy { it.at }.joinToString("") { text(it) + "\n" }
        CatalogStore.replace(f, all)
        val bytes = all.toByteArray()
        WebDavClient.putFile(dir + SeriesCatalog.encodePath(f.name), bytes.inputStream(), bytes.size.toLong(), "application/x-ndjson", d.user, d.pass, overwrite = true).getOrThrow()
        prefs?.edit()?.putBoolean(UNSENT, false)?.apply()
    }

    // ── How much the new one was played ────────────────────────────────────

    /** The plays of each one's new file since the day after it came, here and on your other devices. */
    private suspend fun plays(kept: List<ReplacedLog.Line>): Map<String, Int> {
        if (kept.isEmpty()) return emptyMap()
        val of = HashMap<String, MutableList<ReplacedLog.Line>>()
        for (l in kept) {
            val file = LibraryLinks.fileIdOf(l.f) ?: continue
            of.getOrPut(WebDavConfig.pathKey(file)) { ArrayList() } += l
            // Its YouTube song sounds from that file too, unless what the phone has downloaded is older.
            for (id in LibraryLinks.youTubeIdsOf(file)) {
                if (id in Downloads.saved.value && (Downloads.savedAt(id) ?: 0L) <= l.at) continue
                of.getOrPut(id) { ArrayList() } += l
            }
        }
        val out = HashMap<String, Int>()
        val first = kept.minOf { ReplacedLog.day(it, zone) }
        ListeningStats.eachDay(YearMonth.from(first)) { id, day, plays ->
            of[WebDavConfig.pathKey(id)]?.forEach { l -> if (day.isAfter(ReplacedLog.day(l, zone))) out.merge(l.id, plays, Int::plus) }
        }
        return out
    }

    private suspend fun show(kept: List<ReplacedLog.Line>, plays: Map<String, Int>? = null) {
        val n = plays ?: plays(kept)
        _kept.value = kept.map { l ->
            val name = LibraryNames.of(l.was.substringAfterLast('/'))
            Kept(l.id, name.title, l.was.substringBefore('/').takeUnless(ArtistFolders::isOtherArtists) ?: l.was.split('/').dropLast(1).last(), ReplacedLog.day(l, zone), ReplacedLog.until(l, zone), n[l.id] ?: 0)
        }
    }

    // ── The files ──────────────────────────────────────────────────────────

    private fun nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)

    /** The file [path] of the library as pCloud lists it now; null when it isn't there. What can't be asked is thrown. */
    private suspend fun find(d: StarredToLibrary.Drive, path: String): WebDavClient.Entry? {
        val folder = d.address(path.substringBeforeLast('/')) ?: return null
        val name = nfc(path.substringAfterLast('/'))
        return WebDavClient.listFiles(folder.trimEnd('/') + "/", d.user, d.pass).getOrThrow().firstOrNull { nfc(it.displayName) == name }
    }

    /** The folder [path] and those above it that are there, by the address pCloud gives them: none is made twice. */
    private suspend fun above(d: StarredToLibrary.Drive, path: String): Map<String, String> {
        val out = HashMap<String, String>()
        val p = path.split('/')
        for (n in 1..p.size) p.take(n).joinToString("/").let { f -> out[f] = d.address(f) ?: return out }
        return out
    }

    /** What is due goes, a few a night. */
    private suspend fun clean() = lock.withLock {
        val d = drive() ?: return@withLock
        val kept = ReplacedLog.kept(read(d))
        val plays = plays(kept)
        val due = kept.filter { ReplacedLog.due(it, plays[it.id] ?: 0, LocalDate.now(), zone) }
        var gone = 0
        var stay = 0
        for (l in due) {
            if (gone + stay >= A_NIGHT || !NightShift.breathe { AppSettings.meteredConnection.value == false }) break
            // One whose new file didn't sound is looked at again a week later.
            if (System.currentTimeMillis() - (prefs?.getLong("bad:" + l.id, 0L) ?: 0L) < WEEK) continue
            val why = bad(d, l)
            if (why != null) {
                stay++
                prefs?.edit()?.putLong("bad:" + l.id, System.currentTimeMillis())?.apply()
                TrackLog.w(TAG, "replaced files: the old '${l.was}' is kept: $why")
                continue
            }
            // Checked for longer than the night lasts, or the phone taken up: another night.
            if (!NightShift.breathe { AppSettings.meteredConnection.value == false }) break
            find(d, HIDDEN + l.backup)?.let { WebDavClient.delete(it.url, d.user, d.pass).getOrThrow() }
            note(line("deleted", l.id))
            gone++
            TrackLog.d(TAG, "replaced files: the old '${l.was}' deleted: ${plays[l.id] ?: 0} plays of the new one since ${ReplacedLog.day(l, zone)}")
        }
        send(d)
        val left = if (gone > 0) ReplacedLog.kept(read(d)) else kept
        show(left, plays)
        TrackLog.d(TAG, "replaced files: ${left.size} kept, $gone deleted tonight, $stay kept because the new one didn't sound")
    }

    private fun line(op: String, of: String) = ReplacedLog.Line("r-" + java.util.UUID.randomUUID(), System.currentTimeMillis(), op, of)

    /** Why the new file of [l] can't take its place for good; null when it is there, whole, and plays to its end. */
    private suspend fun bad(d: StarredToLibrary.Drive, l: ReplacedLog.Line): String? {
        val e = find(d, l.f) ?: return "the new one isn't there"
        val file = File(app!!.cacheDir, "replaced-check.audio")
        val before = File(app!!.cacheDir, "replaced-check-old.audio")
        try {
            val got = WebDavClient.download(e.url, d.user, d.pass, file).getOrThrow()
            if (got <= 0 || got != e.size) return "the new one couldn't be downloaded whole"
            WholeSound.hole(file)?.let { return "the new one is damaged: $it" }
            val lasts = lasts(file, l.seconds) ?: return "the new one doesn't play to its end"
            val goOn = suspend { NightShift.breathe { AppSettings.meteredConnection.value == false } }
            val new = WholeSound.listen(file, lasts, goOn) ?: return "there was no time to hear the new one whole"
            // Beside the old one. That can't be read either (damaged, which may be why it was replaced): the new one alone.
            val old = find(d, HIDDEN + l.backup)?.let { o ->
                if (WebDavClient.download(o.url, d.user, d.pass, before).getOrThrow() != o.size) return "the old one couldn't be downloaded whole"
                lasts(before, null)?.let { WholeSound.listen(before, it, goOn) ?: return "there was no time to hear the old one whole" }
            }
            return WholeSound.damage(new, old)?.let { "the new one is damaged: $it" }
        } finally {
            file.delete()
            before.delete()
        }
    }

    /** How many seconds [f] lasts, when it reaches the end it says it has and lasts what it should ([seconds]). */
    private fun lasts(f: File, seconds: Double?): Double? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(f.absolutePath)
            val i = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            val format = ex.getTrackFormat(i)
            val said = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L
            ex.selectTrack(i)
            var last = 0L
            while (true) {
                val at = ex.sampleTime
                if (at < 0) break
                last = maxOf(last, at)
                if (!ex.advance()) break
            }
            (last / 1_000_000.0).takeIf { ReplacedLog.whole(last / 1000, said, seconds) }
        } catch (e: Exception) {
            null
        } finally {
            ex.release()
        }
    }

    /**
     * The old file [id] back where it was. The one that took its place there is kept in turn, as
     * replaced by it: nothing is lost either way. [done]: whether it could be done.
     */
    fun restore(id: String, done: (Boolean) -> Unit) {
        if (!_busy.compareAndSet(null, id)) return
        scope.launch {
            val ok = try {
                lock.withLock { putBack(id) }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "replaced files: not put back: ${e.message}")
                false
            } finally {
                _busy.value = null
            }
            kotlinx.coroutines.withContext(Dispatchers.Main) { done(ok) }
        }
    }

    private suspend fun putBack(id: String) {
        val ctx = app ?: error("not started")
        val d = drive() ?: error("no library in pCloud")
        val l = ReplacedLog.kept(read(d)).firstOrNull { it.id == id } ?: error("it isn't kept any more")
        val old = find(d, HIDDEN + l.backup) ?: error("its file isn't in ${l.backup}")
        val now = find(d, l.was)
        // Something else there that isn't the file that replaced it: left alone.
        if (now != null && nfc(l.was) != nfc(l.f)) error("there is another file in ${l.was}")
        val folder = l.was.substringBeforeLast('/').let { d.folder(it, above(d, it)) }
        val place = now?.url ?: WebDavClient.joinUrl(folder, l.was.substringAfterLast('/'))
        val back = line("restored", l.id)
        var swapped: ReplacedLog.Line? = null
        if (now != null) {
            // A folder of its own: no name there is ever written over.
            val aside = "${ReplacedLog.FOLDER}${LocalDate.now()}/${back.id}/${l.was.substringAfterLast('/')}"
            val dir = (HIDDEN + aside.substringBeforeLast('/')).let { d.folder(it, above(d, it)) }
            val to = WebDavClient.joinUrl(dir, l.was.substringAfterLast('/'))
            WebDavClient.move(now.url, to, d.user, d.pass).getOrThrow()
            WebDavClient.move(old.url, place, d.user, d.pass).onFailure { e ->
                WebDavClient.move(to, now.url, d.user, d.pass).onFailure { TrackLog.w(TAG, "replaced files: '${l.was}' is left in $aside: ${it.message}") }
                throw e
            }
            swapped = ReplacedLog.Line("r-" + java.util.UUID.randomUUID(), System.currentTimeMillis(), "replaced", null, l.was, l.was, aside)
        } else {
            WebDavClient.move(old.url, place, d.user, d.pass).getOrThrow()
        }
        note(*listOfNotNull(back, swapped).toTypedArray())
        TrackLog.d(TAG, "replaced files: '${l.was}' is back" + if (swapped != null) "; the one that was there is kept in ${swapped.backup}" else "")
        // It is back from here on: what follows can wait for the night.
        runCatching {
            send(d)
            show(ReplacedLog.kept(read(d)))
            val fileId = LibraryLinks.fileIdOf(l.was) ?: return@runCatching
            AudioCache.forgetFile(fileId)
            ChangedFiles.replaced(fileId, fileId)
            WebDavRepository.lookAt(l.was.substringBeforeLast('/'))
            if (nfc(l.was) == nfc(l.f)) again(ctx, d, l, LibraryLinks.youTubeIdsOf(fileId).filter { it in Downloads.saved.value && LocalLikes.isYouTubeId(it) })
            ChangedFiles.sync()
        }.onFailure { if (it is CancellationException) throw it; TrackLog.w(TAG, "replaced files: after putting it back: ${it.message}") }
    }

    /** What is downloaded of the song, made again from the file that is back. */
    private suspend fun again(ctx: Context, d: StarredToLibrary.Drive, l: ReplacedLog.Line, ids: List<String>) {
        if (ids.isEmpty() || !AppSettings.downloadsAllowedNow || l.was.endsWith(".flac", ignoreCase = true)) return
        val e = find(d, l.was) ?: return
        val dir = File(ctx.cacheDir, "replaced-again").apply { mkdirs() }
        for (id in ids) {
            val file = File(dir, l.was.substringAfterLast('/'))
            try {
                if (WebDavClient.download(e.url, d.user, d.pass, file).getOrThrow() != e.size) return
                Downloads.replaceWith(ctx, id, file, l.was.substringAfterLast('.').uppercase() + " (your library)")
            } finally {
                file.delete()
            }
        }
    }
}
