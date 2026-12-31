package com.music.bitchord.playback.smart

import com.music.bitchord.playback.smart.WholeSound.Stretch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import kotlin.random.Random

/** A new file with a stretch damaged never costs the old one. */
class WholeSoundTest {
    private val rate = AudioCheck.PRINT_RATE

    /** [seconds] of noise: a recording of its own for each [seed]. */
    private fun pcm(seed: Int, seconds: Int = 45): FloatArray {
        val r = Random(seed)
        var smooth = 0f
        return FloatArray((seconds * rate).toInt()) { smooth = smooth * 0.3f + (r.nextFloat() - 0.5f) * 0.4f; smooth }
    }

    private fun stretch(s: FloatArray) = Stretch(AudioCheck.fingerprint(s, rate), WholeSound.sounding(s, rate))
    private val old = (1..3).map { stretch(pcm(it)) }

    /** The same sound encoded again: a little noise of its own. */
    private fun again(seed: Int) = pcm(seed).also { val r = Random(99); for (i in it.indices) it[i] += (r.nextFloat() - 0.5f) * 0.01f }

    private fun FloatArray.silent(from: Int, to: Int) = also { it.fill(0f, (from * rate).toInt(), (to * rate).toInt()) }

    @Test
    fun `the same recording, whole, is fine`() = assertNull(WholeSound.damage((1..3).map { stretch(again(it)) }, old))

    @Test
    fun `noise, silence or nothing in the middle is damage`() {
        assertEquals("it stops sounding like the old one at 0:45", WholeSound.damage(listOf(stretch(again(1)), stretch(pcm(77)), stretch(again(3))), old))
        assertEquals("it is silent at 0:45, where the old one sounds", WholeSound.damage(listOf(stretch(again(1)), stretch(again(2).silent(10, 20)), stretch(again(3))), old))
        assertNotNull(WholeSound.damage(listOf(stretch(again(1)), null, stretch(again(3))), old))
        assertNotNull(WholeSound.damage(emptyList(), old))
    }

    @Test
    fun `a silence that the old one has too is the song's`() =
        assertNull(WholeSound.damage(listOf(stretch(again(1)), stretch(again(2).silent(10, 20)), stretch(again(3))), listOf(old[0], stretch(pcm(2).silent(10, 20)), old[2])))

    @Test
    fun `another recording chosen by hand isn't damage, and without the old one it is judged alone`() {
        assertNull(WholeSound.damage((11..13).map { stretch(pcm(it)) }, old))
        assertNull(WholeSound.damage((11..13).map { stretch(pcm(it)) }, null))
        assertNotNull(WholeSound.damage(listOf(stretch(pcm(11)), stretch(pcm(12).silent(10, 25)), stretch(pcm(13))), null))
    }

    private fun file(ext: String, bytes: ByteArray): File = File.createTempFile("whole", ".$ext").apply { deleteOnExit(); writeBytes(bytes) }
    private fun sound(n: Int) = ByteArray(n) { (it % 250 + 1).toByte() }

    @Test
    fun `zeros over the sound are found, and the room of a tag isn't one`() {
        // An ID3 tag of 40,000 bytes, all of it empty room.
        val tag = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, (40_000 shr 14).toByte(), (40_000 shr 7 and 0x7f).toByte(), (40_000 and 0x7f).toByte()) + ByteArray(40_000)
        assertNull(WholeSound.hole(file("mp3", tag + sound(300_000))))
        assertEquals("zeros from byte 140010", WholeSound.hole(file("mp3", tag + sound(100_000) + ByteArray(64 * 1024) + sound(100_000))))
        assertNotNull(WholeSound.hole(file("mp3", tag + sound(1_000) + ByteArray(200_000))))

        fun box(kind: String, data: ByteArray) = java.nio.ByteBuffer.allocate(8).putInt(data.size + 8).put(kind.toByteArray()).array() + data
        assertNull(WholeSound.hole(file("m4a", box("ftyp", sound(16)) + box("free", ByteArray(50_000)) + box("mdat", sound(200_000)))))
        assertNotNull(WholeSound.hole(file("m4a", box("ftyp", sound(16)) + box("mdat", sound(90_000) + ByteArray(20_000) + sound(9)))))
    }
}
