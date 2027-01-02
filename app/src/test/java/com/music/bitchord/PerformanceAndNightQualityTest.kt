package com.music.bitchord

import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.webdav.LibraryQuality
import com.music.bitchord.data.webdav.PcloudAlbums
import com.music.bitchord.data.webdav.PcloudApiBridge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class PerformanceAndNightQualityTest {

    @Test
    fun `LibraryQuality recognizes AAC and M4A alongside MP3 and lossless`() {
        assertTrue(LibraryQuality.isKeepable("01 - Song.m4a"))
        assertTrue(LibraryQuality.isKeepable("02 - Song.aac"))
        assertTrue(LibraryQuality.isKeepable("03 - Song.mp3"))
        assertTrue(LibraryQuality.isKeepable("04 - Song.flac"))
        assertFalse(LibraryQuality.isKeepable("05 - Song.opus"))
        assertFalse(LibraryQuality.isKeepable("06 - Song.webm"))
    }

    @Test
    fun `LibraryQuality isFinal accepts high-bitrate M4A AAC MP3 and lossless`() {
        assertTrue(LibraryQuality.isFinal("M4A · 320 kbps (your library)"))
        assertTrue(LibraryQuality.isFinal("AAC · 256 kbps (your library)"))
        assertTrue(LibraryQuality.isFinal("MP3 · 320 kbps (your library)"))
        assertTrue(LibraryQuality.isFinal("FLAC · lossless (your library)"))
        assertFalse(LibraryQuality.isFinal("M4A · 128 kbps"))
        assertFalse(LibraryQuality.isFinal("MP3 · 128 kbps"))
        assertFalse(LibraryQuality.isFinal("OPUS · 131 kbps"))
        assertFalse(LibraryQuality.isFinal(null))
    }

    @Test
    fun `trackLinks immediately rejects non-YouTube IDs without network call`() = runBlocking {
        val result = YtMusicRepository.trackLinks("webdav:https://ewebdav.pcloud.com/Biblioteca/foo.mp3")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun `soft cache clear hooks reset counts to zero`() {
        OwnFileMatcher.clearKeyCache()
        OwnLibrary.clearPersonMemo()
        PcloudApiBridge.clearListingCache()
        PcloudAlbums.clearSearchCache()
        assertEquals(0, OwnFileMatcher.keyCacheSize())
        assertEquals(0, OwnLibrary.personMemoSize())
        assertEquals(0, PcloudApiBridge.listingCacheSize())
        assertEquals(0, PcloudAlbums.searchCacheSize())
    }

    @Test
    fun `SourceRegistry async init latch unblocks awaitInit cleanly`() {
        SourceRegistry.beginAsyncInit()
        val unblocked = AtomicBoolean(false)
        val waiter = Thread {
            SourceRegistry.awaitInit()
            unblocked.set(true)
        }
        waiter.start()
        Thread.sleep(50)
        assertFalse(unblocked.get())
        SourceRegistry.finishAsyncInit()
        waiter.join(2_000)
        assertTrue(unblocked.get())
    }
}
