package bitchord.library

import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: what belongs to one person's library, kept out of the code —
 * `<library>/.bitchord-library/config/library.json` in pCloud:
 *
 * ```
 * {
 *   "sources":  [ {"name": "…", "path": "~/…", …} ],   // first-run sources (as in sources-v2.json)
 *   "moves":    [ ["~/old/place", "~/new/place"] ],     // sources moved on disk: old → new
 *   "archive":  "~/pCloud Drive/…",                     // where «Liberar espacio» archives source folders
 *   "channels": [ "some uploader" ]                     // uploader names that are not artists
 * }
 * ```
 * Every key is optional; "~/" is the home folder.
 */
object MacConfig {
    private val home: String = System.getProperty("user.home")

    /** The library: the folder of pCloud Drive that holds `.bitchord-library`, else ~/Music/BitChord Library. */
    val defaultRoot: String by lazy {
        File(home, "pCloud Drive").listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name }
            ?.firstOrNull { File(it, ".bitchord-library").isDirectory }
            ?.path
            ?: File(home, "Music/BitChord Library").path
    }

    private val json: JSONObject by lazy {
        runCatching { JSONObject(File(defaultRoot, ".bitchord-library/config/library.json").readText()) }.getOrDefault(JSONObject())
    }

    fun expand(p: String): String = if (p.startsWith("~/")) home + p.substring(1) else p

    val sources: List<Source>? by lazy {
        json.optJSONArray("sources")?.let { a ->
            (0 until a.length()).map { Source.from(a.getJSONObject(it)).let { s -> s.copy(path = expand(s.path)) } }
        }
    }

    val moves: List<Pair<String, String>> by lazy {
        json.optJSONArray("moves")?.let { a ->
            (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.takeIf { it.length() == 2 }?.let { expand(it.getString(0)) to expand(it.getString(1)) } }
        }.orEmpty()
    }

    val archive: String by lazy { json.optString("archive").takeIf { it.isNotBlank() }?.let(::expand).orEmpty() }

    val channels: List<String> by lazy {
        json.optJSONArray("channels")?.let { a -> (0 until a.length()).map { a.getString(it).trim() }.filter { it.isNotEmpty() } }.orEmpty()
    }
}
