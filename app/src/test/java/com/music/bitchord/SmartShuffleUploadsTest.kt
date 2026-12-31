package com.music.bitchord

import com.music.bitchord.data.innertube.UploadedTracks
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.withoutUploads
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** BitChord Audio: smart shuffle never suggests a file uploaded to YouTube Music. */
class SmartShuffleUploadsTest {

    @After
    fun reset() = UploadedTracks.clear()

    private fun song(id: String, title: String) = Song(videoId = id, title = title, artist = "Someone", thumbnailUrl = null)

    @Test
    fun `uploads are left out by what they are, not by their names`() {
        UploadedTracks.mark("markedByYouTube")
        val songs = listOf(
            song("listedUpload", "Makenaide"),
            song("markedByYouTube", "Obsession"),
            song("release", "opening.mp3"),
        )
        assertEquals(listOf("release"), withoutUploads(songs, setOf("listedUpload")).map { it.videoId })
    }
}
