package com.music.bitchord

import com.music.bitchord.data.edits.MetadataEdits
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.OwnFileMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DubMetadataSeparationTest {

    private fun song(id: String, title: String, artist: String, album: String? = null, duration: String? = null) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
        albumName = album,
        fromAutoplay = false,
    )

    @Test
    fun `dubTags detects dubs and dialects while ignoring subtitles and plain Spanish songs`() {
        assertEquals(setOf("dub:es-es"), OwnFileMatcher.dubTags("One Piece - Ending 6 (Castellano) 4K"))
        assertEquals(setOf("dub:es-la"), OwnFileMatcher.dubTags("One Piece - Ending 6 (Latino)"))
        assertEquals(setOf("dub:es", "dub:fandub"), OwnFileMatcher.dubTags("Hanamori no oka (Spanish Fandub)"))
        assertEquals(setOf("dub:es"), OwnFileMatcher.dubTags("Fish", "One Piece/Canciones en español/Fish.m4a"))
        assertEquals(setOf("dub:en"), OwnFileMatcher.dubTags("Opening 1 (English Ver.)"))

        // Subtitled videos are NOT dubs.
        assertTrue(OwnFileMatcher.dubTags("Younha - Houki Boshi sub español").isEmpty())
        assertTrue(OwnFileMatcher.dubTags("Sekai Tsunagare (sub español y Romaji)").isEmpty())
        assertTrue(OwnFileMatcher.dubTags("Song (subtitulado al castellano)").isEmpty())

        // Plain Spanish songs and compilations are NOT dubs.
        assertTrue(OwnFileMatcher.dubTags("En qué estrella estará", "He perdido los zapatos").isEmpty())
        assertTrue(OwnFileMatcher.dubTags("Song", "80s en España").isEmpty())
        assertTrue(OwnFileMatcher.dubTags("Song", "Rock en Español").isEmpty())
    }

    @Test
    fun `sameRecording separates dubbed versions from originals and across dialects`() {
        assertFalse(
            OwnFileMatcher.sameRecording(
                "One Piece - Ending 6 (Castellano) 4K", null, 70,
                "Fish", "Fish", 70,
            ),
        )
        assertFalse(
            OwnFileMatcher.sameRecording(
                "Song (Castellano)", null, 90,
                "Song (Latino)", null, 90,
            ),
        )
        assertFalse(
            OwnFileMatcher.sameRecording(
                "Fish", "One Piece/Canciones en español/Fish.m4a", 210,
                "Fish", "Fish", 210,
            ),
        )
        assertTrue(
            OwnFileMatcher.sameRecording(
                "Houki Boshi (sub español)", "Single", 200,
                "Houki Boshi", "Single", 200,
            ),
        )
    }

    @Test
    fun `MetadataEdits rejects and purges edits that erase dub markers while keeping legitimate ones`() {
        val dubVideo = song(
            id = "test_dub_vid",
            title = "One Piece - Ending 6 (Castellano) 4K",
            artist = "Test Channel",
            album = null,
            duration = "1:10",
        )
        val poisoningEdit = MetadataEdits.Edit(
            title = "Original Song",
            artist = "Original JP Band",
            album = "Original JP Single",
        )
        val properDubEdit = MetadataEdits.Edit(
            title = "Ending 6 (TV Size · Castellano)",
            artist = "Series (Castellano)",
            album = "Series — Canciones en español",
        )

        assertTrue(MetadataEdits.isDubErasingEdit(dubVideo, poisoningEdit))
        assertFalse(MetadataEdits.isDubErasingEdit(dubVideo, properDubEdit))

        // Normal Spanish or subtitled songs are never flagged.
        val normalSpanish = song("test_es_norm", "En qué estrella estará", "Test Band", "Album")
        assertFalse(MetadataEdits.isDubErasingEdit(normalSpanish, MetadataEdits.Edit(title = "En qué estrella estará", artist = "Test Band", album = "Album")))
        val subtitled = song("test_sub_vid", "Track (sub español)", "JP Artist")
        assertFalse(MetadataEdits.isDubErasingEdit(subtitled, MetadataEdits.Edit(title = "Track", artist = "JP Artist", album = "JP Album")))

        // Simulate a previously poisoned stored edit: get() hides it and purgePoisonedDubEdits() deletes it.
        MetadataEdits.set(listOf(dubVideo), poisoningEdit, replace = true)
        assertNull(MetadataEdits.get(dubVideo))
        assertEquals(1, MetadataEdits.purgePoisonedDubEdits(listOf(dubVideo)))
        assertEquals(0, MetadataEdits.purgePoisonedDubEdits(listOf(dubVideo)))

        // Proper dub edit is preserved and returned.
        MetadataEdits.set(listOf(dubVideo), properDubEdit, replace = true)
        assertNotNull(MetadataEdits.get(dubVideo))
        assertEquals("Ending 6 (TV Size · Castellano)", MetadataEdits.get(dubVideo)?.title)
        MetadataEdits.clear(listOf(dubVideo))
    }
}
