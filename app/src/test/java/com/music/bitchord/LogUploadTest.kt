package com.music.bitchord

import com.music.bitchord.data.LogUpload
import org.junit.Assert.assertEquals
import org.junit.Test

class LogUploadTest {
    @Test
    fun `the longer the log the less often it goes`() {
        assertEquals(2, LogUpload.waitAfter(0) / 60_000)
        assertEquals(2, LogUpload.waitAfter(60_000) / 60_000)
        assertEquals(10, LogUpload.waitAfter(230_000) / 60_000)
        assertEquals(15, LogUpload.waitAfter(660_000) / 60_000)
    }
}
