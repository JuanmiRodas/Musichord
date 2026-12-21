package com.music.bitchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import com.music.bitchord.data.TrackLog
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
    @Volatile private var store: File? = null

    private fun key(songId: String, copy: String) = "$songId|$copy"

    fun verdict(songId: String, copy: String): Verdict? = verdicts[key(songId, copy)]

    /**
     * BitChord Audio: the download at [uri] was heard to be another recording than the song
     * it is filed under (a live take, the video's own cut, another song by its name).
     */
    fun otherRecording(uri: String): Boolean {
        val tail = "|download:$uri"
        return verdicts.entries.any { (k, v) -> v == Verdict.DIFFERENT && k.endsWith(tail) }
    }

    /** Heard to be another recording: never linked again. */
    fun rejected(songId: String, copy: String) = verdict(songId, copy) == Verdict.DIFFERENT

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
                verdicts[k] = runCatching { Verdict.valueOf(o.getString(k).substringBefore(':')) }.getOrNull() ?: return@forEach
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

    /** BitChord Audio: [source]'s fingerprint (its first ~75 s), for [SameRecording] too. */
    internal fun printOf(source: MediaDataSource): IntArray? = print(source)

    private fun print(source: MediaDataSource): IntArray? = try {
        val pcm = AudioDecoder.decodeDownsampled(source, 0.0, SECONDS, RATE)?.first
        pcm?.takeIf { it.samples.size > it.sampleRate * 20 }?.let { fingerprint(it.samples, it.sampleRate) }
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

    const val SAME_BELOW = 0.33

    /**
     * BitChord Audio: stricter, for replacing one file with another — at least 80 % of the
     * bits alike. In the checks made so far the same recording lands at 0.00–0.20 and
     * another one at 0.45–0.50, so this is the gap between them.
     */
    const val REPLACE_BELOW = 0.20
    const val OTHER_ABOVE = 0.42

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
    internal fun bestBer(a: IntArray, b: IntArray): Double? {
        val maxLag = (15.0 * RATE / HOP).toInt()
        val minOverlap = (20.0 * RATE / HOP).toInt()
        var best: Double? = null
        for (lag in -maxLag..maxLag) {
            val startA = max(0, lag)
            val startB = max(0, -lag)
            val n = min(a.size - startA, b.size - startB)
            if (n < minOverlap) continue
            var wrong = 0L
            for (i in 0 until n) wrong += Integer.bitCount(a[startA + i] xor b[startB + i])
            val ber = wrong / (32.0 * n)
            if (best == null || ber < best) best = ber
        }
        return best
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
