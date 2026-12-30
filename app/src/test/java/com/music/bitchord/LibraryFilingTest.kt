package com.music.bitchord

import com.music.bitchord.data.cleanup.FilingAssistant
import com.music.bitchord.data.library.LibraryFiling
import com.music.bitchord.data.library.LibraryFiling.Found
import com.music.bitchord.data.library.LibraryFiling.Release
import com.music.bitchord.data.webdav.LibraryQuality
import com.music.bitchord.playback.smart.AudioCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: where a starred song goes in the library. */
class LibraryFilingTest {
    private val same = { a: String, b: String -> a.equals(b, true) || a.equals(b.substringBefore(" ("), true) }
    private val sawano = "SawanoHiroyuki[nZk]"
    private val hyde = "L'Arc~en~Ciel/Proyectos paralelos/HYDE"

    private val folders = LibraryFiling.artistFolders(
        listOf(
            sawano, "$sawano/Singles/2026 - PROVANT", "L'Arc~en~Ciel", "$hyde", "L'Arc~en~Ciel/Proyectos paralelos/Ken",
            "Otros artistas", "Otros artistas/JPOP", "Otros artistas/JPOP/ReoNa", "Anime/Blood+", "Naruto/Openings", "Lyrics", ".bitchord-library",
            "Hikaru Utada", "Utada Hikaru (宇多田ヒカル)",
        ),
    ) { it == "Naruto" }

    @Test
    fun `the artists' folders are found at every level, and nothing else`() {
        assertEquals(
            listOf(sawano, "L'Arc~en~Ciel", hyde, "L'Arc~en~Ciel/Proyectos paralelos/Ken", "Otros artistas/JPOP/ReoNa", "Hikaru Utada", "Utada Hikaru (宇多田ヒカル)"),
            folders,
        )
    }

    @Test
    fun `the song goes to its main artist, the other one has a folder for an alias`() {
        val credits = LibraryFiling.credited("Hiroyuki Sawano, HYDE")
        assertEquals(listOf("Hiroyuki Sawano", "HYDE"), credits)
        assertEquals(Found.One(sawano), LibraryFiling.folderOf(credits[0], folders, same) { 0 })
        assertEquals(Found.One(hyde), LibraryFiling.folderOf(credits[1], folders, same) { 0 })
        assertEquals(Found.None, LibraryFiling.folderOf("MY FIRST STORY", folders, same) { 0 })
    }

    @Test
    fun `credits are taken apart`() {
        assertEquals(listOf("SawanoHiroyuki[nZk]", "Aimer"), LibraryFiling.credited("SawanoHiroyuki[nZk]:Aimer"))
        assertEquals(listOf("HYDE", "MY FIRST STORY"), LibraryFiling.credited("HYDE x MY FIRST STORY"))
        assertEquals(listOf("A", "B"), LibraryFiling.credited("A feat. B"))
        assertEquals(listOf("Earth, Wind & Fire", "B"), LibraryFiling.credited("Earth, Wind & Fire, B", listOf("Earth, Wind & Fire", "B")))
        assertEquals(listOf("Alexandros"), LibraryFiling.credited("Alexandros"))
    }

    @Test
    fun `run together names are the same only whole`() {
        assertTrue(LibraryFiling.runTogether("Hiroyuki Sawano", "SawanoHiroyuki[nZk]"))
        assertFalse(LibraryFiling.runTogether("Hiroyuki Sawa", "SawanoHiroyuki[nZk]"))
        assertFalse(LibraryFiling.runTogether("Sawano", "SawanoHiroyuki[nZk]"))
    }

    @Test
    fun `two folders of the same artist, the one that has their music, or nobody knows`() {
        val two = listOf("Hikaru Utada", "Utada Hikaru (宇多田ヒカル)")
        val utada = { _: String, _: String -> true }
        assertEquals(Found.One(two[1]), LibraryFiling.folderOf("Hikaru Utada", two, utada) { if (it == two[1]) 90 else 2 })
        assertTrue(LibraryFiling.folderOf("Hikaru Utada", two, utada) { 20 } is Found.Several)
    }

    private val files = listOf(
        "$sawano/2023 - V/01 - a.m4a", "$sawano/2017 - 2V-ALK/CD 1/01 - b.m4a", "$sawano/Singles/2026 - PROVANT/01 - PROVANT - x.m4a",
        "$sawano/LOSTandFOUND - SennaRin, Hiroyuki Sawano.m4a", "$sawano/Proyectos paralelos/Otro/2020 - V/01 - c.m4a", "$sawano/2010 - UNICORN/01 - d.m4a",
    )

    @Test
    fun `the release's folder, whichever way the library has it`() {
        val r = LibraryFiling.releaseFolders(sawano, files)
        assertEquals(listOf("$sawano/2023 - V", "$sawano/2017 - 2V-ALK", "$sawano/Singles/2026 - PROVANT", "$sawano/2010 - UNICORN"), r)
        assertEquals(Found.One("$sawano/2023 - V"), LibraryFiling.releaseFolder(r, Release("V", 2023, false)))
        assertEquals(Found.One("$sawano/Singles/2026 - PROVANT"), LibraryFiling.releaseFolder(r, Release("PROVANT", 2026, true)))
        assertEquals(Found.None, LibraryFiling.releaseFolder(r, Release("UN-APEX", 2026, true)))
        // A single years before the album of its name.
        assertEquals(Found.None, LibraryFiling.releaseFolder(r, Release("UNICORN", 2014, true)))
    }

