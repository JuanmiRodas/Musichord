package com.music.bitchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.InnerTubeXResolver
import com.music.bitchord.data.remote.RemoteTagStore
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * BitChord Audio: "is this file really that song?" answered by listening, as Shazam does.
 *
 * Each is turned into an audio fingerprint (Haitsma–Kalker: 32 bits every 23 ms, whether the
 * energy in each of 33 bands rises or falls against its neighbour). The same recording —
 * whatever its encoding, loudness or a second of lead-in — gives the same bits; another
 * performance of the song (a live take, a re-recording) gives about half of them wrong.
 *
 * The pass that listened through the whole library is no longer the phone's: it is the Mac
 * app's work. Kept here: what was heard already (read only), and the fingerprint, for a file
 * about to take another's place ([SameRecording], LibraryQuality).
 */
object AudioCheck {

    private const val TAG = "BitChord"
    const val FILE = "audio_checks.json"
    private const val RATE = 5512
    private const val FRAME = 2048
    private const val HOP = 128
    private const val SECONDS = 75.0

    enum class Verdict { SAME, DIFFERENT, UNKNOWN }

    private val verdicts = ConcurrentHashMap<String, Verdict>()

    /** BitChord Audio: stored audio-check verdicts (for the memory census). */
    fun verdictCount(): Int = verdicts.size
    /** The size of your file when it was heard: another size is another file. */
    private val heardSize = ConcurrentHashMap<String, Long>()
    /** The songs with a copy heard to be another recording. */
    private val doubted = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var store: File? = null

    private fun key(songId: String, copy: String) = "$songId|$copy"

    fun verdict(songId: String, copy: String): Verdict? = verdicts[key(songId, copy)]

    /**
     * BitChord Audio: a copy of the song [songId] — its download or your file — was once heard to
     * be another recording. The verdict was given to an address, and files move and are corrected:
     * it is a reason to hear today's copy again ([LibraryQuality]), never the answer itself.
     */
    fun doubted(songId: String) = songId in doubted

    /** Heard to be another recording: never linked again, as long as it is the file that was heard. */
    fun rejected(songId: String, copy: String): Boolean {
        if (verdict(songId, copy) != Verdict.DIFFERENT) return false
        val was = heardSize[key(songId, copy)] ?: return true
        val now = WebDavConfig.fileUrlOf(copy)?.let { runCatching { RemoteTagStore.sizeOf(it) }.getOrNull() } ?: return true
        return was == now
    }

    fun init(context: Context) {
        store = File(context.filesDir, FILE)
        kotlin.concurrent.thread(name = "audio-checks", priority = Thread.MIN_PRIORITY) {
            load()
            retire(context.applicationContext)
        }
    }

    /** Read again (after a restore). */
    fun load() {
        val text = runCatching { store?.takeIf { it.isFile }?.readText() }.getOrNull() ?: return
        runCatching {
            val o = JSONObject(text)
            o.keys().forEach { k ->
                val v = o.getString(k).split(':')
                val verdict = runCatching { Verdict.valueOf(v[0]) }.getOrNull() ?: return@forEach
                // BitChord Audio: only non-SAME verdicts affect playback/metadata; keeping SAME wastes ~12k map entries in RAM.
                if (verdict == Verdict.SAME) return@forEach
                verdicts[k] = verdict
                v.getOrNull(2)?.toLongOrNull()?.let { heardSize[k] = it }
                if (verdict == Verdict.DIFFERENT) doubted += k.substringBefore('|')
            }
        }
    }

    /** The hourly job, the history and the settings of the old listening pass, off this phone (once). */
    private fun retire(context: Context) {
        val name = "bitchord_audio_check"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        if (prefs.getBoolean("retired", false)) return
        runCatching {
            androidx.work.WorkManager.getInstance(context).cancelUniqueWork("bitchord-audio-check")
            File(context.filesDir, "audio_checks_history.json").delete()
            File(context.cacheDir, "audio-check").deleteRecursively()
            prefs.edit().clear().putBoolean("retired", true).apply()
            TrackLog.d(TAG, "audio check: no longer run on the phone (${verdicts.size} verdicts kept)")
        }
    }

