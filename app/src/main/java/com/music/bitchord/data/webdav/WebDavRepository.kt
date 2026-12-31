package com.music.bitchord.data.webdav

import android.content.Context
import com.music.bitchord.data.SongListStore
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.lyrics.SidecarLyrics
import com.music.bitchord.data.library.ArtistFolders
import com.music.bitchord.data.library.LibraryRoot
import com.music.bitchord.data.library.LibraryNames
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.text.NameText
import com.music.bitchord.data.remote.FileName
import com.music.bitchord.data.remote.RemoteTagStore
import com.music.bitchord.data.remote.RemoteTags
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLDecoder

/**
 * WebDAV library as [Song] rows, shaped like the on-device library so the
 * same Songs / Artists / Albums view can draw it.
 *
 * Upstream re-listed the server on every visit and named tracks after their
 * files. BitChord Audio (this is how a pCloud folder is read — see
 * [PcloudPreset]) adds three things:
 *
 *  - **Tags.** Each file's title, artist, album, track number, length and
 *    quality come from its own tags ([RemoteTags]), read once in the
 *    background and kept in [RemoteTagStore]. Until a file has been read, the
 *    file-name guess stands in for it, as before.
 *  - **A saved copy.** The last listing is kept on the device ([saved]) and
 *    drawn at once; the server is listed again behind it.
 *  - **Lyrics files.** A `.lrc` beside a track with the same name is that
 *    track's lyrics, used before any lyrics service ([SidecarLyrics]).
 *
 * The album of a track without tags is its parent folder, which groups a
 * "Music/Artist/Album" layout back into releases.
 */
object WebDavRepository {

    private const val TAG = "BitChord"

    /** How many files are read for their tags at once. */
    private const val TAG_READ_PARALLELISM = 4
    private const val MPEG_PROBE_BYTES = 16 * 1024
    private const val STARTUP_REFRESH_DELAY_MS = 20_000L
    private const val STARTUP_REFRESH_EVERY_MS = 12L * 60 * 60 * 1000

