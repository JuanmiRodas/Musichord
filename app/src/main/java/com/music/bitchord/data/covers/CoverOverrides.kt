package com.music.bitchord.data.covers

import android.content.Context
import com.music.bitchord.data.library.CloudDocs
import com.music.bitchord.data.model.ArtworkOverrides
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.PreferredSource
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the cover you picked for a song, by its title and artist —
 * so the YouTube song, your file and JioSaavn's copy all show it, in lists,
 * the player and the lock screen. Kept on the phone and on the sync server
 * ([com.music.bitchord.data.library.CloudDocs]; without one, in pCloud's
 * `<CloudFolder>/covers.json`), so another install has them too.
 */
object CoverOverrides {

    private const val FILE = "covers.json"
    private const val DOC = "covers"
    private const val SAVED_AT = "_savedAt"

    private val covers = ConcurrentHashMap<String, String>()
    private val _version = MutableStateFlow(0)

    /** Bumped on every change, for screens to draw again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    @Volatile
    private var local: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("CoverOverrides"))

    fun init(context: Context) {
        local = File(context.filesDir, FILE)
        ArtworkOverrides.lookup = { song -> if (covers.isEmpty()) null else get(song) }
        ArtworkOverrides.display = { song -> runCatching { pickedCopyOf(song) }.getOrNull() }
        scope.launch {
            var moved = false
            val localText = runCatching { local?.takeIf { it.isFile }?.readText() }.getOrNull()
            localText?.let { read(it, replace = true) }
            if (!CloudDocs.active(DOC)) com.music.bitchord.data.webdav.CloudFolder.ready()
            val remoteText = if (CloudDocs.active(DOC)) null else remoteUrl()?.let { url ->
                WebDavClient.readText(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, 4 * 1024 * 1024).getOrNull()
            }
            // BitChord Audio: the newer copy wins whole. Merging the pCloud copy in name by name
            // brought back every cover changed or removed since it was last written — a cover
            // picked again went back to the old one on the next start.
            val localAt = localText?.let(::savedAt) ?: 0L
            val remoteAt = remoteText?.let(::savedAt) ?: 0L
            when {
                remoteText == null -> Unit
                remoteAt > maxOf(localAt, lastSaved) -> { covers.clear(); read(remoteText, replace = true) }
                localAt > remoteAt -> push()
                localAt == 0L -> read(remoteText, replace = false)
            }
            // Picks made before pictures were kept to last.
            covers.entries.toList().forEach { (k, v) -> lasting(v).takeIf { it != v }?.let { covers[k] = it; moved = true } }
            if (moved) changed()
            initialized = true
            runCatching { OfflineCovers.forgetPicks(covers.values.toList()) }
            _version.value++
            CloudDocs.register(DOC, doc)
        }
    }

    @Volatile
    private var libraryIndex: Pair<List<Song>, Map<String, Song>>? = null

    /**
     * The copy you picked by hand for [song] (your file, JioSaavn's), shown in
     * its place in lists — its title, artist and cover — or null.
     */
    fun pickedCopyOf(song: Song): Song? {
        if (WebDavConfig.isWebDavId(song.videoId) || com.music.bitchord.data.sources.SourceRegistry.parseTrackKey(song.videoId) != null) return null
        val copy = when (val c = PreferredSource.get(song)) {
            is PreferredSource.File -> {
                com.music.bitchord.data.webdav.WebDavRepository.song(c.id)
            }
            is PreferredSource.Chosen -> c.song
            else -> null
        } ?: return null
        return copy.copy(isVideo = false)
    }

    /**
     * BitChord Audio: a cover is picked for one version of a song — the song on that album
     * ("Lacrimosa" on the live album), not every song of that name: the studio take on its
     * own album keeps its cover. Covers picked before this were by title and artist alone;
     * they still show where no version of the song has one of its own, and go when one is
     * picked again.
     */
    private fun albumKey(s: Song): String? = s.albumName?.takeIf { it.isNotBlank() }
        ?.let { com.music.bitchord.data.sources.OwnFileMatcher.key(it) }?.takeIf { it.isNotEmpty() }

    private fun keyOf(s: Song): String? {
        val base = PreferredSource.keyOf(s.title, s.artist) ?: return null
        return albumKey(s)?.let { "$base@$it" } ?: base
    }

    /**
     * The very copy a cover was picked on, whatever album, title or spelling the list showing it
     * gives it: the same file is named one way on a series page and another in the player.
     */
    private fun idKey(s: Song): String? = s.videoId.takeIf { it.isNotBlank() }?.let { ID + WebDavConfig.pathKey(it) }

    private const val ID = "id:"

    fun get(title: String, artist: String): String? = PreferredSource.keyOf(title, artist)?.let { covers[it] }

    /** Answers by song, worked out once (rows, the queue and the player ask on every frame). */
    private val answers = ConcurrentHashMap<String, String>()
    private const val NONE = "\u0000"
    @Volatile private var scopedBases: Set<String>? = null

    private fun scoped(): Set<String> = scopedBases ?: covers.keys.mapNotNullTo(HashSet()) { k ->
        k.indexOf('@').takeIf { it > 0 }?.let { k.substring(0, it) }
    }.also { scopedBases = it }

