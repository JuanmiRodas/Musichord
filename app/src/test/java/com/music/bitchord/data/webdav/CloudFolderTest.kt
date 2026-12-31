package com.music.bitchord.data.webdav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CloudFolderTest {
    private fun f(path: String, hash: String = "1", modified: Long = 10, size: Long = 5) = FolderCopy.Item(path, size, hash, modified, 1, 1)

    @Test fun `a copy is whole only with every file and the same contents`() {
        val old = listOf(f("sync.json"), f("lyrics/a.lrc"), f("logs/x.log", hash = "9"))
        assertEquals(emptyList<Any>(), FolderCopy.missing(old, old.map { it.copy(modified = 99, fileId = 7) } + f("moved.json")))
        assertEquals(listOf("lyrics/a.lrc", "logs/x.log"), FolderCopy.missing(old, listOf(f("sync.json"), f("logs/x.log", hash = "8"))).map { it.path })
        assertEquals(old, FolderCopy.missing(old, emptyList()))
    }

    @Test fun `only what was written later in the old folder is taken after the change`() {
        val old = listOf(f("a", "1", 50), f("b", "1", 10), f("c", "1", 10), f("d", "1", 90))
        val new = listOf(f("a", "2", 20), f("b", "2", 20), f("d", "1", 20))
        assertEquals(listOf("a", "c"), FolderCopy.late(old, new).map { it.path })
    }

    @Test fun `a folder is made before the ones in it`() {
        assertEquals(listOf("x", "x/y"), FolderCopy.folders(listOf(f("x/y/z"), f("top"))))
    }

    @Test fun `the last two versions are kept, the undated one is the oldest`() {
        val f = "song_dna.json"
        val names = listOf("$f.gz", f, "$f-2027-01-06.gz", "$f-2026-12-30.gz", "song_dna_people.json-2027-01-06.gz", "song_dna_people.json.gz")
        assertEquals(listOf("$f-2027-01-06.gz", "$f-2026-12-30.gz", "$f.gz"), BackupVersions.of(f, names))
        assertEquals(listOf("$f.gz"), BackupVersions.old(f, names))
        assertEquals(emptyList<String>(), BackupVersions.old("song_dna_people.json", names))
        assertEquals("$f-2027-01-06.gz", BackupVersions.name(f, "2027-01-06"))
    }

    @Test fun `every file is listed, and a folder that didn't come whole says so`() {
        fun held(s: String) = PcloudApiBridge.heldIn(Json.parseToJsonElement(s).jsonObject)
        val file = """{"name":"a.lrc","isfolder":false,"size":3,"hash":17922423341444430123,"modified":1700000000,"fileid":4}"""
        val whole = held("""{"folderid":1,"contents":[{"name":"lyrics","isfolder":true,"folderid":2,"contents":[$file]}]}""")!!
        assertEquals("lyrics/a.lrc", whole.single().path)
        assertEquals("17922423341444430123", whole.single().hash)
        assertEquals(2L, whole.single().folder)
        assertNull(held("""{"folderid":1,"contents":[{"name":"lyrics","isfolder":true,"folderid":2}]}"""))
    }
}
