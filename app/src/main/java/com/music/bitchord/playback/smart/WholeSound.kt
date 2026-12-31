package com.music.bitchord.playback.smart

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * BitChord Audio: whether a file sounds whole, from its start to its end. A file with a stretch of
 * its audio damaged still opens, says how long it is and starts well: only listening to all of it
 * tells. [damage] decides and is pure; [listen] decodes.
 */
object WholeSound {
    /** A stretch of [LENGTH] seconds: its fingerprint, and whether each of its seconds has sound. */
    class Stretch(val print: IntArray, val sound: BooleanArray)

    const val LENGTH = 45
    /** A gap that no recording has where another copy of it sounds. */
    private const val SILENT = 3
    private const val SAME = AudioCheck.SAME_BELOW
    private const val OTHER = AudioCheck.OTHER_ABOVE
    private const val AUDIBLE = 0.0005

    /**
     * What is wrong with [new], given the [old] it replaced; null when it is as whole as that one.
     * [new] has a null where a stretch didn't decode. [old] is null, or shorter, where it can't be
     * read: there the new one is judged alone.
     */
    fun damage(new: List<Stretch?>, old: List<Stretch?>?, ber: (IntArray, IntArray) -> Double? = AudioCheck::bestBer): String? {
        if (new.isEmpty()) return "it has no sound"
        val bers = new.indices.map { i ->
            val a = new[i] ?: return "it doesn't decode at ${time(i)}"
            val b = old?.getOrNull(i) ?: return@map null
            // Where most is silence there is nothing to tell apart.
            if (a.sound.count { it } * 2 < a.sound.size && b.sound.count { it } * 2 < b.sound.size) null else ber(a.print, b.print)
        }
        for (i in new.indices) {
            val gap = longest(new[i]!!.sound)
            val was = old?.getOrNull(i)?.let { longest(it.sound) }
            // The last stretch may end in silence, longer in one copy than in another.
            if (was != null) { if (gap >= was + SILENT && i < new.lastIndex) return "it is silent at ${time(i)}, where the old one sounds" }
            else if (gap >= 10 && i in 1 until new.lastIndex) return "it is silent for $gap s at ${time(i)}"
        }
        // The same recording at first, or for the most part, has to be so all along. Another one (a
        // choice made by hand) isn't like the old one anywhere, and says nothing.
        val known = bers.filterNotNull()
        if (known.none { it < SAME }) return null
        val at = bers.indexOfFirst { it != null && it > OTHER }
        return if (at >= 0) "it stops sounding like the old one at ${time(at)}" else null
    }

    private fun time(stretch: Int) = (stretch * LENGTH).let { "%d:%02d".format(it / 60, it % 60) }

    private fun longest(sound: BooleanArray): Int {
        var best = 0
        var run = 0
        for (s in sound) { run = if (s) 0 else run + 1; best = maxOf(best, run) }
        return best
    }

    /** [samples] cut in seconds: which of them sound. */
    internal fun sounding(samples: FloatArray, rate: Double): BooleanArray {
        val n = rate.toInt().coerceAtLeast(1)
        return BooleanArray(samples.size / n) { s ->
            var sum = 0.0
            for (k in s * n until (s + 1) * n) sum += samples[k].toDouble() * samples[k]
            Math.sqrt(sum / n) > AUDIBLE
        }
    }

