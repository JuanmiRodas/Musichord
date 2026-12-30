package com.music.bitchord

import com.music.bitchord.data.catalog.SeriesEdits
import com.music.bitchord.data.catalog.SeriesLinker
import com.music.bitchord.data.catalog.SeriesLinks
import com.music.bitchord.data.catalog.SeriesLinks.Copy
import com.music.bitchord.data.catalog.SeriesLinks.Tie
import com.music.bitchord.data.catalog.SongSeries
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** BitChord Audio: a song tied to its series, and what it is to the one its page has already. */
class SeriesLinksTest {

    private fun find(own: SongSeries.Copy? = null, listed: String? = null, linked: SongSeries.Copy? = null, recs: Map<String, String> = emptyMap(), paths: Map<String, String> = emptyMap(), folders: Map<String, String> = emptyMap()) =
        runBlocking { SongSeries.find(own, { listed }, { linked }, { recs[it] }, { paths[it] }, { p -> folders.entries.firstOrNull { p.startsWith(it.key) }?.value }) }

    /** A recording has several songs on YouTube Music, and the catalog names one: the others had no series. */
    @Test fun aYouTubeSongTheCatalogDoesNotListIsFoundByItsFile() {
        val file = SongSeries.Copy("8c13", listOf("Serie/Openings/x.m4a", "Artista/x.alias"))
        assertEquals("yawara", find(linked = file, recs = mapOf("8c13" to "yawara")))
        assertEquals("by path", find(linked = file, paths = mapOf("Serie/Openings/x.m4a" to "id2"), recs = mapOf("id2" to "by path")))
        assertEquals("by folder", find(linked = file, folders = mapOf("Serie/" to "by folder")))
        assertNull(find(linked = null, recs = mapOf("8c13" to "yawara")))
    }

    @Test fun whatTheCatalogListsComesBeforeTheLinks() =
        assertEquals("listed", find(listed = "listed", linked = SongSeries.Copy("a", emptyList()), recs = mapOf("a" to "linked")))

    /** Filed under its artist, with an alias in the series' folder. */
    @Test fun aFileInItsArtistsFolderIsFoundByItsOtherPlaces() =
        assertEquals("serie", find(own = SongSeries.Copy("a", listOf("Artista/x.m4a")), linked = SongSeries.Copy("a", listOf("Artista/x.m4a", "Serie/x.alias")), folders = mapOf("Serie/" to "serie")))

    private val original = Copy(listOf("Miracle Girl"), "Mariko Nagai", "Catch Ball", 225)

    @Test fun oneRecordingOnlyWhenEverythingAgrees() {
        assertEquals(Tie.SAME, SeriesLinks.tie(Copy(listOf("Miracle Girl"), "Mariko Nagai", "Golden Best", 224), original))
        // The length not known, another length, a live, a TV cut or another singer: never the same file.
        assertEquals(Tie.VERSION, SeriesLinks.tie(Copy(listOf("Miracle Girl"), "Mariko Nagai", "Catch Ball", null), original))
        assertEquals(Tie.VERSION, SeriesLinks.tie(Copy(listOf("Miracle Girl"), "Mariko Nagai", null, 250), original))
        assertEquals(Tie.VERSION, SeriesLinks.tie(Copy(listOf("Miracle Girl (Live)"), "Mariko Nagai", null, 225), original))
        assertEquals(Tie.VERSION, SeriesLinks.tie(Copy(listOf("Miracle Girl (TV Size)"), "Mariko Nagai", null, 90), original))
        assertEquals(Tie.VERSION, SeriesLinks.tie(Copy(listOf("Miracle Girl"), "Somebody Else", null, 225), original))
        assertEquals(Tie.OTHER, SeriesLinks.tie(Copy(listOf("You and I"), "Mariko Nagai", null, 225), original))
    }

    @Test fun aVersionSaysWhichItIs() {
        fun v(title: String, artist: String = "Mariko Nagai", s: Int? = 225) = SeriesLinks.versionOf(Copy(listOf(title), artist, null, s), original)
        assertEquals("live", v("Miracle Girl (Live)"))
        assertEquals("tv_size", v("Miracle Girl (TV Size)", s = 90))
        assertEquals("tv_size", v("Miracle Girl", s = 90))
        assertEquals("cover", v("Miracle Girl", artist = "Somebody Else"))
        assertNull(v("Miracle Girl", s = 250))
    }

    private fun song(rec: String, file: String? = null, y: String? = null) = JSONObject().put("rec", rec).put("play", if (file != null) "library" else "ytm")
        .also { o -> file?.let { o.put("library", JSONObject().put("path", it)) }; y?.let { o.put("ytm", JSONObject().put("videoId", it)) } }
    private fun entry(song: JSONObject) = JSONObject().put("slot", "OP1").put("show", "s1").put("song", song)

    @Test fun anotherYouTubeCopyIsNamedInTheOneEntry() {
        val now = SeriesLinks.sameRecording(entry(song("bc:1", "a.m4a", "yyyyyyyyyy1")), song("ytm:yyyyyyyyyy2", y = "yyyyyyyyyy2"))
        assertEquals("bc:1", now.getJSONObject("song").getString("rec"))
        assertEquals("yyyyyyyyyy1", now.getJSONObject("song").getJSONObject("ytm").getString("videoId"))
        assertEquals(listOf("yyyyyyyyyy2"), SeriesLinks.otherIds(now.getJSONObject("song")))
        // Again changes nothing.
        assertEquals(now.toString(), SeriesLinks.sameRecording(now, song("ytm:yyyyyyyyyy2", y = "yyyyyyyyyy2")).toString())
    }