    @Volatile
    private var startPrefs: android.content.SharedPreferences? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("WebDavRepository"))
    private var tagJob: Job? = null

    @Volatile
    private var savedFile: File? = null

    private val _changes = MutableStateFlow(0)

    /** Bumped when background tag reads have changed what [getSongs] returns. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private val _tagProgress = MutableStateFlow<Pair<Int, Int>?>(null)

    /** Files read / files to read while tags are being fetched, else null. */
    val tagProgress: StateFlow<Pair<Int, Int>?> = _tagProgress.asStateFlow()

    @Volatile
    private var lyricsIndexFile: File? = null

    /** Every file's size as last listed, kept on the device — a bitrate before its tags are read. */
    // By the address's hash: 37,000 whole addresses were kept in memory for a number each.
    @Volatile private var sizes: Map<Long, Long> = emptyMap()

    private fun hashOf(url: String): Long = url.fold(1125899906842597L) { h, c -> 31 * h + c.code }

    @Volatile
    private var sizesFile: File? = null

    fun sizeOf(url: String): Long? = sizes[hashOf(url)]

    private fun saveSizes(audio: List<WebDavClient.Entry>) {
        val known = audio.filter { (it.size ?: 0L) > 0 }
        if (known.isEmpty()) return
        sizes = known.associateTo(HashMap(known.size * 2)) { hashOf(it.url) to it.size!! }
        runCatching {
            sizesFile?.let { f ->
                f.parentFile?.mkdirs()
                f.bufferedWriter().use { w -> known.forEach { w.append(it.size.toString()).append('\t').append(it.url).append('\n') } }
            }
        }
    }

    fun init(context: Context) {
        savedFile = File(context.filesDir, "remote_library/webdav.json")
        lyricsIndexFile = File(context.filesDir, "remote_library/lyrics_index.txt")
        sizesFile = File(context.filesDir, "remote_library/sizes.tsv")
        tablesDir = File(context.filesDir, "remote_library/tables")
        // BitChord Audio: a network that comes back, or another one: pCloud is asked again at once.
        runCatching {
            context.getSystemService(android.net.ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) = PcloudHealth.reset()
                })
        }
        runCatching {
            val read = HashMap<Long, Long>()
            sizesFile?.takeIf { it.isFile }?.forEachLine { line ->
                val tab = line.indexOf('\t')
                if (tab > 0) line.substring(0, tab).toLongOrNull()?.let { read[hashOf(line.substring(tab + 1))] = it }
            }
            sizes = read
        }
        RemoteTagStore.init(context)
        LibraryFolders.init(context)
        LibraryIndex.init(context)
        com.music.bitchord.data.sources.PreferredSource.init(context)
        com.music.bitchord.data.sources.ArtistLinks.init(context)
        com.music.bitchord.data.sources.NotSame.init(context)
        com.music.bitchord.data.sources.HeardLinks.init(context)
        // BitChord Audio: first, the stores below ask whether their data lives on the server.
        com.music.bitchord.data.library.SyncServer.init(context)
        com.music.bitchord.data.library.CloudDocs.init(context)
        com.music.bitchord.data.LocalLikes.init(context)
        com.music.bitchord.data.sources.SourceMap.init(context)
        // BitChord Audio: one reference per recording across likes, downloads and the Mac's library.
        // BitChord Audio: which folder at the top of pCloud is the Mac's library.
        LibraryRoot.init(context)
        TypedNames.init(context)
        // What earlier listings took from other folders of pCloud, out of it.
        scope.launch {
            if (LibraryIndex.removeAll(LibraryRoot::outside) > 0) heldList = null
            LibraryIndex.fillWords()
            dropOldCopy()
            // The names the search lists while you type, if the library changed since they were made.
            kotlinx.coroutines.delay(15_000)
            TypedNames.refresh()
        }
        com.music.bitchord.data.library.LibraryLinks.init(context)
        // BitChord Audio: the albums the song links give, on the library kept here as soon as they
        // change, not at the next listing (nights, and only when a file changed).
        scope.launch {
            com.music.bitchord.data.library.LibraryLinks.version.collect {
                if (LibraryIndex.realAlbums(com.music.bitchord.data.library.LibraryLinks.fileNames())) heldList = null
            }
        }
        com.music.bitchord.data.library.Releases.init(context)
        com.music.bitchord.data.library.ArtistPages.init(context)
        com.music.bitchord.data.library.ArtistFolders.init(context)
        com.music.bitchord.data.library.ArtistPortraits.init(context)
        ChangedFiles.init(context)
        com.music.bitchord.data.library.LibraryCovers.init(context)
        com.music.bitchord.data.remote.RemoteArtworkStore.init(context)
        com.music.bitchord.data.library.LikesImport.init(context)
        com.music.bitchord.data.library.BitChordLikes.init(context)
        com.music.bitchord.data.sources.JapaneseNames.init(context)
        com.music.bitchord.data.covers.CoverOverrides.init(context)
        com.music.bitchord.data.covers.ReleaseCovers.init(context)
        com.music.bitchord.data.covers.SongCovers.init(context)
        com.music.bitchord.data.edits.MetadataEdits.init(context)
        com.music.bitchord.data.BackgroundWork.init(context)
        com.music.bitchord.data.lyrics.LyricOffsets.init(context)
        com.music.bitchord.data.lyrics.EditedLyrics.init(context)
        com.music.bitchord.data.lyrics.BadLyrics.init(context)
        startPrefs = context.getSharedPreferences("bitchord_library_refresh", Context.MODE_PRIVATE)
        if (isConfigured() && !com.music.bitchord.data.sources.JapaneseReading.ready) com.music.bitchord.data.sources.JapaneseReading.warmUp()
        // The lyrics folders' file list as last seen, so lyrics are found
        // before the library has been opened this session.
        runCatching { lyricsIndexFile?.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() } }
            .getOrNull()?.let(SidecarLyrics::index)
        // And refreshed in the background, lyrics-only folders included.
        scope.launch {
            readKeptTables()
            refreshLyricsOnly()
        }
        // BitChord Audio: the library itself too, once per start — so new
        // files, and the tags (bitrates) of files not read yet, are there for
        // playback without the library page having to be opened.
        scope.launch {
            kotlinx.coroutines.delay(STARTUP_REFRESH_DELAY_MS)
            if (!isConfigured()) return@launch
            // At most twice a day: the saved listing serves in between, and
            // the liked-songs map only needs the songs added since.
            // BitChord Audio: walking the whole library (33,000 files, hundreds of folders) took
            // the memory to its limit and stalled playback when it ran during the day. With a
            // saved listing it waits for the night hours, with the app left alone; only a first
            // listing runs straight away.
            launch { ChangedFiles.sync() }
            val last = startPrefs?.getLong("listed_at", 0L) ?: 0L
            // BitChord Audio: a database with nothing in it (lost, or never written) is listed again too.
            if (last == 0L || LibraryIndex.known() == 0 && saved() == null) runCatching { getSongs() }
            else if (com.music.bitchord.data.BackgroundHours.now()) com.music.bitchord.data.sources.SourceMap.fill()
            while (true) {
                val listed = startPrefs?.getLong("listed_at", 0L) ?: 0L
                if (System.currentTimeMillis() - listed > STARTUP_REFRESH_EVERY_MS) {
                    com.music.bitchord.data.NightShift.work("library listing") {
                        runCatching { refreshAtNight() }
                        // The new files' tags are read in this same turn.
                        kotlinx.coroutines.withTimeoutOrNull(30 * 60_000L) { tagJob?.join() }
                        runCatching { ChangedFiles.sync() }
                    }
                }
                kotlinx.coroutines.delay(60 * 60_000L)
            }
        }
    }

    @Volatile private var lastComplete = false

    /** The folders listed and how: another choice of them, or another way to read their names, is another listing. */
    private fun listingKey(): String = AppSettings.webdavUrl.value + "|library only|names 2|" +
        LibraryFolders.folders.value.filter { it.enabled }.joinToString("|") { it.url + ":" + it.kind }

    /**
     * BitChord Audio: pCloud's history says what changed since the last time, and only the folders of
     * the library where something did are listed again. Walking all of it (thousands of folders, one
     * request each) is for the first time, or when pCloud can't say what changed: then once a week.
     */
    private suspend fun refreshAtNight() {
        val p = startPrefs ?: return
        val since = p.getLong("diff_id", 0L).takeIf { it > 0L && p.getString("diff_key", null) == listingKey() }
        val changes = PcloudApiBridge.changes(com.music.bitchord.data.Http.client, since, LibraryRoot.name)
        val now = System.currentTimeMillis()
        val listed = since != null && LibraryIndex.count() > 0 && !p.getBoolean("tags_pending", false)
        if (listed && changes == null && now - p.getLong("walked_at", 0L) < WALK_ANYWAY_MS) {
            TrackLog.d(TAG, "library: pCloud didn't say what changed; asked again tomorrow")
            p.edit().putLong("listed_at", now).apply()
            return
        }
        if (listed && changes != null) {
            val again = p.getStringSet(LOOK_AGAIN, null).orEmpty().toSet()
            val places = changes.places ?: if (changes.music) null else PcloudApiBridge.Places(emptySet(), emptySet(), emptySet())
            if (places != null && takeChanges(places, again)) {
                p.edit().putLong("listed_at", now).putLong("walked_at", now).putLong("diff_id", changes.diffId).apply()
                com.music.bitchord.data.sources.SourceMap.fill()
                return
            }
        }
        lastComplete = false
        val before = p.getLong("listed_at", 0L)
        getSongs()
        // From where the history was before the walk: what changed during it is seen next time.
        if (lastComplete && p.getLong("listed_at", 0L) != before) {
            p.edit().putLong("walked_at", now).remove(LOOK_AGAIN).apply {
                if (changes != null) putLong("diff_id", changes.diffId).putString("diff_key", listingKey())
            }.apply()
        }
    }

    /** The folders of [places] and [again] listed and taken in. False when the whole library has to be walked instead. */
    private suspend fun takeChanges(places: PcloudApiBridge.Places, again: Set<String>): Boolean = withContext(Dispatchers.IO) {
        val here = LibraryIndex.folders()
        // Gone, unless that is so much that the answer can't be right.
        val gone = if (places.all.isEmpty()) emptySet() else here.filterTo(HashSet()) { it.isNotEmpty() && it !in places.all }
        if (gone.size > 50 && gone.size > here.size / 4) return@withContext false
        // A file put somewhere may have come from another folder: the ones with a file of its size.
        val from = HashSet<String>()
        if (places.sizes.isNotEmpty()) LibraryIndex.forEachId { id ->
            val url = WebDavConfig.fileUrlOf(id)
            if (url != null && (RemoteTagStore.sizeOf(url) ?: sizeOf(url)) in places.sizes) {
                LibraryRoot.relative(WebDavConfig.pathKey(id).replaceFirst("w:", "/"))?.substringBeforeLast('/', "")?.let { if (it.isNotEmpty()) from += it }
            }
        }
        val look = (places.look + from + again).filterTo(HashSet()) { it !in gone && (places.all.isEmpty() || it in places.all) }
        if (look.size > LOOK_AT_MOST) return@withContext false
        if (look.isEmpty() && gone.isEmpty()) {
            TrackLog.d(TAG, "library: nothing changed in it since the last look")
            return@withContext true
        }
        // Read before what is gone goes: the likes of a moved file go to where it is now.
        var done = true
        val base = com.music.bitchord.data.catalog.SeriesCatalog.libraryUrl() ?: return@withContext false
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val before = LibraryIndex.count()
        startPrefs?.edit()?.remove(LOOK_AGAIN)?.apply()
        for (root in look) {
            if (!com.music.bitchord.data.NightShift.breathe()) { done = false; lookAgain(root); continue }
            lookLock.withLock {
                val tree = WebDavClient.wholeTree(base + com.music.bitchord.data.catalog.SeriesCatalog.encodePath(root) + "/", user, pass)
                    .onFailure { TrackLog.w(TAG, "library: '$root' couldn't be listed, left for the next look: ${it.message}") }.getOrNull()
                if (tree == null) lookAgain(root) else take(root, tree, user, pass, again = true)
            }
        }
        if (gone.isNotEmpty() && LibraryIndex.removeAll { id ->
                LibraryRoot.relative(WebDavConfig.pathKey(id).replaceFirst("w:", "/"))?.substringBeforeLast('/', "") in gone
            } > 0) { heldList = null; _changes.value += 1 }
        TrackLog.d(TAG, "library: ${look.size} folders listed again, ${gone.size} no longer there; $before songs before, ${LibraryIndex.count()} now" + if (done) "" else " (the night ended; the rest waits)")
        runCatching { com.music.bitchord.data.LocalLikes.relink(library(), startPrefs?.getStringSet(LOOK_AGAIN, null).isNullOrEmpty()) }
            .onFailure { TrackLog.w(TAG, "likes: relinking failed: ${it.message}") }
        true
    }

    /** Folders with something not read yet: listed again the next night, changed or not. */
    private const val LOOK_AGAIN = "look_again"
    private const val LOOK_AT_MOST = 400

    private fun lookAgain(root: String) {
        val p = startPrefs ?: return
        p.edit().putStringSet(LOOK_AGAIN, p.getStringSet(LOOK_AGAIN, null).orEmpty() + root).apply()
    }

    private const val WALK_ANYWAY_MS = 7 * 24 * 60 * 60_000L

    /**
     * A pCloud folder that didn't answer, found again by name level by level
     * (see [PcloudPreset.resolve]) and saved under its real address — a path
     * typed on the phone against a folder named on a Mac.
     */
    private suspend fun repaired(folder: LibraryFolders.Folder, username: String, password: String): LibraryFolders.Folder? {
        val host = PcloudPreset.hostOf(folder.url) ?: return null
        val url = PcloudPreset.resolve(host, PcloudPreset.folderOf(folder.url), username, password).getOrNull() ?: return null
        if (WebDavConfig.normalizeUrl(url) == WebDavConfig.normalizeUrl(folder.url)) return null
        TrackLog.d(TAG, "WebDAV: folder ${folder.url} found at $url")
        if (folder.id == "legacy" || WebDavConfig.normalizeUrl(AppSettings.webdavUrl.value) == WebDavConfig.normalizeUrl(folder.url)) {
            AppSettings.setWebDavUrl(url)
        }
        if (folder.id != "legacy") LibraryFolders.edit(folder.id, folder.name, url, folder.kind)
        return folder.copy(url = url)
    }

    /** A lyrics folder's name: "LyricsX", "Lyrics", "Letras", "lrc"… */
    private val LYRICS_FOLDER = Regex("""^(lyrics?\s*x?|letras?|lrcx?|karaoke lyrics)$""", RegexOption.IGNORE_CASE)

    /**
     * Lyrics folders found rather than added: one named like [LYRICS_FOLDER]
     * beside a music folder — `Music/LyricsX` next to `Music/Música`, as
     * LyricsX on a Mac keeps it. Folders already in the list are left to it.
     */
    private suspend fun autoLyricsFolders(username: String, password: String): List<String> {
        val configured = LibraryFolders.folders.value.map { WebDavConfig.normalizeUrl(it.url).trimEnd('/') }.toSet()
        val musicFolders = LibraryFolders.folders.value.filter { it.enabled && it.hasMusic }.map { it.url }
            .ifEmpty { listOf(AppSettings.webdavUrl.value) }
        return musicFolders
            .map { WebDavConfig.normalizeUrl(it).trimEnd('/') }
            .map { it.substringBeforeLast('/') + "/" }
            .distinct()
            .flatMap { parent ->
                WebDavClient.listFolders(parent, username, password).getOrNull().orEmpty()
                    .filter { LYRICS_FOLDER.matches(it.displayName.ifBlank { decodedLast(it.url) }.trim()) }
                    .map { WebDavConfig.normalizeUrl(it.url).trimEnd('/') }
            }
            .filter { it !in configured }
            .distinct()
            .also { if (it.isNotEmpty()) TrackLog.d(TAG, "WebDAV: lyrics folders found beside the music: $it") }
    }

    /**
     * Romaji tables (`.csv` with `japanese_title` / `romanized_title`) kept
     * beside a music folder rather than in it — `Music/Romaji answers.csv`
     * next to `Music/Música`. Read for their names like the ones inside.
     */
    private suspend fun siblingTables(username: String, password: String): List<String> {
        val musicFolders = LibraryFolders.folders.value.filter { it.enabled && it.hasMusic }.map { it.url }
            .ifEmpty { listOf(AppSettings.webdavUrl.value) }
        return musicFolders
            .map { WebDavConfig.normalizeUrl(it).trimEnd('/').substringBeforeLast('/') + "/" }
            .distinct()
            .flatMap { parent ->
                WebDavClient.listFiles(parent, username, password).getOrNull().orEmpty()
                    .filter { it.displayName.ifBlank { decodedLast(it.url) }.endsWith(".csv", ignoreCase = true) }
                    .map { it.url }
            }
    }

    /** Lists just the folders that hold only lyrics — cheap, one flat folder is the usual case. */
    private suspend fun refreshLyricsOnly() {
        if (!isConfigured()) return
        val u = AppSettings.webdavUsername.value
        val p = AppSettings.webdavPassword.value
        // BitChord Audio: twice a day. At every start it asked for these folders and read the
        // romaji tables again, and the index of your files was made anew because of it.
        val asked = startPrefs?.getLong("lyrics_listed_at", 0L) ?: 0L
        if (System.currentTimeMillis() - asked < STARTUP_REFRESH_EVERY_MS && lyricsIndexFile?.isFile == true) return
        siblingTables(u, p).forEach { readAliasTable(it, u, p) }
        val folders = (LibraryFolders.folders.value.filter { it.enabled && it.kind == LibraryFolders.Kind.LYRICS }.map { it.url } +
            autoLyricsFolders(u, p)).filterNot(::isServerRoot)
        if (folders.isEmpty()) {
            startPrefs?.edit()?.putLong("lyrics_listed_at", System.currentTimeMillis())?.apply()
            return
        }
        val found = folders.mapNotNull { WebDavClient.listLibrary(it, u, p).getOrNull() }
        if (found.isEmpty()) return
        // Merged with what the music folders last contributed, kept in the file.
        val known = runCatching { lyricsIndexFile?.takeIf { it.isFile }?.readLines() }.getOrNull().orEmpty()
        publishLyrics((found.flatMap { it.lyrics.map { e -> e.url } } + known).distinct())
        found.flatMap { it.tables }.forEach { readAliasTable(it.url, u, p) }
        startPrefs?.edit()?.putLong("lyrics_listed_at", System.currentTimeMillis())?.apply()
    }

    private fun publishLyrics(urls: List<String>) {
        SidecarLyrics.index(urls)
        runCatching {
            lyricsIndexFile?.let { f ->
                f.parentFile?.mkdirs()
                f.writeText(urls.joinToString("\n"))
            }
        }
    }

    /** A romaji list (`japanese_title`/`romanized_title` columns) becomes lyric aliases. */
    private suspend fun readAliasTable(url: String, username: String, password: String) {
        val text = WebDavClient.readText(url, username, password, 4 * 1024 * 1024).getOrNull() ?: return
        com.music.bitchord.data.lyrics.LyricAliases.importCsv(text)
        runCatching {
            tablesDir?.let { d ->
                d.mkdirs()
                File(d, Integer.toHexString(url.hashCode()) + ".csv").writeText(text)
            }
        }
    }

    /** BitChord Audio: the romaji tables as last read, there from the start and without a connection. */
    @Volatile private var tablesDir: File? = null

    private fun readKeptTables() {
        tablesDir?.listFiles().orEmpty().filter { it.extension == "csv" }.forEach { f ->
            runCatching { com.music.bitchord.data.lyrics.LyricAliases.importCsv(f.readText()) }
        }
    }

    /** A URL with no folder in it ("https://ewebdav.pcloud.com/"). */
    /**
     * BitChord Audio: where your music lives on the drive, from the last listing — the folders
     * (a few levels down) holding at least 20 of its songs. Never the phone backup ("/Music"
     * at the top, a mirror of the phone) nor folders this app writes.
     */
    private fun musicRootsFromLastListing(): List<String> {
        val songs = inMemory ?: saved() ?: return emptyList()
        val counts = HashMap<String, Int>()
        for (s in songs) {
            val url = s.videoId.removePrefix("webdav:")
            val uri = runCatching { java.net.URI(url.replace(" ", "%20")) }.getOrNull() ?: continue
            val segs = (uri.rawPath ?: continue).trim('/').split('/')
            if (segs.size < 2) continue
            val depth = minOf(4, segs.size - 1)
            val prefix = segs.take(depth).joinToString("/")
            counts[prefix] = (counts[prefix] ?: 0) + 1
        }
        val top = "${java.net.URI(WebDavConfig.normalizeUrl(AppSettings.webdavUrl.value)).let { "${it.scheme}://${it.host}" }}/"
        return counts.filter { (k, n) ->
            n >= 20 && !k.equals("Music", true) && !k.startsWith("Music/", true) && !k.startsWith("Playlists", true) &&
                // Inside the Mac's library: listed whole from its top instead.
                LIBRARY_ROOTS.none { r -> k.equals(r, true) || k.startsWith("$r/", true) }
        }.keys.sorted().map { top + it + "/" }
    }

    fun isServerRoot(url: String): Boolean = runCatching {
        java.net.URI(WebDavConfig.normalizeUrl(url)).path.orEmpty().trim('/').isEmpty()
    }.getOrDefault(false)

    fun isConfigured(): Boolean =
        WebDavConfig.isConfigured(AppSettings.webdavUrl.value)

    /**
     * The library as last listed, for drawing before the server answers. BitChord Audio: read
     * from the library's database a page at a time ([LibraryIndex]); the saved JSON (every song
     * in one file, a large spike to read) only until the database has been written once.
     */
    fun saved(): List<Song>? {
        if (!isConfigured()) return null
        if (LibraryIndex.count() > 0) {
            val all = ArrayList<Song>(LibraryIndex.count())
            LibraryIndex.forEachPage { all += it }
            return all.takeIf { it.isNotEmpty() }?.also { inMemory = it }
        }
        // BitChord Audio: only a database known to be empty, not one that hasn't been opened yet;
        // and never the files of other folders that old copies still list.
        if (LibraryIndex.known() != 0) return null
        val f = savedFile ?: return null
        return SongListStore.load(f)?.songs?.filterNot { LibraryRoot.outside(it.videoId) }?.takeIf { it.isNotEmpty() }?.also {
            inMemory = it
            scope.launch { if (LibraryIndex.known() == 0) LibraryIndex.replaceAll(it); dropOldCopy() }
        }
    }

    /**
     * BitChord Audio: the old copy of the library (one JSON with every song), deleted once the
     * database holds them: writing and reading it took more memory than anything else here.
     */
    private fun dropOldCopy() {
        if ((LibraryIndex.known() ?: 0) > 0) savedFile?.takeIf { it.isFile }?.delete()
    }

    /**
     * BitChord Audio: the whole list only while something uses it — held softly, so Android
     * takes it back when memory runs short instead of it staying for the app's whole life.
     * Single songs, albums, artists and searches go to [LibraryIndex] instead.
     */
    // BitChord Audio: held only while in use — let go 30 s after it was last asked for. Held
    // softly before, Android kept it (70 MB) until memory was nearly out, which is when
    // everything had already started to stutter.
    @Volatile private var heldList: List<Song>? = null
    @Volatile private var lastUse = 0L
    @Volatile private var releaseJob: kotlinx.coroutines.Job? = null
    private const val HOLD_MS = 30_000L
    private var inMemory: List<Song>?
        get() = heldList?.also { touch() }
        set(v) { heldList = v; touch() }

    private fun touch() {
        lastUse = System.currentTimeMillis()
        if (heldList == null || releaseJob?.isActive == true) return
        releaseJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(10_000)
                if (System.currentTimeMillis() - lastUse > HOLD_MS && LibraryIndex.count() > 0) { heldList = null; break }
            }
        }
    }

    /** BitChord Audio: one song of the library by its id, without the whole list. */
    fun song(id: String?): Song? = withLength(
        LibraryIndex.song(id) ?: if (LibraryIndex.count() > 0) null else heldList?.firstOrNull { it.videoId == id },
    )

    /**
     * BitChord Audio: a file whose length the listing doesn't know (tags not read yet) takes the
     * one the Mac measured for its recording (song links). Without a length a file can't be
     * matched to a song by it, so a YouTube track (a compilation's, say) passed over your
     * file of it and played from YouTube, or from a worse copy whose length was known.
     */
    fun withLength(song: Song?): Song? {
        if (song == null || !song.durationText.isNullOrBlank()) return song
        val secs = runCatching { com.music.bitchord.data.library.LibraryLinks.recFor(song.videoId)?.seconds }.getOrNull()
            ?.takeIf { it > 0 } ?: return song
        val t = Math.round(secs).toInt()
        return song.copy(durationText = "%d:%02d".format(t / 60, t % 60))
    }

    /**
     * BitChord Audio: the songs (up to [limit]) that [pred] picks, looked for by name in the
     * library's database without the whole list in memory. [pred] sees the id, title, artist
     * and album only; the songs returned are whole.
     */
    fun findAll(limit: Int = Int.MAX_VALUE, pred: (Song) -> Boolean): List<Song> {
        if (!isConfigured()) return emptyList()
        heldList?.let { return it.asSequence().filter(pred).take(limit).mapNotNull(::withLength).toList() }
        if (LibraryIndex.count() == 0) return library().asSequence().filter(pred).take(limit).mapNotNull(::withLength).toList()
        val ids = ArrayList<String>()
        LibraryIndex.scan { s -> if (pred(s)) ids += s.videoId; ids.size < limit }
        return LibraryIndex.songs(ids).mapNotNull(::withLength)
    }

    /** BitChord Audio: the song whose id is written exactly [id] (its path written another way is another id). */
    fun exact(id: String): Song? =
        if (!isConfigured()) null else if (LibraryIndex.count() > 0) LibraryIndex.exact(id) else library().firstOrNull { it.videoId == id }

    /** A number for each file, beside its place in the library: its path's, or its length. */
    private class Column<T>(val version: String, val places: IntArray, val values: T)
    @Volatile private var paths: Column<LongArray>? = null
    @Volatile private var lengths: Column<IntArray>? = null
    private val columnLock = Any()

    /**
     * BitChord Audio: the file at [path], from the top of the drive ("Biblioteca/Pokémon/…"),
     * capitals aside: what the catalog's pages name their songs by. Only a number for each path
     * is kept (some 200 KB); the whole library was read into memory for it.
     */
    fun atPath(path: String): Song? {
        if (!isConfigured()) return null
        val key = "w:" + java.text.Normalizer.normalize(path.trim('/'), java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT)
        if (LibraryIndex.count() == 0) return library().lastOrNull { WebDavConfig.pathKey(it.videoId).lowercase(java.util.Locale.ROOT) == key }
        val known = paths()
        val wanted = hashOf(key)
        // The last one listed, as it was: two files can differ in their capitals alone.
        for (i in known.values.indices.reversed()) if (known.values[i] == wanted) {
            LibraryIndex.at(listOf(known.places[i])).firstOrNull { WebDavConfig.pathKey(it.videoId).lowercase(java.util.Locale.ROOT) == key }?.let { return it }
        }
        return null
    }

    private fun paths(): Column<LongArray> {
        val now = version()
        paths?.takeIf { it.version == now }?.let { return it }
        return synchronized(columnLock) {
            paths?.takeIf { it.version == now } ?: run {
                val at = ArrayList<Int>(LibraryIndex.count())
                val hashes = ArrayList<Long>(LibraryIndex.count())
                LibraryIndex.forEachPath { pos, key -> at += pos; hashes += hashOf(key.lowercase(java.util.Locale.ROOT)) }
                Column(now, at.toIntArray(), hashes.toLongArray()).also { paths = it }
            }
        }
    }

    private fun lengths(): Column<IntArray> {
        val now = version()
        lengths?.takeIf { it.version == now }?.let { return it }
        return synchronized(columnLock) {
            lengths?.takeIf { it.version == now } ?: run {
                val at = ArrayList<Int>(LibraryIndex.count())
                val seconds = ArrayList<Int>(LibraryIndex.count())
                LibraryIndex.forEachLength { pos, length -> at += pos; seconds += secondsOf(length) }
                Column(now, at.toIntArray(), seconds.toIntArray()).also { lengths = it }
            }
        }
    }

    private fun secondsOf(t: String) = t.split(':').mapNotNull { it.trim().toIntOrNull() }.fold(0) { a, p -> a * 60 + p }

    /**
     * BitChord Audio: the songs as long as one of [seconds] that [pred] picks, as listed. [pred]
     * sees the names and the length; the songs returned are whole.
     */
    fun ofLength(seconds: Set<Int>, pred: (Song) -> Boolean): List<Song> {
        if (!isConfigured() || seconds.isEmpty()) return emptyList()
        if (heldList != null || LibraryIndex.count() == 0) return library().filter { s -> s.durationText?.let(::secondsOf) in seconds && pred(s) }
        val all = lengths()
        val long = HashMap<Int, Int>()
        for (i in all.places.indices) if (all.values[i] in seconds) long[all.places[i]] = all.values[i]
        val picked = ArrayList<Int>()
        LibraryIndex.namesAt(long.keys.sorted()) { pos, s ->
            val t = long.getValue(pos)
            if (pred(s.copy(durationText = "%d:%02d".format(java.util.Locale.ROOT, t / 60, t % 60)))) picked += pos
        }
        return LibraryIndex.at(picked)
    }

    fun findFirst(pred: (Song) -> Boolean): Song? = findAll(1, pred).firstOrNull()

    /** BitChord Audio: the songs whose title, artist and album hold every one of [words] ([NameText.searchable]). */
    fun withWords(words: List<String>, limit: Int): List<Song> {
        if (!isConfigured()) return emptyList()
        LibraryIndex.withWords(words, limit)?.let { return it.mapNotNull(::withLength) }
        return findAll(limit) { s ->
            val text = NameText.searchable("${s.title} ${s.artist} ${s.albumName.orEmpty()}")
            words.all { it in text }
        }
    }

    private class Credits(val version: String, val byAlbum: Map<String, List<String>>)

    @Volatile private var credits: Credits? = null
    private val creditsLock = Any()

    /**
     * BitChord Audio: the library's album names, each with the artists credited on it: 7,000
     * names to compare instead of 25,000 songs, worked out once per library.
     */
    fun albumCredits(): Map<String, List<String>> {
        if (!isConfigured()) return emptyMap()
        val now = version()
        credits?.takeIf { it.version == now }?.let { return it.byAlbum }
        return synchronized(creditsLock) {
            credits?.takeIf { it.version == now }?.byAlbum
                ?: LibraryIndex.albumCredits().also { credits = Credits(now, it) }
        }
    }

    /** BitChord Audio: the songs on the albums whose name [same] accepts, whole. */
    fun onAlbums(same: (String) -> Boolean): List<Song> =
        albumCredits().keys.filter(same).flatMap(LibraryIndex::albumNamed).mapNotNull(::withLength)

    /** BitChord Audio: the songs whose album is written exactly [album], whoever they are by. */
    fun albumNamed(album: String): List<Song> = LibraryIndex.albumNamed(album)

    /**
     * BitChord Audio: what the library is now, as a short string: it changes only when the
     * listing does. What indexes built over the library are kept by — the list itself is let
     * go of between uses, so "the same list object" no longer says "the same library".
     */
    fun version(): String = LibraryIndex.signature() ?: "held:${System.identityHashCode(heldList)}"

    /** BitChord Audio: every song by its names (id, title, artist, album), without holding the list. */
    fun forEachLight(block: (Song) -> Unit) {
        if (!isConfigured()) return
        heldList?.let { list -> list.forEach(block); return }
        if (LibraryIndex.count() == 0) { library().forEach(block); return }
        LibraryIndex.scan { block(it); true }
    }

    /** BitChord Audio: whether the library has the file [id]. */
    fun has(id: String?): Boolean = LibraryIndex.has(id) || (LibraryIndex.count() == 0 && heldList?.any { it.videoId == id } == true)

    /** BitChord Audio: the whole list if it is held in memory right now (for the memory census). */
    fun held(): List<Song>? = heldList

    /** BitChord Audio: how many songs the library has, without the whole list. */
    fun count(): Int = LibraryIndex.count().takeIf { it > 0 } ?: heldList?.size ?: 0

    /**
     * The library as last known, without asking the server — what
     * [RemoteLibrarySource] matches YouTube songs against. Read from the saved
     * copy the first time.
     */
    fun library(): List<Song> {
        if (!isConfigured()) return emptyList()
        return inMemory ?: saved().orEmpty()
    }

    /** BitChord Audio: the Mac app's clean library, at the top of pCloud — never listed or written by the phone. */
    private val LIBRARY_ROOTS get() = listOf(com.music.bitchord.data.library.LibraryRoot.name)

    private val movedRoots = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * BitChord Audio: where a music folder that is gone from its address ([oldUrl], "…/Music/
     * Música/") is now — found by its name, folder by folder from the top of pCloud (four
     * levels at most, the Mac's library skipped). Remembered, and logged, so it is looked
     * for once.
     */
    private suspend fun movedFolder(oldUrl: String, username: String, password: String): String? {
        val key = oldUrl.trimEnd('/') + "/"
        movedRoots[key]?.let { return it }
        val prefs = startPrefs
        prefs?.getString("moved_root:$key", null)?.let { movedRoots[key] = it; return it }
        val name = java.text.Normalizer.normalize(android.net.Uri.decode(key.trimEnd('/').substringAfterLast('/')), java.text.Normalizer.Form.NFC)
        if (name.isBlank()) return null
        val top = runCatching { java.net.URI(WebDavConfig.normalizeUrl(AppSettings.webdavUrl.value)).let { "${it.scheme}://${it.host}/" } }.getOrNull() ?: return null
        var level = listOf(top)
        var asked = 0
        for (depth in 0 until 4) {
            val next = ArrayList<String>()
            for (dir in level) {
                if (asked++ > 160) break
                val subs = WebDavClient.listFolders(dir, username, password).getOrNull().orEmpty()
                for (e in subs) {
                    val n = java.text.Normalizer.normalize(e.displayName.ifBlank { android.net.Uri.decode(e.url.trimEnd('/').substringAfterLast('/')) }, java.text.Normalizer.Form.NFC)
                    if (depth == 0 && LIBRARY_ROOTS.any { it.equals(n, true) }) continue
                    val url = e.url.trimEnd('/') + "/"
                    if (n == name && url != key) {
                        TrackLog.d(TAG, "WebDAV: ${android.net.Uri.decode(key)} was moved — found at ${android.net.Uri.decode(url)}")
                        movedRoots[key] = url
                        prefs?.edit()?.putString("moved_root:$key", url)?.apply()
                        return url
                    }
                    next += url
                }
            }
            level = next
        }
        TrackLog.w(TAG, "WebDAV: ${android.net.Uri.decode(key)} is gone and no folder named '$name' was found")
        return null
    }

    suspend fun getSongs(): List<Song> = withContext(Dispatchers.IO) {
        val url = AppSettings.webdavUrl.value
        if (!WebDavConfig.isConfigured(url)) return@withContext emptyList()
        val username = AppSettings.webdavUsername.value
        val password = AppSettings.webdavPassword.value
        // Every enabled folder (several, with BitChord Audio's folder list);
        // a setup from before folders existed is its one URL.
        val folders = LibraryFolders.folders.value.filter { it.enabled }
            .ifEmpty { listOf(LibraryFolders.Folder("legacy", "", url, true, LibraryFolders.Kind.BOTH)) }
            // BitChord Audio: never the whole drive — a folder that is the server's root (a
            // sign-in that left the address bare, the folder list not read yet) listed every
            // folder in pCloud (thousands of requests, the memory full, playback stalled).
            // Instead: the folders your music was found in last time (since 19 Nov the library
            // was never listed again, so files moved or renamed in pCloud stayed at their old
            // address — 404s, songs that wouldn't play, download or show a cover).
            // BitChord Audio: on pCloud, songs come from the Mac's library and nowhere else, whatever
            // folders were chosen before: "Music" there is a backup of the phone, whose old FLAC
            // downloads were played and downloaded again instead of the library's files.
            .let { chosen ->
                val lyrics = chosen.filter { !it.hasMusic }
                val music = chosen.filter { it.hasMusic }
                val inside = music.filterNot { LibraryRoot.outside(it.url) }
                val root = music.firstOrNull { LibraryRoot.outside(it.url) }?.let { f -> f.copy(id = "library", url = LibraryRoot.urlOn(f.url)) }
                // The whole library already covers any folder of it.
                (if (root != null) listOf(root) else inside) + lyrics
            }
            .flatMap { f ->
                if (!isServerRoot(f.url)) return@flatMap listOf(f)
                // BitChord Audio: a folder that was moved is looked for by its name and used
                // where it is now (see [movedFolder]). The Mac app's clean library (LibraryRoot)
                // is never listed nor written to: the phone leaves it alone until it is finished.
                val known = musicRootsFromLastListing().map { movedRoots[it] ?: it }
                if (known.isEmpty()) {
                    TrackLog.w(TAG, "WebDAV: not listing ${f.url} — it is the whole drive")
                    emptyList()
                } else {
                    TrackLog.d(TAG, "WebDAV: the whole drive is chosen — listing the folders your music was in: ${known.joinToString { android.net.Uri.decode(it) }}")
                    known.mapIndexed { i, u -> f.copy(id = "${f.id}#$i", url = u) }
                }
            }
        val listed = folders.mapNotNull { folder ->
            val whole = WebDavClient.listLibrary(folder.url, username, password, maxFiles = 50_000, skip = LibraryRoot::outside)
                .onFailure { TrackLog.w(TAG, "WebDAV: listing ${folder.url} failed: ${it.message}") }
            // BitChord Audio: looked for elsewhere only when the server says it isn't there, not
            // when it doesn't answer (up to 160 more requests to a server already in trouble).
            if (whole.isFailure && whole.exceptionOrNull() !is WebDavClient.FolderGone) return@mapNotNull null
            whole.getOrNull()?.let { folder to it }
                ?: movedFolder(folder.url, username, password)?.let { now ->
                    WebDavClient.listLibrary(now, username, password, maxFiles = 50_000, skip = LibraryRoot::outside).getOrNull()?.let { folder.copy(url = now) to it }
                }
                ?: repaired(folder, username, password)?.let { fixed ->
                    WebDavClient.listLibrary(fixed.url, username, password, maxFiles = 50_000, skip = LibraryRoot::outside).getOrNull()?.let { fixed to it }
                }
        }
        if (listed.isEmpty()) return@withContext emptyList()
        val autoLyrics = autoLyricsFolders(username, password).filterNot(::isServerRoot)
            .mapNotNull { WebDavClient.listLibrary(it, username, password).getOrNull() }
        roots = listed.filter { it.first.hasMusic }.map { WebDavConfig.normalizeUrl(it.first.url).trimEnd('/') + "/" }
        val music = listed.filter { it.first.hasMusic }.map { it.second }
        val listing = WebDavClient.Listing(
            // BitChord Audio: by the decoded path — two folders that overlap
            // list the same file with its name escaped differently
            // ("[nZk]" / "%5BnZk%5D"), and it showed twice everywhere.
            audio = music.flatMap { it.audio }.distinctBy { android.net.Uri.decode(it.url) },
            images = music.flatMap { it.images }.distinctBy { it.url },
            // Lyrics from every folder, music and lyrics alike, first folder first.
            lyrics = (listed.flatMap { it.second.lyrics } + autoLyrics.flatMap { it.lyrics }).distinctBy { it.url },
            tables = (listed.flatMap { it.second.tables } + autoLyrics.flatMap { it.tables }).distinctBy { it.url },
        )
        lastListing = listing
        saveSizes(listing.audio)
        listing.tables.forEach { readAliasTable(it.url, username, password) }
        siblingTables(username, password).forEach { readAliasTable(it, username, password) }
        val songs = songsOf(listing)
        // BitChord Audio: a listing that comes back empty over a library that wasn't is a
        // server hiccup or a moved folder, not ten thousand songs deleted: the last library stays.
        if (songs.isEmpty() && count() > 0) {
            TrackLog.w(TAG, "WebDAV: listing came back empty; keeping the ${count()} songs listed before")
            lastListing = null
            return@withContext library()
        }
        registerLyrics(listing)
        publishLyrics(listing.lyrics.map { it.url })
        inMemory = songs
        LibraryIndex.replaceAll(songs)
        dropOldCopy()
        // BitChord Audio: likes of files that have moved or been renamed, moved to them.
        // Only over a listing that reached every folder and stopped at no file limit.
        val complete = listed.size == folders.size && music.all { it.audio.size < 50_000 }
        lastComplete = complete
        runCatching { com.music.bitchord.data.LocalLikes.relink(songs, complete) }
            .onFailure { TrackLog.w(TAG, "likes: relinking failed: ${it.message}") }
        readMissingTags(listing.audio, username, password)
        startPrefs?.edit()?.putLong("listed_at", System.currentTimeMillis())?.apply()
        // Liked Music's best sources: only songs not worked out before.
        com.music.bitchord.data.sources.SourceMap.fill()
        songs
    }

    @Volatile
    private var lastListing: WebDavClient.Listing? = null

    /** The music folders' roots, so a file's artist folder can be told apart. */
    @Volatile
    private var roots: List<String> = emptyList()

    private fun songsOf(listing: WebDavClient.Listing): List<Song> {
        val artByDir = listing.images.groupBy { dirKey(it.url) }
        // BitChord Audio: the Mac's artist and album of a file, before its tags.
        val official = com.music.bitchord.data.library.LibraryLinks.fileNames()
        return listing.audio.map { entry ->
            val tags = RemoteTagStore.get(entry.url, stamp(entry))
            val named = entry.toSong()
            val tagged = tags?.let { named.withTags(it) } ?: named
            val song = official[WebDavConfig.pathKey(tagged.videoId)]?.let { (artist, album) ->
                tagged.copy(artist = artist.ifBlank { tagged.artist }, albumName = if (album == null) tagged.albumName else album.takeIf { it.isNotEmpty() })
            } ?: tagged
            // Covers: "cover - <Album>.jpg" beside the file or one folder up
            // (your layout files them in the artist folder), else any cover.
            val nearby = artByDir[dirKey(entry.url)].orEmpty() + artByDir[parentDirKey(entry.url)].orEmpty()
            // BitChord Audio: the picture inside the file first, the song's own; then the cover the
            // library chose for its folder (covers.json), then a picture file beside it.
            val folder = com.music.bitchord.data.library.LibraryCovers.coverFor(entry.url) ?: artworkFor(entry.url, nearby, song.albumName)
            song.copy(thumbnailUrl = folder?.let { com.music.bitchord.data.remote.RemoteArtworkStore.embeddedUrlFor(song.videoId, it) })
        }.let { songs ->
            // BitChord Audio: "Inuyasha Openings" in a file's tag is no album: its release's name.
            val real = LibraryNames.realAlbums(songs, official)
            if (real.isEmpty()) songs else songs.map { s -> if (s.videoId in real) s.copy(albumName = real[s.videoId]) else s }
        }
    }

    /**
     * The last listing again with the tags read since, without asking the
     * server — what an open page swaps to as [changes] ticks. Saved as the
     * new copy too, so the next visit opens with the tags already in.
     */
    suspend fun relabeled(): List<Song>? = withContext(Dispatchers.IO) {
        // Its tags all read, the listing is let go of: the library's database has them.
        val listing = lastListing ?: return@withContext library().takeIf { it.isNotEmpty() }
        songsOf(listing).also { songs ->
            inMemory = songs
            LibraryIndex.replaceAll(songs)
        }
    }

    suspend fun testConnection(
        url: String,
        username: String,
        password: String,
    ): Result<Unit> = PcloudHealth.reset().let { WebDavClient.testConnection(url, username, password)
        .onFailure { TrackLog.w(TAG, "WebDAV: connection test to $url failed: ${it.message}") }
        .onSuccess { TrackLog.d(TAG, "WebDAV: connection test to $url ok") }
    }

    /**
     * A file's best guess from its name and place, for before (or without)
     * its tags. Reads the layouts a collection grows into:
     * `Artist/Album/01 Title.mp3`, `Artist - Title.mp3`, `Title - Artist.mp3`,
     * and `01. Title - Artist - Album - Year.mp3` — including the romanized
     * and original title side by side (`Natsu No Ringo - 夏の林檎 - Kalafina - …`),
     * whose spare names go to [fileNameAliases]. The artist folder (the first
     * folder under a music folder) decides which part is the artist.
     */
    fun WebDavClient.Entry.toSong(artworkUrl: String? = null): Song {
        val fileName = displayName.ifBlank { decodedLast(url) }
        val parsed = FileName.parse(fileName, artistFolder(url), albumFolderOf(url))
        fileNameAliases[WebDavConfig.idFor(url)] = parsed.alternatives
        // BitChord Audio: a library file whose artist isn't its folder's is read the library's way
        // ("K-On! - OP01 - Title - Artist - …"), not by the place of its parts.
        val folder = artistFolder(url)
        val byFolder = parsed.artist != null && folder != null && !LibraryNames.isSorting(folder) && FileName.key(folder).let { it == FileName.key(parsed.artist) && it in FileName.key(fileName) }
        LibraryNames.pathOf(WebDavConfig.idFor(url))?.takeUnless { byFolder }?.let { path ->
            return WebDavConfig.songFor(url, LibraryNames.of(path).album ?: albumFolderOf(url)).copy(trackNumber = parsed.track, thumbnailUrl = artworkUrl)
        }
        return WebDavConfig.songFor(url, albumName = parsed.album ?: albumFolderOf(url)).copy(
            title = parsed.title,
            artist = parsed.artist ?: WebDavConfig.songFor(url).artist,
            trackNumber = parsed.track,
            thumbnailUrl = artworkUrl,
        )
    }

    /** Spare names a file's own name gave for its song (a romaji title beside the original). */
    private val fileNameAliases = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** [this] with whatever its file's tags say, keeping the guesses where they say nothing. */
    private fun Song.withTags(t: RemoteTags.Tags): Song {
        val guessed = this
        val song = copy(
            title = t.title?.takeIf(::named) ?: title,
            artist = artistOf(t, artist),
            albumName = t.album?.takeIf { named(it) && !discFolder(it) } ?: albumName,
            trackNumber = t.trackNumber ?: trackNumber,
            durationText = t.durationMs?.let(::formatDuration) ?: durationText,
            sourceQuality = t.qualityLabel ?: sourceQuality,
            sourceHiRes = t.hiRes,
        )
        // Every other name this song goes by: the tags' own alternatives, the
        // file name's spare titles, and the file name's title when the tags
        // chose another (the romaji one, usually, against a Japanese tag).
        val alts = (t.altTitles + fileNameAliases[videoId].orEmpty() + listOf(guessed.title))
            .filter { FileName.key(it) != FileName.key(song.title) && FileName.key(it).isNotEmpty() }
            .distinctBy(FileName::key)
        if (alts.isNotEmpty() || t.altArtists.isNotEmpty()) {
            com.music.bitchord.data.lyrics.LyricAliases.fromTags(song.videoId, alts, t.altArtists)
        }
        return song
    }

    /**
     * BitChord Audio: the artist from the tags, unless the library's own file name says better.
     * The file names follow one convention ("NN - Title - Artist - … - Year"), the tags don't
     * always: a series or "Anime" as the artist (a folder of the path), or a group's members
     * ("Wakana Ootaki, Keiko Kubota, Hikaru") where the file and its artist folder say Kalafina.
     */
    private fun Song.artistOf(t: RemoteTags.Tags, fileArtist: String): String {
        val tag = t.artist?.takeIf(::named) ?: t.albumArtist?.takeIf(::named) ?: return fileArtist
        val file = fileArtist.takeIf { named(it) && FileName.key(it).isNotEmpty() } ?: return tag
        val tagKey = FileName.key(tag)
        val fileKey = FileName.key(file)
        if (tagKey == fileKey) return tag
        val url = WebDavConfig.fileUrlOf(videoId) ?: return tag
        val folders = url.substringAfter("://").split('/').drop(1).dropLast(1)
            .mapTo(HashSet()) { FileName.key(runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)) }
        // The tag names a folder of the path (the series, "Anime") the file name doesn't give as the artist.
        if (tagKey in folders || LibraryNames.isSorting(tag)) return if (fileKey in folders && fileKey != FileName.key(artistFolder(url).orEmpty())) tag else file
        // The file name's artist is its artist folder, and the tag doesn't name it (its members, a real name).
        val folderArtist = artistFolder(url)?.let(FileName::key)
        if (folderArtist != null && folderArtist == fileKey && fileKey !in tagKey) return file
        return tag
    }

    /** The first folder under the music folder this file is in: the artist, in an artist-first layout. */
    /**
     * The artist folder a file sits in ("Donny Montell" for
     * Donny Montell/Donny Montell/04. Nenuleisk akių….mp3) — the name you
     * filed the artist under, which can differ from the tags (a real name).
     */
    fun artistFolderOf(videoId: String): String? = WebDavConfig.fileUrlOf(videoId)?.let(::artistFolder)

    private fun artistFolder(fileUrl: String): String? {
        val known = roots.ifEmpty {
            LibraryFolders.musicFolders().map { WebDavConfig.normalizeUrl(it.url).trimEnd('/') + "/" }
                .ifEmpty { listOf(WebDavConfig.normalizeUrl(AppSettings.webdavUrl.value).trimEnd('/') + "/") }
        }
        val root = known.firstOrNull { fileUrl.startsWith(it) } ?: return null
        val rel = fileUrl.removePrefix(root).split('/').filter { it.isNotEmpty() }
        if (rel.size < 2) return null
        return runCatching { URLDecoder.decode(rel[0], "UTF-8") }.getOrNull()
    }

    private fun decodedLast(url: String): String =
        runCatching { URLDecoder.decode(url.trimEnd('/').substringAfterLast('/'), "UTF-8") }
            .getOrDefault(url.substringAfterLast('/'))

    private fun formatDuration(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = total % 3600 / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun stamp(entry: WebDavClient.Entry) = RemoteTagStore.Stamp(entry.size, entry.modified)

    /**
     * Reads the tags of every file not read before, a few at a time, then
     * bumps [changes] so an open page lists again with them. One run at a
     * time; a new listing replaces a run still going.
     */
    private fun readMissingTags(audio: List<WebDavClient.Entry>, username: String, password: String) {
        val missing = audio.filter { RemoteTagStore.get(it.url, stamp(it)) == null }
        startPrefs?.edit()?.putBoolean("tags_pending", missing.isNotEmpty())?.apply()
        if (missing.isEmpty()) { lastListing = null; return }
        tagJob?.cancel()
        tagJob = scope.launch {
            TrackLog.d(TAG, "WebDAV: reading tags of ${missing.size} files")
            val gate = Semaphore(TAG_READ_PARALLELISM)
            var done = 0
            _tagProgress.value = 0 to missing.size
            val jobs = missing.map { entry ->
                launch {
                    gate.withPermit {
                        readTags(entry, username, password)
                        synchronized(this@WebDavRepository) {
                            done++
                            _tagProgress.value = done to missing.size
                            // Saved and shown in batches, so a long first read
                            // isn't lost to a closed app and fills in as it goes.
                            if (done % 100 == 0) {
                                RemoteTagStore.flush()
                                _changes.value += 1
                            }
                        }
                    }
                }
            }
            jobs.forEach { it.join() }
            RemoteTagStore.flush()
            startPrefs?.edit()?.putBoolean("tags_pending", false)?.apply()
            _tagProgress.value = null
            // The library rows carry the new tags (bitrates) without a page
            // having to be opened for it.
            runCatching { relabeled() }
            lastListing = null
            _changes.value += 1
        }
    }

    /** Reads and keeps the tags of one file. */
    private suspend fun readTags(entry: WebDavClient.Entry, username: String, password: String) {
        // Failures are not stored: a network blip shouldn't mark a file as having no tags for good.
        val head = WebDavClient.readHead(entry.url, username, password, RemoteTags.HEAD_BYTES).getOrNull() ?: return
        var tags = RemoteTags.parse(head, entry.size) ?: RemoteTags.Tags()
        // A cover larger than the first read pushes the MP3
        // frames past it: a few KB from where they start.
        tags.audioOffset?.let { offset ->
            WebDavClient.readRange(entry.url, username, password, offset, MPEG_PROBE_BYTES).getOrNull()
                ?.let { tags = RemoteTags.completeMpeg(tags, it, entry.size) }
        }
        // 0 = "looked, couldn't tell": not read again on every listing.
        val kbps = tags.kbps ?: if (!tags.lossless && tags.codec != null) 0 else null
        val before = RemoteTagStore.stampOf(entry.url)
        val old = if (before != null && !sameFile(before, entry)) RemoteTagStore.lastOf(entry.url) else null
        RemoteTagStore.put(entry.url, stamp(entry), tags.copy(audioOffset = null, kbps = kbps))
        if (old != null) ChangedFiles.changed(entry.url, old, tags)
    }

    /** BitChord Audio: the songs of the library's folder [folder] (relative to it), its discs' too. */
    fun inFolder(folder: String): List<Song> = LibraryIndex.under(LibraryRoot.name + "/" + folder).values.mapNotNull(::song)

    /** Whether [entry] is still the file of [stamp]: the size, and the date however it is written. */
    private fun sameFile(stamp: RemoteTagStore.Stamp, entry: WebDavClient.Entry): Boolean {
        if (stamp.size != entry.size) return false
        val a = WebDavClient.dateOf(stamp.modified); val b = WebDavClient.dateOf(entry.modified)
        return a == null || b == null || a == b
    }

    /** BitChord Audio: the song of the file at [url], from the tags read of it, else its name. */
    fun fileSong(url: String, album: String? = null): Song {
        song(WebDavConfig.idFor(url))?.let { return it }
        val named = WebDavConfig.songFor(url, album)
        val song = RemoteTagStore.lastOf(url)?.let { named.withTags(it) } ?: named
        return song.copy(thumbnailUrl = com.music.bitchord.data.remote.RemoteArtworkStore.embeddedUrlFor(song.videoId))
    }

    // ── BitChord Audio: an artist's folders, looked at when their page opens ──

    private val looked = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lookLock = kotlinx.coroutines.sync.Mutex()
    private const val LOOK_EVERY_MS = 2 * 60_000L
    private const val LOOK_FILES = 200
    /** A folder's listing takes some memory for a moment: with little left it waits for the night. */
    private const val LOOK_UNDER_MB = 430

    /**
     * What is new in pCloud for [artist] since the library was last listed (at night): their
     * folders are asked for whole, one request each, and only the files not known yet are read.
     * Returns whether the library, or which folders are new ([ArtistFolders]), changed.
     */
    suspend fun lookFor(artist: String): Boolean = withContext(Dispatchers.IO) {
        if (!isConfigured() || artist.isBlank() || LibraryIndex.count() == 0) return@withContext false
        val base = com.music.bitchord.data.catalog.SeriesCatalog.libraryUrl() ?: return@withContext false
        if (PcloudPreset.hostOf(base) == null) return@withContext false
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        lookLock.withLock {
            val folders = com.music.bitchord.data.OwnLibrary.songsBy(artist).mapNotNull { com.music.bitchord.data.library.Releases.folderOf(it.videoId) }
            val same = com.music.bitchord.data.OwnLibrary::samePerson
            var roots = ArtistFolders.rootsOf(artist, folders, same)
            // None of their own yet: one just made for them, at the top or among the other artists.
            if (roots.none { same(artist, it.substringAfterLast('/')) }) roots = roots + newFolderOf(artist, base, user, pass, same)
            var changed = false
            for (root in roots) {
                val now = System.currentTimeMillis()
                if (now - (looked[root] ?: 0L) < LOOK_EVERY_MS) continue
                if (com.music.bitchord.data.MemoryWatch.usedMb() > LOOK_UNDER_MB) break
                val tree = WebDavClient.tree(base + com.music.bitchord.data.catalog.SeriesCatalog.encodePath(root) + "/", user, pass)
                    .onFailure { TrackLog.w(TAG, "artist folders: '$root' couldn't be looked at: ${it.message}") }.getOrNull() ?: continue
                looked[root] = now
                if (take(root, tree, user, pass)) changed = true
            }
            if (runCatching { lookOnline(artist, base, user, pass, same) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(false)) changed = true
            scope.launch { ChangedFiles.sync() }
            changed
        }
    }

    /** The library's folder [root] listed now and what is new in it taken in, whoever it belongs to: a file was just put there. */
    suspend fun lookAt(root: String): Boolean = withContext(Dispatchers.IO) {
        val base = com.music.bitchord.data.catalog.SeriesCatalog.libraryUrl() ?: return@withContext false
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        lookLock.withLock {
            val tree = WebDavClient.tree(base + com.music.bitchord.data.catalog.SeriesCatalog.encodePath(root) + "/", user, pass)
                .onFailure { TrackLog.w(TAG, "artist folders: '$root' couldn't be looked at: ${it.message}") }.getOrNull() ?: return@withLock false
            take(root, tree, user, pass)
        }
    }

    @Volatile private var onlineFolders: List<String> = emptyList()

    /** The same for the folder of [artist] in OnlineOnly, which the library doesn't list. */
    private suspend fun lookOnline(artist: String, base: String, user: String, pass: String, same: (String, String) -> Boolean): Boolean {
        val catalog = com.music.bitchord.data.catalog.SeriesCatalog
        val top = base.trimEnd('/').substringBeforeLast('/') + "/"
        val now = System.currentTimeMillis()
        if (now - (looked[ArtistFolders.ONLINE] ?: 0L) > 10 * 60_000L) {
            onlineFolders = WebDavClient.listFolders(top + ArtistFolders.ONLINE + "/", user, pass).getOrNull()?.map { it.displayName } ?: return false
            looked[ArtistFolders.ONLINE] = now
        }
        val people = com.music.bitchord.data.library.ArtistPages.sharingFolder(artist)
        var changed = false
        for (name in onlineFolders.filter { f -> people.any { same(it, f) } }) {
            val root = ArtistFolders.ONLINE + "/" + java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC)
            if (now - (looked[root] ?: 0L) < LOOK_EVERY_MS) continue
            if (com.music.bitchord.data.MemoryWatch.usedMb() > LOOK_UNDER_MB) break
            val tree = WebDavClient.tree(top + catalog.encodePath(root) + "/", user, pass)
                .onFailure { TrackLog.w(TAG, "artist folders: '$root' couldn't be looked at: ${it.message}") }.getOrNull() ?: continue
            looked[root] = now
            val audio = tree.filter { !it.isCollection && "/." !in it.url && WebDavConfig.isAudioFile(it.displayName) }
                .associateBy { WebDavConfig.pathKey(WebDavConfig.idFor(it.url)).removePrefix("w:") }
                // Written as the pages write it ("(Sample)", not "%28Sample%29"): the tags are kept by the address.
                .mapValues { (path, e) -> e.copy(url = top + catalog.encodePath(path)) }
            if (audio.isEmpty()) continue
            val laidOut = com.music.bitchord.data.library.ArtistPages.laidOutFiles()
            val saved = com.music.bitchord.download.Downloads.saved.value.keys.filter(WebDavConfig::isWebDavId)
                .associateBy { WebDavConfig.pathKey(it).removePrefix("w:") }.filterKeys { it.startsWith("$root/") }
            if (ArtistFolders.keepOnline(root, audio.mapValues { it.value.created ?: 0L }, laidOut + saved.keys, laidOut)) changed = true
            val moved = ArtistFolders.moved()
            val shown = ArtistFolders.online().mapTo(HashSet()) { it.folder } + moved.values + saved.keys
            // Only what a page shows, or the phone has: not the folder's thousands.
            val unread = audio.filterKeys { it in shown || RemoteTagStore.stampOf(audio.getValue(it).url) != null }.values
                .filter { e -> RemoteTagStore.stampOf(e.url)?.let { !sameFile(it, e) } ?: true }
            if (unread.isNotEmpty()) {
                readAll(unread, user, pass)
                changed = true
            }
            for ((path, id) in saved) moved[path]?.takeIf { it.isNotEmpty() }?.let { audio[it] }?.let { ChangedFiles.replaced(id, WebDavConfig.idFor(it.url)) }
            TrackLog.d(TAG, "artist folders: '$root' — ${audio.size} songs, ${unread.size} new or changed, ${moved.count { it.key.startsWith("$root/") }} no longer there")
        }
        return changed
    }

    /** The tags of [files], a few at a time; what isn't read in time waits for the night, or the next look. */
    private suspend fun readAll(files: List<WebDavClient.Entry>, user: String, pass: String) {
        val gate = Semaphore(TAG_READ_PARALLELISM)
        kotlinx.coroutines.withTimeoutOrNull(60_000) {
            kotlinx.coroutines.coroutineScope {
                files.take(LOOK_FILES).forEach { e -> launch { gate.withPermit { readTags(e, user, pass) } } }
            }
        }
        RemoteTagStore.flush()
    }

    private suspend fun newFolderOf(artist: String, base: String, user: String, pass: String, same: (String, String) -> Boolean): List<String> {
        val key = "?$artist"
        val now = System.currentTimeMillis()
        if (now - (looked[key] ?: 0L) < LOOK_EVERY_MS) return emptyList()
        val top = WebDavClient.listFolders(base, user, pass).getOrNull()?.map { it.displayName } ?: return emptyList()
        looked[key] = now
        top.firstOrNull { same(artist, it) }?.let { return listOf(it) }
        val others = top.firstOrNull(ArtistFolders::isOtherArtists) ?: return emptyList()
        return WebDavClient.listFolders(base + com.music.bitchord.data.catalog.SeriesCatalog.encodePath(others) + "/", user, pass).getOrNull()
            ?.firstOrNull { same(artist, it.displayName) }?.let { listOf("$others/${it.displayName}") }.orEmpty()
    }

    /** [tree], what pCloud has under [root] now, into the library. [again]: also the covers, the lyrics and the tags not read before. */
    private suspend fun take(root: String, tree: List<WebDavClient.Entry>, user: String, pass: String, again: Boolean = false): Boolean {
        val shown = tree.filterNot { "/." in it.url }
        val files = shown.filterNot { it.isCollection }
        val audio = files.filter { WebDavConfig.isAudioFile(it.displayName) }
        val newFolders = ArtistFolders.keep(root, shown)
        val known = LibraryIndex.under(LibraryRoot.name + "/" + root)
        val here = audio.associateBy { WebDavConfig.pathKey(WebDavConfig.idFor(it.url)) }
        val added = here.filterKeys { it !in known }.values.filterNot { LibraryIndex.has(WebDavConfig.idFor(it.url)) }
        // Moved, renamed or deleted. Never on an answer with no music at all, unless pCloud's history says it changed.
        val gone = if (audio.isEmpty() && !again) emptySet() else known.filterKeys { it !in here }.values.toSet()
        // The same file with something else in it: a preview replaced by the song, an MP3 by a FLAC.
        val changed = here.filterKeys { it in known }.values.filter { e -> RemoteTagStore.stampOf(e.url)?.let { !sameFile(it, e) } ?: again }
        if (again) {
            registerLyrics(WebDavClient.Listing(audio, emptyList(), files.filter(::isLyrics)))
            // Whose cover beside them is another now, or gone.
            val pictures = files.filter { WebDavClient.isImageFile(it.displayName) }
            val same = here.filterKeys { it in known }.values - changed.toSet()
            val redone = songsOf(WebDavClient.Listing(same, pictures)).filter { s -> song(s.videoId)?.let { it.thumbnailUrl != s.thumbnailUrl } == true }
            if (redone.isNotEmpty() && LibraryIndex.rewrite(redone)) heldList = null
        }
        if (added.isEmpty() && gone.isEmpty() && changed.isEmpty()) return newFolders
        // What isn't read in time goes in by its file name.
        readAll(added.filter { RemoteTagStore.get(it.url, stamp(it)) == null } + changed, user, pass)
        if (added.any { RemoteTagStore.get(it.url, stamp(it)) == null }) lookAgain(root)
        if (gone.isNotEmpty()) LibraryIndex.removeAll { it in gone }
        val reread = changed.filter { RemoteTagStore.get(it.url, stamp(it)) != null }
        val pictures = files.filter { WebDavClient.isImageFile(it.displayName) }
        if (reread.isNotEmpty()) LibraryIndex.rewrite(songsOf(WebDavClient.Listing(reread, pictures)))
        if (added.isNotEmpty()) {
            val listing = WebDavClient.Listing(
                audio = added,
                images = pictures,
                lyrics = files.filter(::isLyrics),
            )
            LibraryIndex.add(songsOf(listing))
            registerLyrics(listing)
        }
        heldList = null
        TrackLog.d(TAG, "artist folders: '$root' — ${added.size} new files, ${changed.size} changed, ${gone.size} no longer there: ${added.mapNotNull { com.music.bitchord.data.library.Releases.folderOf(WebDavConfig.idFor(it.url)) }.distinct().take(6)}")
        _changes.value += 1
        return true
    }

    private fun isLyrics(e: WebDavClient.Entry) = e.displayName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in SidecarLyrics.EXTENSIONS

    /** Pairs each `.lrc` with the track of the same name in the same folder. */
    private fun registerLyrics(listing: WebDavClient.Listing) {
        if (listing.lyrics.isEmpty()) return
        val byBase = listing.lyrics.associateBy { baseKey(it.url) }
        listing.audio.forEach { entry ->
            byBase[baseKey(entry.url)]?.let { lrc ->
                SidecarLyrics.registerRemote(WebDavConfig.idFor(entry.url), lrc.url)
            }
        }
    }

    /** The URL without its extension, lower-cased: `…/Album/01 Song` for `01 Song.flac` and `01 Song.lrc`. */
    private fun baseKey(url: String): String =
        url.substringBeforeLast('.').lowercase(java.util.Locale.ROOT)

    /**
     * The cover for a track: a picture filed beside it. Embedded pictures
     * inside the audio itself are not read — that would be a ranged fetch per
     * track at list time. See [RemoteArtwork][com.music.bitchord.data.remote.RemoteArtwork].
     */
    fun artworkFor(fileUrl: String, siblings: List<WebDavClient.Entry>, album: String? = null): String? {
        if (siblings.isEmpty()) return null
        // "cover - <Album>.jpg" (or any picture named after the album) first.
        val albumKey = album?.let(FileName::key)?.takeIf { it.isNotEmpty() }
        if (albumKey != null) {
            siblings.firstOrNull { pic ->
                val stem = FileName.key(decodedLast(pic.url).substringBeforeLast('.').removePrefix("cover - ").removePrefix("Cover - "))
                stem == albumKey
            }?.let { return it.url }
        }
        // Otherwise only pictures in the file's own folder: one up holds every
        // album's cover, and any of them would be a guess.
        val own = siblings.filter { dirKey(it.url) == dirKey(fileUrl) }
        return com.music.bitchord.data.remote.RemoteArtwork.pick(own.map { it.url })
    }

    private fun parentDirKey(fileUrl: String): String = dirKey(dirKey(fileUrl).let { "https://$it" })

    private fun dirKey(fileUrl: String): String = runCatching {
        val uri = java.net.URI(fileUrl)
        "${uri.host.orEmpty()}${uri.path.orEmpty().trimEnd('/').substringBeforeLast('/', "")}"
    }.getOrDefault(fileUrl.substringBeforeLast('/'))

    private fun splitTitle(base: String): Pair<String?, String?> {
        return if (" - " in base) {
            val parts = base.split(" - ", limit = 2)
            parts[0].trim().takeIf { it.isNotBlank() } to parts[1].trim().takeIf { it.isNotBlank() }
        } else {
            null to base.trim().takeIf { it.isNotBlank() }
        }
    }

    /**
     * BitChord Audio: the folder a file's album is read from, when nothing else says it. A file
     * loose in an artist's folder is on no album: that folder is the artist, not a release.
     */
    internal fun albumFolderOf(fileUrl: String): String? =
        if (LibraryNames.pathOf(WebDavConfig.idFor(fileUrl))?.count { it == '/' } == 1) null else parentFolderName(fileUrl)

    internal fun parentFolderName(fileUrl: String): String? = runCatching {
        val path = java.net.URI(fileUrl).path.orEmpty().trimEnd('/')
        val dir = path.substringBeforeLast('/', "")
        val parent = URLDecoder.decode(dir.substringAfterLast('/').trim(), "UTF-8")
        // "Album/Disc 2/01 x.flac": the album is the folder above the disc's.
        if (discFolder(parent)) URLDecoder.decode(dir.substringBeforeLast('/', "").substringAfterLast('/').trim(), "UTF-8").takeIf { it.isNotBlank() }
        else parent.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** BitChord Audio: a name that names nothing — "Unknown artist", "Unknown album", "Track 01". */
    private val NOBODY = Regex("""(?i)^\s*(unknown(\s+(artist|album|title))?|<unknown>|desconocid[oa]|artista desconocido|álbum desconocido|various|n/?a|untitled|track\s*\d+|pista\s*\d+)\s*$""")
    fun named(s: String) = s.isNotBlank() && !NOBODY.matches(s)

    /** A disc folder or tag ("Disc 2", "CD1", "Disk 1"), not an album. */
    private val DISC = Regex("""(?i)^\s*(disc|disk|cd|dvd|bd)\s*[-_.]?\s*\d+\s*$""")
    fun discFolder(s: String) = DISC.matches(s)
}
