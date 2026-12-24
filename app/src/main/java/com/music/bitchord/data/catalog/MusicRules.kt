package com.music.bitchord.data.catalog

import com.music.bitchord.data.JobCost
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * BitChord Audio: what the app has to know of particular series and artists, kept out of the
 * code: `catalog/music-rules.json` in pCloud (SERIES_PAGES_SPEC.md §7.1).
 *
 * Looked at again at most every half hour, when something asks; without a connection, or if the
 * file goes missing, the copy kept on the phone serves. With none at all there are no sites and
 * no score artists: nothing fails, there is just less to go by.
 */
object MusicRules {
    const val FILE = "music-rules.json"
    private const val TAG = "BitChord"
    private const val EVERY_MS = 30 * 60_000L
    /** With nothing read yet. */
    private const val RETRY_MS = 2 * 60_000L

    /** A site that knows the songs of some series or artist. [words] (lower-case) name it, in any script. */
    class Site(
        val name: String,
        /** Its api.php and where its pages are, when it is a MediaWiki. */
        val api: String?,
        val page: String?,
        val words: List<String>,
        /** Asked too when a song's credits have its words, not only its names, album and path. */
        val credits: Boolean,
    )

    /** [read]: whether they come from the file. */
    class Rules(val sites: List<Site>, private val scoreArtists: List<String>, val read: Boolean) {
        /** Whether [name], credited alone, means a score and not a song. */
        fun isScoreArtist(name: String): Boolean = name.lowercase().let { n -> scoreArtists.any { it in n } }
    }

    private val NONE = Rules(emptyList(), emptyList(), read = false)

    @Volatile private var rules = NONE
    @Volatile private var readAt = 0L
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + JobCost("MusicRules"))

    private fun stale(): Boolean = System.currentTimeMillis() - readAt >= if (rules.read) EVERY_MS else RETRY_MS

    /** Whether there is a pCloud to read them from. */
    fun expected(): Boolean = SeriesCatalog.rootUrl() != null

    /** As last read, without waiting; looked at again behind when it's time. */
    fun now(): Rules {
        if (stale() && !lock.isLocked) scope.launch { fresh() }
        return rules
    }

    /** Checked with pCloud first when it's time. */
    suspend fun fresh(): Rules {
        if (!stale()) return rules
        return lock.withLock {
            if (!stale()) return@withLock rules
            withContext(Dispatchers.IO) {
                // The phone's own copy at once, for whoever doesn't wait.
                if (!rules.read) CatalogStore.localJson(FILE)?.let(::parse)?.let { rules = it }
                val got = runCatching { CatalogStore.json(FILE) }.getOrNull()?.let(::parse)
                if (got != null) {
                    if (!rules.read || got.sites.size != rules.sites.size) TrackLog.d(TAG, "music rules: ${got.sites.size} sites")
                    rules = got
                } else if (!rules.read) TrackLog.w(TAG, "music rules: $FILE can't be read")
            }
            readAt = System.currentTimeMillis()
            rules
        }
    }

    /** What the file says; an entry without a name or words is left out, a missing part is empty. */
    internal fun parse(o: JSONObject): Rules = Rules(
        sites = o.optJSONArray("sources").let { a ->
            (0 until (a?.length() ?: 0)).mapNotNull { i ->
                val s = a?.optJSONObject(i) ?: return@mapNotNull null
                val words = words(s.optJSONArray("words"))
                Site(
                    name = s.optString("name").ifBlank { return@mapNotNull null },
                    api = s.optString("api").ifBlank { null },
                    page = s.optString("page").ifBlank { null },
                    words = words.ifEmpty { return@mapNotNull null },
                    credits = s.optBoolean("credits"),
                )
            }
        },
        scoreArtists = words(o.optJSONArray("scoreArtists")),
        read = true,
    )

    private fun words(a: JSONArray?): List<String> =
        (0 until (a?.length() ?: 0)).map { a!!.optString(it).trim().lowercase() }.filter { it.isNotEmpty() }
}
