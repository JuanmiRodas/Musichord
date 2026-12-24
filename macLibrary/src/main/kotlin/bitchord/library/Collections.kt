package bitchord.library

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: what the organizer has to know of particular series and artists, kept out of the
 * code — `<library>/.bitchord-library/collections.json` in pCloud, read again for each plan:
 *
 * ```
 * {
 *   "aliases":  {"美少女戦士セーラームーン": "Sailor Moon"},     // other name → collection; wins over "series"
 *   "series":   {"Sailor Moon": ["bishoujo senshi sailor moon", …]},  // collection → its other names
 *   "exactOnly": ["noir"],                    // names too common to look for inside other names
 *   "latinOnly": ["larcenciel"],              // artists shown without their Japanese spelling
 *   "samePeople": [["Glee Cast", "Glee"]],    // one artist under several names, the first is shown
 *   "differentPeople": [["Hitomi", "Hitomi Kuroishi"]],               // never taken for one another
 *   "albumOwners": {"angelfeathervoice": "Hitomi Kuroishi"},          // album → who it is by
 *   "seriesCredits": [{"series": "Wolf's Rain", "credit": "wolf.?s rain( ed| op)?"}],   // series written as if they sang
 *   "seriesSingers": [{"series": "NANA", "credit": "…", "singer": "…", "place": "…", "songs": "…"}],
 *   "videoNoise": ["bleach"],                 // series whose brackets are left out of a video's title
 *   "composers": ["kajiura"],                 // album artists who write for other singers
 *   "gameTitles": ["street fighter"],         // names that tell a game from an anime
 *   "keepInstrumentals": ["One Piece"],       // series whose instrumental pieces stay in the library
 *   "coverSites": {"pokemon": "pocketmonsters.net"}                   // folder → the site with its covers
 * }
 * ```
 * "credit", "singer", "place" and "songs" are regular expressions, whatever the case. The rest are names.
 */
class Collections private constructor(o: JSONObject) {

    private class Singers(val series: String, val credit: Regex, val singer: Regex, val place: Regex, val songs: Regex)

    val aliases: Map<String, String> = map(o.optJSONObject("aliases"))
    val series: Map<String, List<String>> = o.optJSONObject("series")?.let { s -> s.keySet().associateWith { strings(s.optJSONArray(it)) } }.orEmpty()
    val exactOnly: Set<String> = strings(o.optJSONArray("exactOnly")).toSet()
    val latinOnly: Set<String> = strings(o.optJSONArray("latinOnly")).toSet()
    val samePeople: List<List<String>> = lists(o.optJSONArray("samePeople")).filter { it.size > 1 }
    val differentPeople: List<Pair<String, String>> = lists(o.optJSONArray("differentPeople")).filter { it.size == 2 }.map { it[0] to it[1] }
    val albumOwners: Map<String, String> = map(o.optJSONObject("albumOwners"))
    val coverSites: Map<String, String> = map(o.optJSONObject("coverSites"))

    private val seriesCredits = objects(o.optJSONArray("seriesCredits")).map { it.getString("series") to Regex("(?i)^(${it.getString("credit")})$") }
    private val seriesSingers = objects(o.optJSONArray("seriesSingers")).map { s ->
        fun re(key: String) = Regex("(?i)" + s.getString(key))
        Singers(s.getString("series"), re("credit"), re("singer"), re("place"), re("songs"))
    }
    private val keepInstrumentals = strings(o.optJSONArray("keepInstrumentals")).map { Words.plain(it) }.toSet()
    private val composers = strings(o.optJSONArray("composers"))
    private val gameTitles = strings(o.optJSONArray("gameTitles")).takeIf { it.isNotEmpty() }?.let { l -> Regex("(?i)\\b(${l.joinToString("|", transform = Regex::escape)})\\b") }

    /** For the middle of an alternation: each name and a "|" after it. */
    val videoNoise: String = strings(o.optJSONArray("videoNoise")).joinToString("") { Regex.escape(it) + "|" }

    /** The series written where its singer should be ("WOLF'S RAIN ED"). */
    fun seriesCredited(artist: String): String? = seriesCredits.firstOrNull { it.second.matches(artist.trim()) }?.first

    val sungSeries: Set<String> get() = seriesSingers.map { it.series }.toSet()

    /** The series whose characters sing this: [credit] says so, or it is one of its singers in its [place] or with one of its songs. */
    fun sungIn(credit: String, place: String, title: String): String? = seriesSingers.firstOrNull { s ->
        s.credit.containsMatchIn(credit) || s.singer.containsMatchIn(credit) && (s.place.containsMatchIn(place) || s.songs.containsMatchIn(title))
    }?.series

    fun keepsInstrumentals(series: String): Boolean = Words.plain(series) in keepInstrumentals
    fun composer(s: String): Boolean = composers.any { s.contains(it, ignoreCase = true) }
    fun gameTitle(s: String): Boolean = gameTitles?.containsMatchIn(s) == true

    companion object {
        const val FILE = ".bitchord-library/collections.json"
        val NONE = Collections(JSONObject())

        /** Whether the file is there with its series: without them the library would be put in the wrong folders. */
        fun ready(root: String): Boolean = runCatching { load(root) }.isSuccess

        /** Read from [root]; an error, never a guess, when it is missing, unreadable or without its series. */
        fun load(root: String): Collections {
            val f = File(root, FILE)
            val c = runCatching { Collections(JSONObject(f.readText())) }
                .getOrElse { error("no se puede leer ${f.path} (${it.message}); sin él no se ordena nada") }
            check(c.series.isNotEmpty()) { "${f.path} no trae «series»; sin ellas no se ordena nada" }
            return c
        }

        private fun strings(a: JSONArray?): List<String> = (0 until (a?.length() ?: 0)).map { a!!.getString(it) }
        private fun lists(a: JSONArray?): List<List<String>> = (0 until (a?.length() ?: 0)).map { strings(a!!.getJSONArray(it)) }
        private fun objects(a: JSONArray?): List<JSONObject> = (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it) }
        private fun map(o: JSONObject?): Map<String, String> = o?.keySet()?.associateWith { o.getString(it) }.orEmpty()
    }
}
