package com.music.bitchord.data.webdav

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** BitChord Audio: whether pCloud's history says the music has to be listed again. */
class PcloudChangesTest {
    @BeforeTest fun setUp() { PcloudApiBridge.oauthToken = "auth:t"; PcloudApiBridge.oauthApi = "eapi.pcloud.com" }
    @AfterTest fun tearDown() { PcloudApiBridge.oauthToken = null; PcloudApiBridge.oauthApi = null }

    private fun client(answer: (String) -> String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(answer(chain.request().url.toString()).toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun event(kind: String, name: String) = """{"event":"$kind","metadata":{"name":"$name"}}"""
    private fun diff(vararg e: String) = client { """{"result":0,"diffid":20,"entries":[${e.joinToString()}]}""" }

    @Test fun `first time only asks where the history is`() {
        assertEquals(PcloudApiBridge.Changes(7, false), PcloudApiBridge.changes(client { url ->
            check("last=0" in url)
            """{"result":0,"diffid":7,"entries":[]}"""
        }, null))
    }

    @Test fun `the app's own files don't count`() {
        assertEquals(false, PcloudApiBridge.changes(diff(event("modifyfile", "sync.json"), event("createfile", "a.log"), """{"event":"modifyuserinfo"}"""), 10)?.music)
    }

    @Test fun `music, lyrics, folders and a reset do`() {
        for (e in listOf(event("createfile", "01 - Song.flac"), event("deletefile", "x.lrc"), event("createfolder", "Album"), """{"event":"reset"}"""))
            assertEquals(true, PcloudApiBridge.changes(diff(e), 10)?.music, e)
    }

    @Test fun `no answer means unknown`() {
        assertNull(PcloudApiBridge.changes(client { """{"result":2000,"error":"Log in failed."}""" }, 10))
        assertNull(PcloudApiBridge.changes(client { "<html>" }, 10))
    }
}