    @Test
    fun `a new release is kept as the artist's others are, and named like them`() {
        val dirs = listOf("$sawano/Singles", "$sawano/2023 - V")
        val single = Release("UN-APEX", 2026, true)
        assertEquals("$sawano/Singles/2026 - UN-APEX", LibraryFiling.newReleaseFolder(sawano, dirs, single))
        assertEquals("$sawano/2026 - Tribute to Khaos", LibraryFiling.newReleaseFolder(sawano, dirs, Release("Tribute to Khaos", 2026, false)))
        assertEquals("Ken/2026 - UN-APEX", LibraryFiling.newReleaseFolder("Ken", listOf("Ken/2020 - a"), single))
        assertEquals("01 - UN-APEX - Hiroyuki Sawano, HYDE - UN-APEX - 2026.m4a", LibraryFiling.fileName(1, "UN-APEX", "Hiroyuki Sawano, HYDE", single, "m4a"))
        assertEquals("AC_DC", LibraryFiling.clean("AC/DC.", 100))
        assertTrue(LibraryFiling.fileName(1, "長".repeat(200), "長".repeat(200), Release("長".repeat(200), 2026, false), "m4a").toByteArray().size <= 250)
    }

    @Test
    fun `a new name fits as the Mac's drive writes it, with its marks apart`() {
        val bytes = com.music.bitchord.data.text.FileNameBytes
        assertEquals(6, bytes.of("ガ"))
        for (c in listOf("ガ", "é", "각", "長")) {
            val name = LibraryFiling.fileName(1, c.repeat(200), c.repeat(200), Release(c.repeat(200), 2026, false), "flac")
            assertTrue(name, java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD).toByteArray().size <= 250)
        }
        assertEquals("ガガ", bytes.fit("ガガガ", 17))
        assertEquals("one that fits is left as it is", "ガ é", bytes.fit("ガ é", 250))
    }

    @Test
    fun `the song itself in the folder under another number, but not its instrumental`() {
        val here = listOf("$sawano/Singles/2026 - UN-APEX/02 - UN-APEX (Instrumental) - S - UN-APEX - 2026.m4a")
        assertNull(LibraryFiling.sameSong("UN-APEX", here))
        assertEquals("a/03 - UN-APEX - S - 2026.alias", LibraryFiling.sameSong("Un-Apex", here + "a/03 - UN-APEX - S - 2026.alias"))
    }

    @Test
    fun `the assistant only ever picks a folder it was given, and only when sure`() {
        fun say(folder: String?, sure: Double) = FilingAssistant.answer(folder, sure, folders)
        assertEquals(sawano, say(sawano, 0.95)?.path)
        assertNull(say("Hiroyuki Sawano", 0.95))
        assertNull(say(sawano, 0.4))
        val none = say(null, 0.9)
        assertTrue(none != null && none.path == null)
    }

    @Test
    fun `a folder under another name needs a second look that is surer`() {
        // «イデア», Tsukiko Amano: said to go in VAGRANCY, another artist's circle.
        assertEquals(true, FilingAssistant.sure(true, 0.9))
        assertNull(FilingAssistant.sure(true, 0.7))
        assertEquals(false, FilingAssistant.sure(false, 0.8))
        assertNull(FilingAssistant.sure(null, 0.95))
        assertNull(FilingAssistant.sure(true, Double.NaN))
    }

    @Test
    fun `a series' song goes among its singles, by its own name`() {
        val dirs = listOf("Naruto/Openings", "Naruto/Singles")
        val album = Release("Kaze Album", 2014, single = false)
        assertEquals("Naruto/Singles/2014 - Kaze (風) - Yamazaru", LibraryFiling.seriesFolder("Naruto", dirs, "openings", "Kaze (風)", "Yamazaru", album))
        assertEquals("Naruto/2014 - Kaze Album", LibraryFiling.seriesFolder("Naruto", dirs, "album", "Kaze (風)", "Yamazaru", album))
    }

    @Test
    fun `the same sound at 44,1 and 48 kHz is the same recording`() {
        fun sound(rate: Double, seed: Int): FloatArray {
            // A new chord every fifth of a second, 40 s of it.
            val r = java.util.Random(seed.toLong())
            val notes = List(200) { DoubleArray(6) { 300 + r.nextDouble() * 1700 } }
            return FloatArray((40 * rate).toInt()) { i -> val t = i / rate; notes[(t * 5).toInt().coerceAtMost(199)].sumOf { kotlin.math.sin(2 * Math.PI * it * t) }.toFloat() }
        }
        fun print(rate: Double, seed: Int) = AudioCheck.fingerprint(AudioCheck.atRate(sound(rate, seed), rate, AudioCheck.PRINT_RATE), AudioCheck.PRINT_RATE)
        val mine = print(44_100.0 / 8, 1)
        assertTrue(AudioCheck.bestBer(mine, print(6_000.0, 1))!! < AudioCheck.REPLACE_BELOW)
        assertTrue(AudioCheck.bestBer(mine, print(6_000.0, 2))!! > AudioCheck.SAME_BELOW)
        // As it was.
        assertTrue(AudioCheck.bestBer(mine, AudioCheck.fingerprint(sound(6_000.0, 1), 6_000.0))!! > AudioCheck.SAME_BELOW)
    }

    @Test
    fun `a karaoke is neither the song nor another one`() {
        // Measured on the library: the same recording, its karaoke, a live take.
        assertFalse(LibraryQuality.isUnsure(0.12))
        assertTrue(LibraryQuality.isUnsure(0.23))
        assertTrue(LibraryQuality.isUnsure(0.32))
        assertFalse(LibraryQuality.isUnsure(0.45))
    }

    @Test
    fun `an album of a series page is not asked of YouTube Music`() {
        assertEquals(null, LibraryFiling.youtubeAlbum("series:anime/hack#album/rel:0593372020d9"))
        assertEquals("MPREb_abc", LibraryFiling.youtubeAlbum("MPREb_abc"))
        assertEquals(null, LibraryFiling.youtubeAlbum(null))
    }
}
