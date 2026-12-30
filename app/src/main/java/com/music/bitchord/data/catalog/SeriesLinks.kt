package com.music.bitchord.data.catalog

import com.music.bitchord.data.sources.OwnFileMatcher
import com.music.bitchord.data.sources.RecordingIdentity
import org.json.JSONArray
import org.json.JSONObject

/**
 * BitChord Audio: what a song is to the one an opening or ending has already, and the entry each
 * answer leaves (SERIES_PAGES_SPEC.md §8.1).
 *
 * Copies of one recording are one song: the entry plays the better of them and names the others
 * in `song.also`. Another version of it (a TV cut, a live, somebody else's) is never tied to its
 * file: it goes in `versions`, with its own recording, file and YouTube Music song.
 */
object SeriesLinks {

    enum class Tie { SAME, VERSION, OTHER }

    /** A copy of a song by all it says of itself. */
    class Copy(val titles: List<String>, val artist: String, val album: String?, val seconds: Int?)

    /**
     * What [a] is to [b], by their details. The same recording only when all of them agree, the
     * length included: with any doubt it is another version, which takes nothing from anybody.
     */
    fun tie(a: Copy, b: Copy): Tie {
        val mine = keysOf(a)
        if (keysOf(b).none { it in mine }) return Tie.OTHER
        val x = a.titles.first()
        val y = b.titles.first()
        val same = a.seconds != null && b.seconds != null && OwnFileMatcher.sameArtist(a.artist, b.artist) &&
            !RecordingIdentity.otherNumber(x, y) && OwnFileMatcher.sameRecording(x, a.album, a.seconds, y, b.album, b.seconds, artist = a.artist)
        return if (same) Tie.SAME else Tie.VERSION
    }

    private fun keysOf(c: Copy): Set<String> =
        c.titles.flatMapTo(HashSet()) { OwnFileMatcher.allKeys(it) }.filterTo(HashSet()) { it.removePrefix("~").length >= 2 }

    /** The version [a] is of the song [of], as the catalog names it; null when nothing says which. */
    fun versionOf(a: Copy, of: Copy): String? {
        val title = a.titles.first()
        val kinds = OwnFileMatcher.kindsOf(title, a.album)
        return when {
            "karaoke" in kinds -> if (INSTRUMENTAL.containsMatchIn(title)) "instrumental" else "karaoke"
            kinds.any { it.startsWith("dub:") } -> "localized"
            "live" in kinds -> "live"
            "remix" in kinds -> "remix"
            "short" in kinds -> "tv_size"
            "cover" in kinds || "tribute" in kinds || !OwnFileMatcher.sameArtist(a.artist, of.artist) -> "cover"
            a.seconds != null && a.seconds in 40..TV_MAX_SEC && (of.seconds ?: 0) > a.seconds * 3 / 2 -> "tv_size"
            else -> null
        }
    }

    private val INSTRUMENTAL = Regex("(?i)\\binst(rumental|\\.|\\b)|インスト")
    private const val TV_MAX_SEC = 110

    /** The other YouTube Music songs that are the recording of [song]. */
    fun otherIds(song: JSONObject?): List<String> =
        song?.optJSONObject("also")?.optJSONArray("ytm")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty().filter { it.isNotBlank() }

    /** [entry] with [song], another copy of its recording: a file of yours plays before YouTube Music's. */
    fun sameRecording(entry: JSONObject, song: JSONObject): JSONObject {
        val old = entry.optJSONObject("song") ?: return copy(entry).put("song", song)
        val now = copy(old)
        val file = song.optJSONObject("library")
        val files = strings(old.optJSONObject("also")?.optJSONArray("files"))
        val path = file?.optString("path")?.takeIf { it.isNotBlank() }
        when {
            path == null -> Unit
            old.optJSONObject("library") == null -> now.put("rec", song.opt("rec")).put("library", file).put("play", "library")
            old.optJSONObject("library")?.optString("path") != path -> files += path
        }
        val ids = LinkedHashSet(otherIds(old))
        val had = old.optJSONObject("ytm")?.optString("videoId").orEmpty()
        val ytm = song.optJSONObject("ytm")
        val id = ytm?.optString("videoId").orEmpty()
        if (id.isNotEmpty() && id != had) if (had.isEmpty()) now.put("ytm", ytm) else ids += id
        if (now.isNull("play") && now.optJSONObject("ytm") != null) now.put("rec", song.opt("rec")).put("play", "ytm")
        if (ids.isNotEmpty() || files.isNotEmpty()) {
            now.put("also", JSONObject().also { a ->
                if (ids.isNotEmpty()) a.put("ytm", JSONArray(ids.toList()))
                if (files.isNotEmpty()) a.put("files", JSONArray(files.toList()))
            })
        }
        // It may have been listed as one of its versions.
        return withoutVersion(copy(entry).put("song", now), song.optString("rec"))
    }

    /** The file of Biblioteca [song] is ("Yawara/…m4a"); null for one that isn't there, or has no BITCHORD_ID to be known by. */
    fun fileOf(song: JSONObject?): String? =
        song?.optJSONObject("library")?.optString("path")?.takeIf { it.isNotBlank() && !it.startsWith("PCLOUD:") && song.optString("rec").startsWith("bc:") }

    /** [entry], one recording with two files, playing the one of [song]; the other goes in `also.files`. */
    fun playing(entry: JSONObject, song: JSONObject): JSONObject {
        val old = entry.optJSONObject("song") ?: return entry
        val path = fileOf(song) ?: return entry
        val had = fileOf(old)
        if (had == path) return entry
        val also = old.optJSONObject("also")?.let(::copy) ?: JSONObject()
        val files = strings(also.optJSONArray("files")).apply { remove(path); had?.let(::add) }
        if (files.isEmpty()) also.remove("files") else also.put("files", JSONArray(files.toList()))
        val now = copy(old).put("rec", song.opt("rec")).put("library", song.opt("library")).put("play", "library")
        if (also.length() > 0) now.put("also", also) else now.remove("also")
        return copy(entry).put("song", now)
    }

    /** [entry] with [song] among its versions, as [version]. */
    fun withVersion(entry: JSONObject, song: JSONObject, version: String?): JSONObject {
        val rec = song.optString("rec")
        val own = copy(song).also { if (version != null) it.put("version", version) }
        return copy(entry).put("versions", JSONArray(versionsOf(entry).filter { it.optString("rec") != rec } + own))
    }

    /** [entry] without its version [rec]. */
    fun withoutVersion(entry: JSONObject, rec: String): JSONObject {
        val left = versionsOf(entry).filter { it.optString("rec") != rec }
        return copy(entry).also { if (left.isEmpty()) it.remove("versions") else it.put("versions", JSONArray(left)) }
    }

    fun versionsOf(entry: JSONObject): List<JSONObject> =
        entry.optJSONArray("versions")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()

    private fun strings(a: JSONArray?): LinkedHashSet<String> =
        LinkedHashSet<String>().also { out -> if (a != null) for (i in 0 until a.length()) out += a.optString(i) }

    private fun copy(o: JSONObject): JSONObject = JSONObject().also { c -> o.keys().forEach { k -> c.put(k, o.get(k)) } }
}
