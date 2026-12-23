package com.music.bitchord.data.webdav

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** BitChord Audio: a folder of pCloud listed whole, in one request. */
class PcloudTreeTest {
    @BeforeTest fun setUp() { PcloudApiBridge.oauthToken = "auth:t"; PcloudApiBridge.oauthApi = "eapi.pcloud.com" }
    @AfterTest fun tearDown() { PcloudApiBridge.oauthToken = null; PcloudApiBridge.oauthApi = null }

    private val asked = ArrayList<String>()

    private fun list(depth: String): String {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain -> PcloudApiBridge.answer(chain, chain.request())!! }
            .addInterceptor { chain ->
                asked += chain.request().url.toString()
                val body = """{"result":0,"metadata":{"name":"A","isfolder":true,"contents":[{"name":"B & C","isfolder":true,"created":"Wed, 23 Dec 2026 08:18:11 +0000","contents":[{"name":"1.mp3","isfolder":false,"size":5}]}]}}"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody("application/json".toMediaType())).build()
            }.build()
        val request = Request.Builder().url("https://ewebdav.pcloud.com/A/").header("Depth", depth).method("PROPFIND", null).build()
        return client.newCall(request).execute().use { it.body!!.string() }
    }

    @Test
    fun `every level comes with its own address and date`() {
        val xml = list("infinity")
        assertTrue("recursive=1" in asked.single())
        assertEquals(listOf("/A/", "/A/B%20%26%20C/", "/A/B%20%26%20C/1.mp3"), Regex("<D:href>(.*?)</D:href>").findAll(xml).map { it.groupValues[1] }.toList())
        assertTrue("<D:creationdate>Wed, 23 Dec 2026 08:18:11 +0000</D:creationdate>" in xml)
    }

    @Test
    fun `one level is still one level`() {
        val xml = list("1")
        assertTrue("recursive" !in asked.single())
        assertEquals(2, Regex("<D:href>").findAll(xml).count())
    }
}
