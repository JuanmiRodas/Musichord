package com.music.bitchord.data.library

import android.content.Context
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavRepository
import org.json.JSONObject

/**
 * BitChord Audio: the folders of the library an artist's music is in, and the release folders put
 * there lately: what an artist's page shows before the Mac's mapping has heard of it
 * ([ArtistPages]). Paths are relative to the library ("Yuki Kajiura/Lives/2026 - …"), NFC.
 */
object ArtistFolders {
    private const val PREFS = "bitchord_artist_folders"
    private const val KEEP_MS = 60L * 24 * 60 * 60 * 1000
    private const val MOST = 3

    /** A release folder and when it was put in pCloud. */
    data class Recent(val folder: String, val created: Long)

    @Volatile private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun isOtherArtists(name: String): Boolean = com.music.bitchord.data.remote.FileName.key(name) == "otrosartistas"

    /** The folder of the artist or series [folder] is in: down to the first that isn't one that only sorts. */
    internal fun rootOf(folder: String): String {
        val parts = folder.split('/')
        val at = parts.indexOfFirst { !LibraryNames.isSorting(it) }
        return if (at < 0) folder else parts.take(at + 1).joinToString("/")
    }

    /** Where to look for [artist], whose songs are in [folders]: their own folder, else the ones with most of their songs. */
    internal fun rootsOf(artist: String, folders: List<String>, same: (String, String) -> Boolean): List<String> {
        val roots = folders.groupingBy(::rootOf).eachCount().entries.sortedByDescending { it.value }.map { it.key }
        return roots.filter { same(artist, it.substringAfterLast('/')) }.ifEmpty { roots.take(MOST) }
    }

    /** [folder], or the one above when it is a disc's. */
    internal fun release(folder: String): String =
        if (WebDavRepository.discFolder(folder.substringAfterLast('/'))) folder.substringBeforeLast('/', "") else folder

    /** The release folders in [tree] put there after [since]. */
    internal fun recentIn(tree: List<WebDavClient.Entry>, since: Long, pathOf: (String) -> String?): List<Recent> {
        val folders = tree.filter { it.isCollection }.mapNotNull { e -> pathOf(e.url.trimEnd('/'))?.let { it to (e.created ?: 0L) } }.toMap()
        return tree.filter { !it.isCollection && com.music.bitchord.data.webdav.WebDavConfig.isAudioFile(it.displayName) }
            .mapNotNull { e -> pathOf(e.url)?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }?.let { release(it) to (e.created ?: 0L) } }
            .groupBy({ it.first }, { it.second })
            // Old files moved into a new folder are new there; a new file in an old folder isn't a new release.
            .map { (folder, files) -> Recent(folder, folders[folder]?.takeIf { it > 0 } ?: files.min()) }
            .filter { it.created > since }
    }

    /** The path in the library of a file or folder address. */
    private fun pathOf(url: String): String? =
        com.music.bitchord.data.webdav.WebDavConfig.pathKey("webdav:$url").removePrefix("w:").let { LibraryRoot.relative("/$it") }

    /** Remembers what is recent under [root]. Returns whether that changed. */
    fun keep(root: String, tree: List<WebDavClient.Entry>): Boolean {
        val p = prefs ?: return false
        val recent = recentIn(tree, System.currentTimeMillis() - KEEP_MS, ::pathOf).sortedBy { it.folder }
        val text = JSONObject().apply { recent.forEach { put(it.folder, it.created) } }.toString()
        if (p.getString(root, "{}") == text) return false
        p.edit().putString(root, text).apply()
        return true
    }

    // ── OnlineOnly: an artist's folder outside the library, whose files no list has ──

    const val ONLINE = "OnlineOnly"
    private const val ONLINE_KEY = "online:"
    private const val MOVED_KEY = "moved:"

    /** Not the song's name: "(Sample)", "[Preview]", "(試聴)". */
    private val PART = Regex("""(?i)\s*[(\[（【][^)\]）】]*(sample|preview|snippet|teaser|試聴|視聴)[^)\]）】]*[)\]）】]|\s+-?\s*(sample|preview)$""")
    private val NUMBER = Regex("""^\s*\d{1,3}\s*[-._]?\s+""")

    /** [title] without a mark that only says the file isn't whole. */
    internal fun whole(title: String): String = title.replace(PART, "").trim().ifEmpty { title }

    private fun names(path: String): Set<String> {
        val name = whole(path.substringAfterLast('/').substringBeforeLast('.')).replace(NUMBER, "")
        return (name.split(" - ") + name).map(com.music.bitchord.data.remote.FileName::key).filterTo(HashSet()) { it.length > 1 }
    }

    /**
     * What took the place of each of [gone] among [others]: the file of the same song, in the same
     * folder first (a preview deleted for the release); "" for one nothing took the place of.
     */
    internal fun successors(gone: Collection<String>, others: Collection<String>): Map<String, String> {
        if (gone.isEmpty()) return emptyMap()
        val named = others.associateWith(::names)
        return gone.associateWith { g ->
            val key = com.music.bitchord.data.remote.FileName.key(whole(g.substringAfterLast('/').substringBeforeLast('.')).replace(NUMBER, ""))
            val folder = g.substringBeforeLast('/')
            named.filter { key in it.value }.keys.minByOrNull { if (it.substringBeforeLast('/') == folder) 0 else 1 }.orEmpty()
        }
    }

    /**
     * Remembers what is recent in the OnlineOnly folder [root], [files] (path → when it was put
     * there), and what became of the [used] files that are no longer there. Returns whether that changed.
     */
    fun keepOnline(root: String, files: Map<String, Long>, used: Collection<String>, laidOut: Set<String>): Boolean {
        val p = prefs ?: return false
        val since = System.currentTimeMillis() - KEEP_MS
        val before = online().map { it.folder }.filter { it.startsWith("$root/") }
        val gone = (used + before + moved().keys).filter { it.startsWith("$root/") && it !in files }.toSortedSet()
        val recent = JSONObject().apply { files.entries.filter { it.value > since }.sortedBy { it.key }.forEach { put(it.key, it.value) } }.toString()
        val moved = JSONObject().apply { successors(gone, files.keys - laidOut).forEach { put(it.key, it.value) } }.toString()
        if (p.getString(ONLINE_KEY + root, "{}") == recent && p.getString(MOVED_KEY + root, "{}") == moved) return false
        p.edit().putString(ONLINE_KEY + root, recent).putString(MOVED_KEY + root, moved).apply()
        return true
    }

    /** The files put lately in the OnlineOnly folders looked at. */
    fun online(): List<Recent> = read { it.startsWith(ONLINE_KEY) }.flatMap { o -> o.keys().asSequence().map { Recent(it, o.getLong(it)) } }

    /** OnlineOnly files that are gone → the one in their place, or "". */
    fun moved(): Map<String, String> = read { it.startsWith(MOVED_KEY) }.flatMap { o -> o.keys().asSequence().map { it to o.getString(it) } }.toMap()

    private fun read(which: (String) -> Boolean): List<JSONObject> = prefs?.all.orEmpty().filterKeys(which).values
        .mapNotNull { v -> runCatching { JSONObject(v as String) }.getOrNull() }

    /** Every release folder of the library known to be recent. */
    fun recent(): List<Recent> = prefs?.all.orEmpty().filterKeys { ':' !in it }.values.flatMap { v ->
        runCatching { JSONObject(v as String).let { o -> o.keys().asSequence().map { Recent(it, o.getLong(it)) }.toList() } }.getOrDefault(emptyList())
    }.distinctBy { it.folder }
}
