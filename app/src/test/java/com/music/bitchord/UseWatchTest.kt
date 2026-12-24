package com.music.bitchord

import com.music.bitchord.data.DataUse
import com.music.bitchord.data.FrameWatch
import com.music.bitchord.data.JobCost
import com.music.bitchord.data.UseWatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BitChord Audio: what the log says each job, screen and service used. */
class UseWatchTest {

    @After fun noClock() { JobCost.clock = null }

    @Test fun `each job answers for its own work, not for its waits nor for another's`() = runBlocking {
        // Not on Android's list of classes, so asked for by name.
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val time = Class.forName("java.lang.management.ThreadMXBean").getMethod("getCurrentThreadCpuTime")
        val clock = { time.invoke(bean) as Long }
        JobCost.clock = clock
        JobCost.take()
        fun work(ms: Long) { val end = clock() + ms * 1_000_000; while (clock() < end) Unit }
        val a = CoroutineScope(Dispatchers.Default + JobCost("a")).launch { repeat(5) { work(20); delay(30) } }
        val b = CoroutineScope(Dispatchers.Default + JobCost("b")).launch {
            work(50)
            // Another job's work done inside: that job's.
            withContext(JobCost("c")) { work(100) }
            work(50)
        }
        joinAll(a, b)
        val got = JobCost.take().toMap()
        assertTrue("$got", got.getValue("a") in 95..160)
        assertTrue("$got", got.getValue("b") in 95..160)
        assertTrue("$got", got.getValue("c") in 95..160)
        assertTrue(JobCost.take().isEmpty())
    }

    @Test fun `what a service sends is counted once and arrives whole`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().body("x".repeat(70_000)).build())
            server.start()
            DataUse.take()
            val client = OkHttpClient.Builder().addNetworkInterceptor(DataUse.interceptor).build()
            val got = client.newCall(Request.Builder().url(server.url("/a")).build()).execute().use { it.body.string() }
            assertEquals(70_000, got.length)
            val used = DataUse.take().single()
            assertEquals(70_000L, used.bytes)
            assertEquals(1L, used.requests)
        }
    }

    @Test fun `services go by their name, and an own server by none`() {
        assertEquals("YouTube audio and video", DataUse.serviceOf("rr3---sn-abc.googlevideo.com"))
        assertEquals("pCloud", DataUse.serviceOf("p-def4.pcloud.com"))
        assertEquals("musicbrainz.org", DataUse.serviceOf("musicbrainz.org"))
        assertEquals("example.co.uk", DataUse.serviceOf("api.example.co.uk"))
        assertEquals("an own server", DataUse.serviceOf("192.168.1.20"))
        assertEquals("an own server", DataUse.serviceOf("my-mac"))
    }

    @Test fun `threads by what they do`() {
        assertEquals("background jobs", UseWatch.kindOf("DefaultDispatch"))
        assertEquals("drawing", UseWatch.kindOf("RenderThread"))
        assertEquals("playback", UseWatch.kindOf("ExoPlayer:Playb"))
        assertEquals("pool-thread", UseWatch.kindOf("pool-12-thread-3".replace("-12", "")))
    }

    @Test fun `late and frozen frames`() {
        val f = FrameWatch.Frames()
        repeat(98) { f.add(5_000_000, 8_300_000) }
        f.add(40_000_000, 8_300_000)
        f.add(900_000_000, 8_300_000)
        assertEquals("100 frames, 2 late (2.0%), worst 900 ms, 1 frozen", f.toString())
        assertEquals("nothing drawn", FrameWatch.Frames().toString())
        assertNull(FrameWatch.name())
    }
}
