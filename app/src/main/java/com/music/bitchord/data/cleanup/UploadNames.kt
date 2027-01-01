package com.music.bitchord.data.cleanup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.music.bitchord.MainActivity
import com.music.bitchord.R
import com.music.bitchord.data.BackgroundHours
import com.music.bitchord.data.JobCost
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.SongInfoRepository
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.catalog.ListedNames
import com.music.bitchord.data.covers.CoverTags
import com.music.bitchord.data.edits.DetailsLookup
import com.music.bitchord.data.edits.MetadataEdits
import com.music.bitchord.data.edits.TagWriter
import com.music.bitchord.data.library.LibraryFiling
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.Upload
import com.music.bitchord.data.model.UploadCredits
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.download.Downloads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.text.Normalizer

/**
 * BitChord Audio: what a video somebody's channel put up really is — its song, who sings it, the
 * series it is of — found out by itself when you like it, play it or download it, before it is written
 * in a file or put in pCloud (what you had already, at night). A channel never says who sings ([UploadCredits]), so such a song was by
 * nobody until the assistant was asked about it by hand. In this order:
 *
 *  1. what you, or this, said of it already ([MetadataEdits], which your other devices share);
 *  2. the mapping ([ListedNames.find]);
 *  3. the song YouTube Music itself pairs the video with;
 *  4. the assistant, given the video's title and description.
 *
 * The assistant's answer is taken only when the video's own words name that title and that artist,
 * or the stores have that very song and the video doesn't say it is another version ([sure]).
 * Any other is kept as a proposal, and you are asked once, with others to choose from ([asks],
 * [CleanNow.review]). Nothing is looked up for ever: [MAX_TRIES] answers a week apart, and what
 * gives none is left alone twice as long each time ([rest]).
 */
