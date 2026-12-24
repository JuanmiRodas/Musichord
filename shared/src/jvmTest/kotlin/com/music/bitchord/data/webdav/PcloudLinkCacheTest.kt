package com.music.bitchord.data.webdav

import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class PcloudLinkCacheTest {

    @AfterTest
    fun tearDown() {
        PcloudApiBridge.oauthToken = null
        PcloudApiBridge.oauthApi = null
    }

    private fun fakeChain(handler: (Request) -> Response): Interceptor.Chain = object : Interceptor.Chain {
        private val req = Request.Builder().url("https://ewebdav.pcloud.com/Music/song.flac").build()
        override fun request(): Request = req
        override fun proceed(request: Request): Response = handler(request)
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 10_000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 10_000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 10_000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    private fun jsonResponse(request: Request, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    @Test
    fun `reuses cached pCloud storage link across Range requests and retries on 410 expiry`() {
        PcloudApiBridge.oauthToken = "test-token"
        PcloudApiBridge.oauthApi = "eapi.pcloud.com"

        var getFileLinkCalls = 0
        var storageCalls = 0
        var failStorageOnce = false

        val chain = fakeChain { req ->
            val url = req.url.toString()
            when {
                url.contains("/getfilelink?") -> {
                    getFileLinkCalls++
                    jsonResponse(
                        req,
                        """{"result":0,"hosts":["e-pcloud.example"],"path":"/dl/v$getFileLinkCalls/song.flac"}""",
                    )
                }
                url.startsWith("https://e-pcloud.example/dl/") -> {
                    storageCalls++
                    if (failStorageOnce) {
                        failStorageOnce = false
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(410)
                            .message("Gone")
                            .body("".toResponseBody("text/plain".toMediaType()))
                            .build()
                    } else {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(206)
                            .message("Partial Content")
                            .body("audio-bytes".toResponseBody("audio/flac".toMediaType()))
                            .build()
                    }
                }
                else -> error("Unexpected request: $url")
            }
        }

        val r1 = Request.Builder()
            .url("https://ewebdav.pcloud.com/Music/cache-test-song.flac")
            .header("Range", "bytes=0-1023")
            .build()
        val resp1 = PcloudApiBridge.answer(chain, r1)
        assertNotNull(resp1)
        assertEquals(206, resp1.code)
        assertEquals(1, getFileLinkCalls)

        // Second Range request for the same file reuses the cached storage link (no extra getfilelink).
        val r2 = Request.Builder()
            .url("https://ewebdav.pcloud.com/Music/cache-test-song.flac")
            .header("Range", "bytes=1024-2047")
            .build()
        val resp2 = PcloudApiBridge.answer(chain, r2)
        assertNotNull(resp2)
        assertEquals(206, resp2.code)
        assertEquals(1, getFileLinkCalls)

        // When the cached storage URL returns 410 Gone, it evicts and fetches a fresh link automatically.
        failStorageOnce = true
        val resp3 = PcloudApiBridge.answer(chain, r2)
        assertNotNull(resp3)
        assertEquals(206, resp3.code)
        assertEquals(2, getFileLinkCalls)
        assertEquals(4, storageCalls)
    }

    /** BitChord Audio: files under a path that another file takes: each listing says its contents' hash. */
    private fun replacedFile(path: String, listAgain: Boolean): Pair<String, String> {
        PcloudApiBridge.oauthToken = "test-token"
        PcloudApiBridge.oauthApi = "eapi.pcloud.com"
        var now = 1
        val chain = fakeChain { req ->
            val url = req.url.toString()
            when {
                url.contains("/getfilelink?") -> jsonResponse(req, """{"result":0,"hash":$now,"hosts":["e-pcloud.example"],"path":"/v$now"}""")
                url.contains("/listfolder?") -> jsonResponse(
                    req,
                    """{"result":0,"metadata":{"name":"f","isfolder":true,"contents":[{"name":"${path.substringAfterLast('/')}","isfolder":false,"size":5,"hash":$now}]}}""",
                )
                // An old link still answers, with the old contents.
                else -> jsonResponse(req, req.url.encodedPath)
            }
        }
        fun read() = PcloudApiBridge.answer(chain, Request.Builder().url("https://ewebdav.pcloud.com$path").build())!!.body.string()
        fun list() = PcloudApiBridge.answer(chain, Request.Builder().url("https://ewebdav.pcloud.com${path.substringBeforeLast('/')}/").method("PROPFIND", null).build())
        list()
        val first = read()
        now = 2
        if (listAgain) list()
        return first to read()
    }

    @Test
    fun `a file replaced by another is read anew once its folder is listed`() =
        assertEquals("/v1" to "/v2", replacedFile("/Music/replaced.flac", listAgain = true))

    @Test
    fun `what the Mac publishes is never read through an old link`() =
        assertEquals("/v1" to "/v2", replacedFile("/Lib/.bitchord-library/catalog/page.json", listAgain = false))
}