    /**
     * All of [file], a stretch at a time ([seconds] is how long it lasts): never more than one in
     * memory. A stretch that comes out short was not decoded whole, and is a null. Null when
     * [goOn] says to stop.
     */
    suspend fun listen(file: File, seconds: Double, goOn: suspend () -> Boolean): List<Stretch?>? {
        val out = ArrayList<Stretch?>()
        var from = 0.0
        while (seconds - from >= 25 || out.isEmpty()) {
            if (!goOn()) return null
            // What is left over at the end goes with the last one, so that it is long enough to compare.
            val to = if (seconds - from < LENGTH + 25) seconds else from + LENGTH
            val source = AudioCheck.source(file)
            val pcm = try { AudioDecoder.decodeDownsampled(source, from, to, 5512)?.first } finally { runCatching { source.close() } }
            out += pcm?.takeIf { it.samples.size / it.sampleRate >= to - from - 3 }?.let { p ->
                val s = AudioCheck.atRate(p.samples, p.sampleRate, AudioCheck.PRINT_RATE)
                Stretch(AudioCheck.fingerprint(s, AudioCheck.PRINT_RATE), sounding(s, AudioCheck.PRINT_RATE))
            }
            if (to >= seconds) break
            from = to
        }
        return out
    }

    /** Compressed sound never has so many zeros in a row, not even in silence. */
    private const val HOLE = 16 * 1024

    /**
     * Where the sound of [file] has been overwritten with zeros; null when nowhere. Cheap: it only
     * reads. The room that tags leave free (after an ID3 tag, in an MP4's "free") isn't sound.
     */
    fun hole(file: File): String? {
        if (file.extension.lowercase() in setOf("wav", "aif", "aiff")) return null // There, zeros are silence.
        java.io.RandomAccessFile(file, "r").use { f ->
            for ((from, to) in soundIn(f)) {
                val b = ByteArray(64 * 1024)
                f.seek(from)
                var at = from
                var run = 0L
                while (at < to) {
                    val n = f.read(b, 0, minOf(b.size.toLong(), to - at).toInt())
                    if (n <= 0) break
                    for (i in 0 until n) {
                        if (b[i].toInt() != 0) run = 0 else if (++run >= HOLE) return "zeros from byte ${at + i + 1 - run}"
                    }
                    at += n
                }
            }
        }
        return null
    }

    /** The stretches of [f] that hold its sound: an MP4's "mdat" boxes, or everything after an ID3 tag. */
    private fun soundIn(f: java.io.RandomAccessFile): List<Pair<Long, Long>> {
        val size = f.length()
        val head = ByteArray(16)
        fun head(at: Long): Boolean { if (at + 8 > size) return false; f.seek(at); head.fill(0); f.read(head); return true }
        fun int(i: Int) = (0..3).fold(0L) { n, k -> (n shl 8) or (head[i + k].toLong() and 0xff) }
        if (!head(0)) return emptyList()
        if (String(head, 0, 3, Charsets.ISO_8859_1) == "ID3") {
            val tag = (6..9).fold(0L) { n, k -> (n shl 7) or (head[k].toLong() and 0x7f) } + 10
            return listOf(minOf(tag, size) to size)
        }
        if (String(head, 4, 4, Charsets.ISO_8859_1) != "ftyp") return listOf(0L to size)
        val out = ArrayList<Pair<Long, Long>>()
        var at = 0L
        while (head(at)) {
            val kind = String(head, 4, 4, Charsets.ISO_8859_1)
            val said = int(0)
            val long = said == 1L
            val length = when (said) { 0L -> size - at; 1L -> (int(8) shl 32) or int(12); else -> said }
            // What should be a box and isn't: zeros over the boxes themselves too.
            if (length < 8) { out += at to size; break }
            if (kind == "mdat") out += (at + if (long) 16 else 8) to minOf(at + length, size)
            at += length
        }
        return out
    }

    /** The compressed audio of [file] in one number, whatever its tags say; null when it can't be read. */
    fun audioOf(file: File): String? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            val i = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(i)
            val crc = CRC32()
            var packets = 0
            val buffer = ByteBuffer.allocate(1 shl 20)
            while (true) {
                buffer.clear()
                val n = ex.readSampleData(buffer, 0)
                if (n < 0) break
                crc.update(buffer.array(), 0, n)
                packets++
                if (!ex.advance()) break
            }
            if (packets == 0) null else "$packets:${crc.value}"
        } catch (e: Exception) {
            null
        } finally {
            ex.release()
        }
    }
}