    private class FileSource(file: File) : MediaDataSource() {
        private val raf = RandomAccessFile(file, "r")
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= raf.length()) return -1
            raf.seek(position)
            return raf.read(buffer, offset, size)
        }
        override fun getSize(): Long = raf.length()
        override fun close() = raf.close()
    }

    // ── The fingerprint ──

    internal fun source(file: File): MediaDataSource = FileSource(file)

    /** BitChord Audio: [source]'s fingerprint (its first ~75 s), for [SameRecording] too. */
    internal fun printOf(source: MediaDataSource): IntArray? = print(source)

    private fun print(source: MediaDataSource): IntArray? = try {
        val pcm = AudioDecoder.decodeDownsampled(source, 0.0, SECONDS, RATE)?.first
        pcm?.takeIf { it.samples.size > it.sampleRate * 20 }?.let { fingerprint(atRate(it.samples, it.sampleRate, PRINT_RATE), PRINT_RATE) }
    } finally {
        runCatching { source.close() }
    }

    /**
     * BitChord Audio: how different [download] and [file] sound (the lowest bit error over
     * every shift, as the link check measures it): under 0.33 the same recording, over
     * 0.42 another one. Null when either can't be read.
     */
    internal fun berBetween(context: Context, download: Uri, file: File): Double? {
        val a = LocalAudioSource.open(context.contentResolver, download)?.let { print(it) } ?: return null
        val b = print(FileSource(file)) ?: return null
        return bestBer(a, b)
    }

    /** BitChord Audio: which of the two [berBetween] couldn't read, for the log. */
    internal fun whyUnread(context: Context, download: Uri, file: File): String {
        val mine = LocalAudioSource.open(context.contentResolver, download) ?: return "the phone's file can't be opened"
        if (print(mine) == null) return "the phone's file doesn't decode"
        return if (print(FileSource(file)) == null) "the other file doesn't decode (${file.length() / 1024} KB)" else "too little sound in common"
    }

    /** How different two files sound: see the other [berBetween]. */
    internal fun berBetween(one: File, other: File): Double? {
        val a = print(FileSource(one)) ?: return null
        val b = print(FileSource(other)) ?: return null
        return bestBer(a, b)
    }

    /** BitChord Audio: the opening of YouTube Music's own [songId] (its first ~2 minutes) in [to]. */
    internal suspend fun fetchYouTube(songId: String, to: File): Boolean {
        val got = InnerTubeXResolver.extract(songId, 64) ?: return false
        return withContext(Dispatchers.IO) {
            val chunk = 1L shl 20
            var at = 0L
            to.outputStream().use { out ->
                while (at < 2 * chunk) {
                    val req = Request.Builder().url(got.url)
                        .apply { got.headers.forEach { (k, v) -> header(k, v) } }
                        .header("Range", "bytes=$at-${at + chunk - 1}")
                        .build()
                    val bytes = Http.client.newCall(req).execute().use { r -> if (r.code in 200..299) r.body?.bytes() else null } ?: break
                    out.write(bytes)
                    at += bytes.size
                    if (bytes.size < chunk) break
                }
            }
            at > 0
        }
    }

    const val SAME_BELOW = 0.33

    /**
     * BitChord Audio: stricter, for replacing one file with another — at least 80 % of the
     * bits alike. In the checks made so far the same recording lands at 0.00–0.20 and
     * another one at 0.45–0.50, so this is the gap between them.
     */
    const val REPLACE_BELOW = 0.20
    const val OTHER_ABOVE = 0.42

    /** 44.1 kHz by 8. Every fingerprint is made at this rate, whatever the file's. */
    internal const val PRINT_RATE = 44_100.0 / 8

    /**
     * BitChord Audio: [samples] at the rate [to]. The decoder only divides a file's rate by a whole
     * number: 44.1 kHz came out at 5512 Hz and 48 kHz (YouTube's Opus) at 6000, so the steps of
     * their fingerprints lasted 23 and 21 ms and drifted apart: the very same recording at both
     * rates was heard as another one (bit error 0.49).
     */
    internal fun atRate(samples: FloatArray, from: Double, to: Double): FloatArray {
        if (kotlin.math.abs(from - to) < 0.01 || samples.size < 2) return samples
        val out = FloatArray(((samples.size - 1) * to / from).toInt())
        for (i in out.indices) {
            val at = i * from / to
            val k = at.toInt().coerceAtMost(samples.size - 2)
            val f = (at - k).toFloat()
            out[i] = samples[k] * (1 - f) + samples[k + 1] * f
        }
        return out
    }

    /** 32 bits a frame: the sign of each band's energy step, against the frame before. */
    internal fun fingerprint(samples: FloatArray, rate: Double): IntArray {
        val window = FloatArray(FRAME) { (0.5 - 0.5 * cos(2 * PI * it / (FRAME - 1))).toFloat() }
        val edges = IntArray(34) { b ->
            val hz = 300.0 * Math.pow(2000.0 / 300.0, b / 33.0)
            (hz * FRAME / rate).toInt().coerceIn(1, FRAME / 2 - 1)
        }
        val frames = (samples.size - FRAME) / HOP
        if (frames < 2) return IntArray(0)
        val re = FloatArray(FRAME)
        val im = FloatArray(FRAME)
        var prev = DoubleArray(33)
        val out = IntArray(frames - 1)
        for (f in 0 until frames) {
            val at = f * HOP
            for (i in 0 until FRAME) { re[i] = samples[at + i] * window[i]; im[i] = 0f }
            fft(re, im)
            val e = DoubleArray(33) { b ->
                var s = 0.0
                for (k in edges[b] until max(edges[b] + 1, edges[b + 1])) s += (re[k] * re[k] + im[k] * im[k]).toDouble()
                ln(s + 1e-9)
            }
            if (f > 0) {
                var bits = 0
                for (b in 0 until 32) {
                    val d = (e[b] - e[b + 1]) - (prev[b] - prev[b + 1])
                    if (d > 0) bits = bits or (1 shl b)
                }
                out[f - 1] = bits
            }
            prev = e
        }
        return out
    }

    /** The lowest share of differing bits over every shift up to ±15 s. */
    internal fun bestBer(a: IntArray, b: IntArray): Double? = bestLag(a, b)?.second

    /** The shift at which the two are most alike, and their share of differing bits there. */
    private fun bestLag(a: IntArray, b: IntArray): Pair<Int, Double>? {
        val maxLag = (15.0 * RATE / HOP).toInt()
        val minOverlap = (20.0 * RATE / HOP).toInt()
        var best: Pair<Int, Double>? = null
        for (lag in -maxLag..maxLag) {
            val startA = max(0, lag)
            val startB = max(0, -lag)
            val n = min(a.size - startA, b.size - startB)
            if (n < minOverlap) continue
            var wrong = 0L
            for (i in 0 until n) wrong += Integer.bitCount(a[startA + i] xor b[startB + i])
            val ber = wrong / (32.0 * n)
            if (best == null || ber < best.second) best = lag to ber
        }
        return best
    }

    /** What [compare] heard: the whole's bit error, and that of the 10 seconds least alike. */
    internal class Told(val what: Verdict, val ber: Double, val worst: Double)

    /**
     * BitChord Audio: whether two files are one recording: lined up over their openings, and then
     * compared 10 seconds at a time. A karaoke, or a verse sung anew over the same backing, is alike
     * as a whole and not in the seconds that are sung. Null when either can't be read.
     */
    internal fun compare(one: File, other: File): Told? {
        val a = print(FileSource(one)) ?: return null
        val b = print(FileSource(other)) ?: return null
        return compare(a, b)
    }

    internal fun compare(a: IntArray, b: IntArray): Told? {
        val (lag, ber) = bestLag(a, b) ?: return null
        val startA = max(0, lag)
        val startB = max(0, -lag)
        val n = min(a.size - startA, b.size - startB)
        val ten = (10.0 * RATE / HOP).toInt()
        // The very worst isn't counted: silence is like nothing, and there is some at one end or the other.
        val parts = (0..n - ten step ten).map { from ->
            var wrong = 0L
            for (i in from until from + ten) wrong += Integer.bitCount(a[startA + i] xor b[startB + i])
            wrong / (32.0 * ten)
        }
        val worst = parts.sortedDescending().let { it.getOrNull(1) ?: it.first() }
        return Told(
            when {
                ber > OTHER_ABOVE -> Verdict.DIFFERENT
                ber <= REPLACE_BELOW && worst <= SAME_BELOW -> Verdict.SAME
                else -> Verdict.UNKNOWN
            },
            ber, worst,
        )
    }

    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f
                var ci = 0f
                val half = len / 2
                for (k in 0 until half) {
                    val xr = re[i + k + half] * cr - im[i + k + half] * ci
                    val xi = re[i + k + half] * ci + im[i + k + half] * cr
                    re[i + k + half] = re[i + k] - xr
                    im[i + k + half] = im[i + k] - xi
                    re[i + k] += xr
                    im[i + k] += xi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }
}