    @Test fun aFileOfYoursPlaysInsteadOfYouTubes() {
        val s = SeriesLinks.sameRecording(entry(song("ytm:yyyyyyyyyy1", y = "yyyyyyyyyy1")), song("bc:1", "a.m4a")).getJSONObject("song")
        assertEquals("bc:1", s.getString("rec"))
        assertEquals("library", s.getString("play"))
        assertEquals("yyyyyyyyyy1", s.getJSONObject("ytm").getString("videoId"))
    }

    @Test fun aVersionKeepsItsOwnRecordingAndTheOriginalItsFile() {
        val before = entry(song("bc:1", "a.m4a", "yyyyyyyyyy1"))
        val now = SeriesLinks.withVersion(before, song("bc:2", "live.m4a", "yyyyyyyyyy2"), "live")
        assertEquals(before.getJSONObject("song").toString(), now.getJSONObject("song").toString())
        val v = SeriesLinks.versionsOf(now).single()
        assertEquals("live.m4a", v.getJSONObject("library").getString("path"))
        assertEquals("live", v.getString("version"))
        assertFalse(before.has("versions"))
        assertFalse(SeriesLinks.withoutVersion(now, "bc:2").has("versions"))
    }

    @Test fun labelsAreReadAsPlaces() {
        assertEquals("OP1", SeriesLinker.slotOf("OP"))
        assertEquals("OP2", SeriesLinker.slotOf("op02"))
        assertEquals("ED3", SeriesLinker.slotOf("ED3v2"))
        assertNull(SeriesLinker.slotOf("Theme"))
        assertNull(SeriesLinker.slotOf("OP-SNES"))
        assertEquals("IN", SeriesLinker.slotFrom("insert", 1))
        assertEquals("MAIN", SeriesLinker.slotFrom("theme", 0))
        assertNull(SeriesLinker.slotFrom("other", 1))
        assertEquals("ED2", SeriesLinker.slotFrom("ending", 2))
    }

    @Test fun aSeasonIsSureOnlyByItsName() {
        val two = listOf(SeriesLinker.Season("s1", listOf("Serie")), SeriesLinker.Season("s2", listOf("Serie II", "Serie 2")))
        assertEquals("s2" to true, SeriesLinker.season("SERIE 2", two))
        assertEquals("s1" to false, SeriesLinker.season("Serie Final", two))
        assertEquals(null to true, SeriesLinker.season("x", emptyList()))
    }

    /** A film is found by any of its names; one that only resembles it is said not to be sure, and two are none. */
    @Test fun aFilmIsFoundByItsNames() {
        val films = listOf(listOf("Serie: The Lost Island", "シリーズ 失われた島"), listOf("Serie: The Red Moon"), listOf("Serie: The Red Moon Returns"))
        assertEquals(0 to true, SeriesLinker.film("SERIE The Lost Island", films, loosely = false))
        assertEquals(0 to false, SeriesLinker.film("The Lost Island", films, loosely = true))
        assertNull(SeriesLinker.film("The Lost Island", films, loosely = false))
        assertNull(SeriesLinker.film("The Red Moon", films, loosely = true))
        assertEquals("Ending", SeriesLinker.slotOfFilm("ED1"))
        assertEquals("Movie", SeriesLinker.slotOfFilm("Movie"))
    }

    /** A film's songs say their film in `show`, or only its number in the label. */
    @Test fun aFilmIsWhatItsSongsSayItIs() {
        val byShow = JSONObject().put("show", "Serie: The Lost Island").put("slot", "Ending")
        val byNumber = JSONObject().put("slot", "Movie 1").put("theme", "Theme")
        assertEquals(listOf("Serie: The Lost Island"), SeriesLinker.movieNames(byShow))
        assertEquals(emptyList<String>(), SeriesLinker.movieNames(byNumber))
        assertFalse(SeriesEdits.numberedFilm(byShow))
        assertEquals(true, SeriesEdits.numberedFilm(byNumber))
        assertFalse(SeriesEdits.numberedFilm(JSONObject().put("slot", "Movie")))
        assertEquals("Ending", SeriesEdits.roleOf(byShow))
        assertEquals("Theme", SeriesEdits.roleOf(byNumber))
    }

    @Test fun whichFilePlaysCanBeChosenAndTheOtherIsRemembered() {
        val entry = SeriesLinks.sameRecording(JSONObject().put("slot", "OP1").put("song", song("bc:a", "S/a.mp3", "ytA")), song("bc:b", "S/b.mp3"))
        val now = SeriesLinks.playing(entry, song("bc:b", "S/b.mp3")).getJSONObject("song")
        assertEquals("bc:b", now.getString("rec"))
        assertEquals("S/b.mp3", now.getJSONObject("library").getString("path"))
        assertEquals("ytA", now.getJSONObject("ytm").getString("videoId"))
        assertEquals("""["S/a.mp3"]""", now.getJSONObject("also").getJSONArray("files").toString().replace("\\/", "/"))
        // The entry it came from, which the change is taken back to, is as it was.
        assertEquals("bc:a", entry.getJSONObject("song").getString("rec"))
        // Out of Biblioteca, or known by nothing: never one to put away.
        assertNull(SeriesLinks.fileOf(song("file:x", "PCLOUD:x.mp3")))
    }
}
