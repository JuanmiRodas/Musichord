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

    private val tree = """{"result":0,"metadata":{"name":"Biblioteca","folderid":1,"contents":[
        {"name":".bitchord-library","folderid":2,"contents":[{"name":"covers","folderid":3}]},
        {"name":"Madonna","folderid":4,"contents":[{"name":"2005 - Confessions","folderid":5},{"name":"Live","folderid":6}]}]}}"""

    private fun places(vararg e: String) = PcloudApiBridge.changes(client { url ->
        if ("listfolder" in url) tree else """{"result":0,"diffid":20,"entries":[${e.joinToString()}]}"""
    }, 10, "Biblioteca")

    private fun file(kind: String, folder: Int, size: Int = 9) = """{"event":"$kind","metadata":{"name":"a.m4a","parentfolderid":$folder,"size":$size}}"""
    private fun folder(kind: String, id: Int) = """{"event":"$kind","metadata":{"name":"X","parentfolderid":1,"folderid":$id}}"""

    @Test fun `only the folders that changed are looked at`() {
        assertEquals(setOf("Madonna/2005 - Confessions"), places(file("createfile", 5))?.places?.look)
        assertEquals(setOf(9L), places(file("createfile", 5))?.places?.sizes)
        // One inside another is listed with it.
        assertEquals(setOf("Madonna"), places(file("deletefile", 4), folder("modifyfolder", 6))?.places?.look)
    }

    @Test fun `what happens outside the library or in its hidden folder isn't looked at`() {
        val p = places(file("createfile", 77), file("createfile", 3), folder("deletefolder", 88))?.places
        assertEquals(emptySet(), p?.look)
        assertEquals(setOf("Madonna", "Madonna/2005 - Confessions", "Madonna/Live"), p?.all)
    }

    @Test fun `a reset or a file loose in the library can't be told where`() {
        assertEquals(PcloudApiBridge.Changes(20, true), places("""{"event":"reset"}"""))
        assertEquals(PcloudApiBridge.Changes(20, true), places(file("createfile", 1)))
    }
}
