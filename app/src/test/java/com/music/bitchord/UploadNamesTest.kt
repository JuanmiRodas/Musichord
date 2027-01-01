package com.music.bitchord

import com.music.bitchord.data.cleanup.CleanNow
import com.music.bitchord.data.cleanup.UploadNames
import com.music.bitchord.data.edits.MetadataEdits
import com.music.bitchord.data.library.LibraryFiling
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.Upload
import com.music.bitchord.data.model.UploadCredits
import com.music.bitchord.data.sources.OwnFileMatcher
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: when the assistant's answer about a channel's upload is taken without asking you. */
class UploadNamesTest {
    private val fanEdit = Upload("One Piece - Ending 01 (Castellano) (Versión Larga)", "Desierto La Espada")
    private val about = "Primer ending de One Piece emitido durante los episodios 1 - 30 con la canción \"Memories\" (メモリーズ) " +
        "interpretada en español por Diana Torres. Versión larga recreada a partir de la canción original japonesa."
    private val quote = "interpretada en español por Diana Torres"

    private fun says(title: String, artist: String, confidence: Double = 0.95) =
        CleanNow.Proposal(title, artist, null, artist, null, null, null, false, null, null, confidence)

    private fun sure(p: CleanNow.Proposal, up: Upload = fanEdit, text: String? = about, words: String = quote, elsewhere: Boolean = false) =
        UploadNames.sure(p, up, text, words, elsewhere)

    @Test
    fun `who the description says sings it is taken`() {
        assertTrue(sure(says("Memories (Castellano)", "Diana Torres")))
        assertTrue(sure(says("Memories (メモリーズ) (Castellano)", "Diana Torres")))
    }

    @Test
    fun `a name the video doesn't say is left for you`() {
        assertFalse(sure(says("Memories", "Maki Otsuki")))
        assertFalse("words it doesn't have", sure(says("Memories", "Maki Otsuki"), words = "cantada por Maki Otsuki"))
        assertFalse("no words at all", sure(says("Memories", "Diana Torres"), words = ""))
        assertFalse("not sure itself", sure(says("Memories", "Diana Torres", 0.6)))
        assertFalse("nobody", sure(says("Memories", "")))
        assertFalse(sure(says("Memories", UploadCredits.NO_ARTIST)))
    }

    @Test
    fun `the channel is never taken for the artist by itself`() {
        assertFalse(sure(says("Memories", "Desierto La Espada"), text = "$about Canta Desierto La Espada", words = "Canta Desierto La Espada"))
    }

    @Test
    fun `the stores know the original, not a dub of it`() {
        assertFalse(sure(says("Memories", "Maki Otsuki"), Upload("Memories - One Piece (Castellano)", "x"), null, "", elsewhere = true))
        assertTrue(sure(says("Memories", "Maki Otsuki"), Upload("One Piece ED 1 - Memories", "x"), null, "", elsewhere = true))
        assertFalse("its title names no song", sure(says("Memories", "Maki Otsuki"), Upload("One Piece ED 1", "x"), null, "", elsewhere = true))
    }

    @Test
    fun `a dub keeps its language`() {
        assertEquals("Memories (Castellano)", UploadNames.withDub("Memories", fanEdit.title))
        assertEquals("Memories (Español)", UploadNames.withDub("Memories (Español)", fanEdit.title))
        assertEquals("Memories", UploadNames.withDub("Memories", "One Piece ED 1 (Full)"))
    }

    @Test
    fun `two uploads with the same title and nobody's name don't share their names`() {
        fun upload(id: String) = UploadCredits.credited(Song(videoId = id, title = "Ending 1", artist = "", thumbnailUrl = null), "A channel")
        MetadataEdits.set(listOf(upload("aaaaaaaaaaa")), MetadataEdits.Edit(title = "Memories", artist = "Maki Otsuki"))
        assertEquals("Maki Otsuki", MetadataEdits.applied(upload("aaaaaaaaaaa"))?.artist)
        assertNull(MetadataEdits.applied(upload("bbbbbbbbbbb")))
    }

    @Test
    fun `a dub goes with the series' other dubs`() {
        val dirs = listOf("One Piece/Singles", "One Piece/Canciones en español", "One Piece/Openings")
        val tags = OwnFileMatcher.dubTags("Memories (Castellano)")
        assertEquals("One Piece/Canciones en español", LibraryFiling.dubsFolder("One Piece", dirs, tags))
        assertEquals("en español", LibraryFiling.inLanguage("One Piece/Canciones en español"))
        assertNull(LibraryFiling.dubsFolder("One Piece", dirs, emptySet()))
        assertNull(LibraryFiling.dubsFolder("Naruto", dirs, tags))
    }

    @Test
    fun `a song isn't asked about for ever`() {
        val hour = 3_600_000L
        assertEquals(listOf(1L, 2L, 4L), (1..3).map { UploadNames.rest(it) / hour })
        assertEquals("a week at most", 168L, UploadNames.rest(50) / hour)
        assertTrue(UploadNames.due(null, 0))
        assertFalse("not before its time", UploadNames.due(JSONObject("""{"tries":1,"next":10}"""), 9))
        assertTrue(UploadNames.due(JSONObject("""{"tries":1,"next":10}"""), 10))
        assertFalse("three answers", UploadNames.due(JSONObject("""{"tries":3}"""), Long.MAX_VALUE))
        assertFalse("a video taken down", UploadNames.due(JSONObject("""{"misses":12}"""), Long.MAX_VALUE))
    }

    @Test
    fun `the songs to choose from have a title and an artist, once each`() {
        val a = org.json.JSONArray("""[{"title":"Memories","artist":"Diana Torres","why":"fan"},{"title":"Memories","artist":null},{"artist":"X"},{"title":"memories","artist":"Diana torres"}]""")
        val all = CleanNow.Option.listOf(a)
        assertEquals(2, all.size)
        assertEquals(listOf("Diana Torres"), CleanNow.Option.distinct(all + CleanNow.Option("T", UploadCredits.NO_ARTIST)).map { it.artist })
    }

    @Test
    fun `a proposal is kept whole, and an unknown artist stays empty`() {
        val p = CleanNow.Proposal("T", "A", "L", "A", "2001", "3", "One Piece — ending 1", true, null, "r", 0.5)
        assertEquals(p, CleanNow.Proposal.from(JSONObject(p.toJson().toString())))
        assertEquals("", CleanNow.Proposal.from(JSONObject("""{"title":"T","artist":null}"""))?.artist)
    }
}
