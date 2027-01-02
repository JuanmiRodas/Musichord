package com.music.bitchord

import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.OwnLibrary
import com.music.bitchord.data.sources.JapaneseReading
import com.music.bitchord.data.sources.OwnFileMatcher
import org.junit.Assert.assertEquals
import org.junit.Test

class Block4MemoryReleaseTest {
    @Test
    fun releaseHooksClearCachesSafely() {
        // Warm string memos
        OwnFileMatcher.hasCjk("山下達郎")
        OwnFileMatcher.isLiveRelease("Live at Budokan")
        JapaneseReading.soundKey("Toukyou")
        OwnLibrary.samePerson("Alpha", "Beta")

        // Release hooks must not throw and must clear cache sizes cleanly
        OwnFileMatcher.clearKeyCache()
        assertEquals(0, OwnFileMatcher.keyCacheSize())
        OwnLibrary.clearPersonMemo()
        assertEquals(0, OwnLibrary.personMemoSize())
        OwnLibrary.releaseArtistIndex()
        JapaneseReading.releaseMemory()
        AlbumAppearances.releaseCache()
    }
}