    fun get(song: Song): String? {
        if (covers.isEmpty()) return null
        val cacheKey = song.videoId + "\u0001" + song.title + "\u0001" + song.artist + "\u0001" + song.albumName.orEmpty()
        answers[cacheKey]?.let { return it.takeIf { v -> v != NONE } }
        val found = run {
            val picked = idKey(song)?.let { covers[it] }
            val base = PreferredSource.keyOf(song.title, song.artist) ?: return@run picked
            val album = albumKey(song)
            album?.let { a -> covers["$base@$a"]?.let { return@run it } }
            if (picked != null) return@run picked
            val legacy = covers[base] ?: return@run null
            // An old title-and-artist cover: not on a version that has its own elsewhere.
            if (album != null && base in scoped()) null else legacy
        }
            ?.takeUnless(::isGone)
        if (answers.size > 20_000) answers.clear()
        answers[cacheKey] = found ?: NONE
        return found
    }

    /** A picture of this phone that is no longer here (another phone's, or let go of): no pick at all. */
    private fun isGone(url: String): Boolean = url.startsWith("file:") && !fileOf(url).let { it != null && it.isFile }

    private fun fileOf(url: String): File? = runCatching { File(java.net.URI(url)) }.getOrNull()

    /** [url] to last: a picture taken out of a file is in the cache, which is let go of when space runs out. */
    private fun lasting(url: String): String {
        val dir = local?.parentFile ?: return url
        val from = url.takeIf { it.startsWith("file:") }?.let(::fileOf)?.takeIf { it.isFile && !it.startsWith(dir) } ?: return url
        return runCatching {
            val to = File(dir, "picked-covers/${from.name}")
            to.parentFile?.mkdirs()
            from.copyTo(to, overwrite = true)
            android.net.Uri.fromFile(to).toString()
        }.getOrDefault(url)
    }

    fun set(songs: List<Song>, picture: String) {
        val url = lasting(picture)
        // BitChord Audio: a picture kept on the phone for this address may be another one.
        OfflineCovers.forget(url)
        val written = songs.mapNotNull(::keyOf).toSet()
        written.forEach { covers[it] = url }
        songs.mapNotNull(::idKey).forEach { covers[it] = url }
        // The old cover for every version of the name goes: it was the one spilling over. Not
        // when it is one just picked: a song with no album is filed by its name alone, and its
        // file's copy, which has an album, took the pick away again.
        songs.forEach { s ->
            if (albumKey(s) != null) PreferredSource.keyOf(s.title, s.artist)?.takeIf { it !in written }?.let { covers.remove(it) }
        }
        com.music.bitchord.data.TrackLog.d("BitChord", "cover picked for ${written.joinToString()}: ${url.take(160)}")
        changed()
    }

    fun clear(songs: List<Song>) {
        songs.forEach { s ->
            keyOf(s)?.let { covers.remove(it) }
            idKey(s)?.let { covers.remove(it) }
            PreferredSource.keyOf(s.title, s.artist)?.let { covers.remove(it) }
        }
        changed()
    }

    @Volatile private var initialized = false
    @Volatile private var lastSaved = 0L

    private fun savedAt(text: String): Long = runCatching { JSONObject(text).optLong(SAVED_AT, 0L) }.getOrDefault(0L)

    private fun text(): String = JSONObject(covers as Map<*, *>).apply { put(SAVED_AT, lastSaved) }.toString()

    private fun changed() {
        answers.clear()
        scopedBases = null
        _version.value++
        lastSaved = System.currentTimeMillis()
        val text = text()
        local?.let { f -> runCatching { f.writeText(text) } }
        push(text)
    }

    /** What your picks are now, the same from one run to the next until one changes. */
    fun stamp(): String = local?.let { "${it.length()}:${it.lastModified()}" }.orEmpty()

    private val doc = object : CloudDocs.Store {
        override fun snapshot(): Map<String, String> = HashMap(covers)
        override fun apply(changes: Map<String, String?>) {
            changes.forEach { (k, v) -> if (v == null) covers.remove(k) else covers[k] = v }
            answers.clear()
            scopedBases = null
            _version.value++
            lastSaved = System.currentTimeMillis()
            local?.let { f -> runCatching { f.writeText(text()) } }
        }
    }

    private fun push(text: String = text()) {
        CloudDocs.changed(DOC)
        if (CloudDocs.active(DOC)) return
        scope.launch {
            val dir = remoteDir() ?: return@launch
            val u = AppSettings.webdavUsername.value
            val p = AppSettings.webdavPassword.value
            val bytes = text.toByteArray(Charsets.UTF_8)
            WebDavClient.ensureCollection(dir, u, p)
            WebDavClient.putFile(dir + FILE, bytes.inputStream(), bytes.size.toLong(), "application/json", u, p, overwrite = true)
        }
    }

    private fun read(text: String, replace: Boolean) = runCatching {
        val o = JSONObject(text)
        o.optLong(SAVED_AT, 0L).takeIf { it > lastSaved }?.let { lastSaved = it }
        o.keys().forEach { k ->
            if (k == SAVED_AT) return@forEach
            if (replace) covers[k] = o.getString(k) else covers.putIfAbsent(k, o.getString(k))
        }
        answers.clear()
        scopedBases = null
    }

    private fun remoteDir(): String? = com.music.bitchord.data.webdav.CloudFolder.base()

    private fun remoteUrl(): String? = remoteDir()?.let { it + FILE }
}