object UploadNames {
    private const val TAG = "BitChord"
    private const val PREFS = "bitchord_upload_names"
    private const val SURE = 0.8
    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 24 * HOUR_MS
    /** What the assistant wasn't sure of is asked again after a week, this many times in all. */
    private const val MAX_TRIES = 3
    /** The newest likes are looked at as they come; the rest, at night. */
    private const val NEWEST = 20
    private const val A_PASS = 15
    /** The assistant's free allowance is shared with everything else. */
    private const val A_DAY = 40
    private const val PAUSE_MS = 4_000L
    /** Times without any answer (no connection, a video taken down) before a song is given up. */
    private const val MAX_MISSES = 12
    private const val CHANNEL = "upload_names"
    /** In the intent of the notification: the songs to be told apart, on screen. */
    private const val EXTRA_ASK = "bitchord_upload_names"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + JobCost("UploadNames"))
    private val one = Mutex()
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var app: Context? = null
    @Volatile private var silentUntil = 0L
    @Volatile private var pass: Job? = null

    fun init(context: Context) {
        app = context.applicationContext
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        scope.launch {
            refresh()
            delay(60_000L)
            while (true) {
                BackgroundHours.await()
                look(Downloads.savedMetadataSongs() + LikedMusicCache.likedSongs.value)
                delay(20 * 60_000L)
            }
        }
    }

    /** Some liked song got its names: its like may go to the song released. Set by the app. */
    @Volatile var onNamed: (() -> Unit)? = null

    private fun record(id: String): JSONObject? = prefs?.getString(id, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
    private fun record(id: String, o: JSONObject) { prefs?.edit()?.putString(id, o.toString())?.apply() }

    // ── What is known ──────────────────────────────────────────────────────

    /** A YouTube video nobody is known to sing, as [song] came. */
    private fun nameless(song: Song): Boolean = LocalLikes.isYouTubeId(song.videoId) && UploadCredits.isNobody(song.artist)

    /** [song] under the names kept for it, or null. */
    private fun kept(song: Song): Song? = MetadataEdits.applied(song)?.takeUnless { UploadCredits.isNobody(it.artist) }

    /** Nobody is known to sing [song] yet. */
    fun waiting(song: Song): Boolean = nameless(song) && kept(song) == null && !official(song.videoId) && UploadCredits.mapped?.invoke(song.videoId) == null

    /** [id] is the very recording its artist released: its like may go to that song. Never on a doubt. */
    fun official(id: String): Boolean = record(id)?.optBoolean("official") == true

    /** A fan's edit, a dub, a cover…: a recording of its own, never to be tied to the released song. */
    fun alone(song: Song): Boolean = record(song.videoId)?.let { it.optBoolean("named") && !it.optBoolean("official") } == true

    /** The series the assistant said [id] is of, by name. */
    fun seriesOf(id: String): String? = record(id)?.optString("series")?.takeIf { it.isNotBlank() }

    /** What the assistant thinks [id] is without being sure. */
    fun proposal(id: String): CleanNow.Proposal? = record(id)?.optJSONObject("maybe")?.let(CleanNow.Proposal::from)

    /** You said what [song] is: a channel's upload is then a recording of its own, unless it was known to be the released one. */
    fun said(song: Song) {
        val o = record(song.videoId) ?: if (nameless(song)) JSONObject() else return
        o.remove("maybe")
        record(song.videoId, o.put("named", true))
        refresh()
    }

    // ── What you are asked ─────────────────────────────────────────────────

    private val _asks = MutableStateFlow<List<Song>>(emptyList())
    /** The songs the assistant wasn't sure of, for you to say what they are; the newest first. */
    val asks: StateFlow<List<Song>> = _asks
    /** Their list is on screen. */
    val asking = MutableStateFlow(false)

    /** The songs the assistant gave besides its proposal for [id]. */
    fun options(id: String): List<CleanNow.Option> = CleanNow.Option.listOf(record(id)?.optJSONArray("options"))

    /** You don't want to be asked about [id], nor have it looked up, any more. */
    fun leave(id: String) {
        val o = record(id) ?: return
        o.remove("maybe")
        record(id, o.put("tries", MAX_TRIES))
        refresh()
    }

    private fun refresh() {
        _asks.value = prefs?.all.orEmpty().entries.mapNotNull { (id, v) ->
            val o = (v as? String)?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { it.has("maybe") } ?: return@mapNotNull null
            val s = o.optJSONObject("song") ?: return@mapNotNull null
            // Put right on another device of yours, or in the editor.
            if (MetadataEdits.namesOf(id) != null) return@mapNotNull null
            o.optLong("next") to Song(
                videoId = id, title = s.optString("t"), artist = UploadCredits.NO_ARTIST,
                thumbnailUrl = s.optString("p").ifEmpty { null }, durationText = s.optString("d").ifEmpty { null },
                upload = Upload(s.optString("t"), s.optString("c")),
            )
        }.sortedByDescending { it.first }.map { it.second }
        if (_asks.value.isEmpty()) runCatching { app?.getSystemService(NotificationManager::class.java)?.cancel(CHANNEL, 0) }
    }

    /** One silent notification for all of them, only when there is a new one. */
    private fun tell() {
        val ctx = app ?: return
        val n = _asks.value.size
        if (n > 0) runCatching {
            val manager = ctx.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.upload_names_title), NotificationManager.IMPORTANCE_LOW))
            val open = Intent(ctx, MainActivity::class.java).putExtra(EXTRA_ASK, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            manager.notify(
                CHANNEL, 0,
                NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_notification_logo)
                    .setContentTitle(ctx.resources.getQuantityString(R.plurals.upload_names_asks, n, n))
                    .setContentText(_asks.value.first().title)
                    .setContentIntent(PendingIntent.getActivity(ctx, CHANNEL.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                    .setSilent(true).setOnlyAlertOnce(true).setAutoCancel(true).build(),
            )
        }
    }

    /** The app opened from the notification. */
    fun consume(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_ASK, false) != true) return
        intent.removeExtra(EXTRA_ASK)
        asking.value = true
    }

    // ── Finding out ────────────────────────────────────────────────────────

    /** [song] under its real names, waited for at most [ms]; as it came when nothing is known by then (it goes on behind). */
    suspend fun named(song: Song, ms: Long): Song {
        if (!nameless(song)) return song
        kept(song)?.let { return it }
        val work = scope.async { tried(song) }
        return withTimeoutOrNull(ms) { work.await() } ?: song
    }

    /** [song] plays: looked up when nobody is known to sing it. */
    fun playing(song: Song) {
        if (waiting(song) && due(song.videoId)) scope.launch { tried(song) }
    }

    /** What is found of [song], or null; what fails is left alone for a while. */
    private suspend fun tried(song: Song): Song? = try {
        find(song)
    } catch (e: Exception) {
        // One that ran out of time inside is a failure as any other.
        currentCoroutineContext().ensureActive()
        TrackLog.w(TAG, "upload names: ${song.videoId} not looked up (${e.message})")
        later(song.videoId)
    }

    /** Looks up the uploads among [songs] (the newest first) nobody is known to sing. */
    fun look(songs: List<Song>) {
        if (pass?.isActive == true) return
        val todo = songs.withIndex().filter { (i, s) -> waiting(s) && due(s.videoId) && (i < NEWEST || BackgroundHours.now()) }.map { it.value }.distinctBy { it.videoId }.take(A_PASS)
        if (todo.isEmpty()) return
        pass = scope.launch {
            var found = 0
            for (s in todo) {
                if (tried(s) != null) found++
                delay(PAUSE_MS)
            }
            TrackLog.d(TAG, "upload names: $found of ${todo.size} uploads now have their song's names")
            if (found > 0) onNamed?.invoke()
        }
    }

    /** No answer: not counted as a try, and left alone for longer each time. */
    private fun later(id: String): Song? {
        val o = record(id) ?: JSONObject()
        val misses = o.optInt("misses") + 1
        record(id, o.put("misses", misses).put("next", System.currentTimeMillis() + rest(misses)))
        return null
    }

    /** How long a song is left alone after [misses] times without an answer: an hour, two, four… a week at most. */
    internal fun rest(misses: Int): Long = (HOUR_MS shl (misses - 1).coerceIn(0, 10)).coerceAtMost(7 * DAY_MS)

    private fun due(id: String): Boolean = due(record(id), System.currentTimeMillis())

    internal fun due(o: JSONObject?, now: Long): Boolean =
        o == null || o.optInt("tries") < MAX_TRIES && o.optInt("misses") < MAX_MISSES && now >= o.optLong("next")

    private suspend fun find(asked: Song): Song? = one.withLock {
        kept(asked)?.let { return@withLock it }
        val id = asked.videoId
        // A row from the downloads or an old list doesn't say which channel it was.
        val song = if (asked.upload != null) asked else YtMusicRepository.trackLinks(id).getOrThrow().let { l ->
            if (!UploadCredits.isNobody(l.artist)) return@withLock asked.copy(title = l.title, artist = l.artist, artists = l.artists)
            asked.copy(upload = l.upload, title = asked.title.ifBlank { l.title }, durationText = asked.durationText ?: l.durationText)
        }
        ListedNames.find(id)?.let { (title, artist) -> return@withLock song.copy(title = title, artist = artist) }
        YtMusicRepository.songReleaseOf(song)?.takeUnless { UploadCredits.isNobody(it.artist) }?.let { r ->
            record(id, (record(id) ?: JSONObject()).put("official", true))
            TrackLog.d(TAG, "upload names: '${song.title}' is '${r.title}' · ${r.artist}, as YouTube Music pairs it")
            return@withLock r.copy(videoId = id)
        }
        if (!due(id) || !Gemini.ready || System.currentTimeMillis() < silentUntil || !allowance()) return@withLock null
        ask(song)
    }

    /** One more question today, when there are any left. */
    private fun allowance(): Boolean {
        val p = prefs ?: return false
        val day = System.currentTimeMillis() / DAY_MS
        val asked = if (p.getLong("day", 0) == day) p.getInt("asked", 0) else 0
        if (asked >= A_DAY) return false
        p.edit().putLong("day", day).putInt("asked", asked + 1).apply()
        return true
    }

    private suspend fun ask(song: Song): Song? {
        val id = song.videoId
        val up = song.upload ?: Upload(song.title, "")
        val info = SongInfoRepository.load(song)
        // Its page didn't open: without the description there is nothing to go by, and it is no answer.
        if (info.description == null && info.failed) return later(id)
        val o = CleanNow.identify(song, info.description, emptyList()) ?: run {
            silentUntil = System.currentTimeMillis() + HOUR_MS
            return later(id)
        }
        val p = CleanNow.Proposal.from(o)?.let { it.copy(title = withDub(it.title, up.title)) }
        val elsewhere = p != null && p.artist.isNotBlank() && !says(up, info.description, p, o.optString("evidence")) && inStores(p)
        val sure = p != null && sure(p, up, info.description, o.optString("evidence"), elsewhere) && !MetadataEdits.isDubErasingEdit(song, p.edit())
        val r = record(id) ?: JSONObject()
        r.put("tries", r.optInt("tries") + 1).put("misses", 0).put("next", System.currentTimeMillis() + 7 * DAY_MS)
        o.optString("series").takeIf { it.isNotBlank() && it != "null" }?.let { r.put("series", it) }
        r.put("official", sure && (o.opt("official") as? Boolean) == true)
        if (sure) r.put("named", true)
        r.remove("maybe")
        // Somebody's video that is no song has nobody to be asked for.
        if ((o.opt("song") as? Boolean) == false && !sure) r.put("tries", MAX_TRIES)
        else if (!sure) {
            r.put("maybe", (p ?: CleanNow.Proposal.blank(up.title)).toJson())
            r.put("options", o.optJSONArray("options"))
            r.put("song", JSONObject().put("t", up.title).put("c", up.channel).put("p", song.thumbnailUrl.orEmpty()).put("d", song.durationText.orEmpty()))
        }
        val news = id !in _asks.value.map { it.videoId }
        record(id, r)
        refresh()
        if (news && r.has("maybe")) tell()
        TrackLog.d(TAG, "upload names: '${up.title}' on '${up.channel}' → " + (p?.let { "'${it.title}' · ${it.artist}" } ?: "nothing") +
            (if (sure) " (${if (r.optBoolean("official")) "the released recording" else "a recording of its own"})" else ", not sure: left for you") + " — ${o.optString("evidence").take(160)}")
        if (!sure) return null
        MetadataEdits.set(listOf(song), p!!.edit())
        app?.let { ctx ->
            Downloads.verifiedSavedUri(id)?.let { uri ->
                val text = CoverTags.Text(title = p.title, artist = p.artist, album = p.album, albumArtist = p.albumArtist, year = p.year, track = p.track)
                TrackLog.d(TAG, "upload names: '${p.title}' into its download — ${TagWriter.intoDownload(ctx, uri, TagWriter.Change(text = text, comment = p.usedIn))}")
            }
        }
        return kept(song)
    }

    // ── Whether the answer is good enough ──────────────────────────────────

    private val NOTE = Regex("""[(\[（【]([^)\]）】]*)[)\]）】]""")

    private fun flat(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKD).lowercase().filter { it.isLetterOrDigit() }

    /** The names in "Maki Otsuki (大槻真希)": each of them. */
    private fun names(s: String): List<String> =
        (listOf(s.replace(NOTE, " ")) + NOTE.findAll(s).map { it.groupValues[1] }).map(::flat).filter { it.length >= 2 }

    /** The video's own words say that [p]'s artist is the one who sings [p]'s song: [quote] is in them, with the name in it. */
    internal fun says(up: Upload, description: String?, p: CleanNow.Proposal, quote: String): Boolean {
        val text = flat(up.title + "\n" + description.orEmpty())
        val said = flat(quote)
        if (said.isEmpty() || said !in text) return false
        val main = LibraryFiling.credited(p.artist).firstOrNull() ?: return false
        return names(main).any { it in said } && names(p.title).any { it in text }
    }

    internal fun sure(p: CleanNow.Proposal, up: Upload, description: String?, quote: String, elsewhere: Boolean): Boolean {
        if (!(p.confidence >= SURE) || p.title.isBlank() || UploadCredits.isNobody(p.artist)) return false
        // The channel's own name: who sang it, or only who put it up, is for you to say.
        val channel = flat(up.channel)
        if (channel.isNotEmpty() && LibraryFiling.credited(p.artist).any { channel in names(it) }) return false
        if (says(up, description, p, quote)) return true
        // Known to the stores, but of a dub, a cover or a live they only know the original.
        val title = flat(up.title)
        return elsewhere && OwnFileMatcher.kindsOf(up.title, null).isEmpty() && names(p.title).any { it in title }
    }

    /** [title] with the language the [upload]'s title says it is sung in, when it lost it: a dub isn't the original. */
    internal fun withDub(title: String, upload: String): String {
        if (OwnFileMatcher.dubTags(upload).isEmpty() || OwnFileMatcher.dubTags(title).isNotEmpty()) return title
        val note = NOTE.findAll(upload).map { it.groupValues[1].trim() }.firstOrNull { OwnFileMatcher.dubTags("x ($it)").isNotEmpty() } ?: return title
        return "$title ($note)"
    }

    private suspend fun inStores(p: CleanNow.Proposal): Boolean {
        val wanted = names(p.title).toSet()
        return DetailsLookup.find(listOf(Song(videoId = "", title = p.title, artist = p.artist, thumbnailUrl = null))).any { s ->
            s.title != null && s.artist != null && names(s.title).any { it in wanted } && OwnFileMatcher.sameArtist(p.artist, s.artist)
        }
    }
}
