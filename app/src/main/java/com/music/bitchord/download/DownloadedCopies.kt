package com.music.bitchord.download

import com.music.bitchord.data.AlbumAppearances
import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.NotSame
import com.music.bitchord.data.sources.OwnFileMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch

/**
 * BitChord Audio: every id that has a copy on the phone — the downloads themselves, and the
 * other ids of the same recording (your file's YouTube song, the file of a YouTube song). Worked
 * out once, off the screen, whenever the downloads or the links change; a row only looks its id
 * up. Worked out inside each row before, it rebuilt 4,000 pCloud addresses per row on the
 * thread that draws, and froze the liked list.
 */
object DownloadedCopies {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + com.music.bitchord.data.JobCost("DownloadedCopies"))
    private val _ids = MutableStateFlow<Set<String>>(emptySet())
    val ids: StateFlow<Set<String>> = _ids.asStateFlow()
    private val refresh = MutableStateFlow(0)
    @Volatile private var started = false

    /** Recomputes downloaded copies (e.g. after learning a track is a different version/length). */
    fun invalidate() {
        refresh.value++
    }

    @OptIn(FlowPreview::class)
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(Downloads.saved, LocalLikes.links, LibraryLinks.version, NotSame.version, refresh) { saved, links, _, _, _ ->
                saved.keys to links
            }
                .debounce(1_000)
                .collect { (keys, links) ->
                    // The downloads at once; their other copies a moment later.
                    if (_ids.value.isEmpty()) _ids.value = keys
                    _ids.value = judged.pass { withCopies(keys, links) }
                }
        }
    }

    /** BitChord Audio: each download's other copies, worked out once per download (and per links/NotSame version). */
    private val copiesOf = HashMap<String, List<String>>()
    @Volatile private var copiesFor = ""
    /** The names compared for it, kept when the links or what you set apart change: every change had all the downloads compared again. */
    private val judged = LibraryLinks.Verdicts()

    /** The downloads by every name of theirs, for [copyOf]; made again when they change. */
    private class Named(val of: Map<String, String>, val byName: Map<String, List<Song>>)
    @Volatile private var named: Named? = null

    private fun named(): Map<String, List<Song>> {
        val saved = Downloads.saved.value
        named?.takeIf { it.of === saved }?.let { return it.byName }
        return synchronized(this) {
            named?.takeIf { it.of === saved }?.let { return@synchronized it.byName }
            val out = HashMap<String, MutableList<Song>>()
            for (id in saved.keys) {
                val song = Downloads.recordedSong(id) ?: continue
                OwnFileMatcher.titleKeys(song.title).forEach { out.getOrPut(it) { ArrayList(1) } += song }
            }
            out.also { named = Named(saved, it) }
        }
    }

    /** What [copyOf] found by name, by the song's id: that download plays for it ([Downloads.playableCopyOf]). */
    private val found = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun foundFor(id: String): String? = found[id]?.takeIf { !NotSame.blocked(id, it) }

    /**
     * BitChord Audio: the id [song] has a download under: one of its own, that of the liked copy its
     * star stands for, or a download of its name and artist that is the same recording. The links
     * don't tie a single's song to the compilation's, and the star, which goes by the name too, said
     * liked where this mark said not downloaded. Reads names: never on the thread that draws.
     */
    fun copyOf(song: Song): String? {
        if (song.videoId in _ids.value) return song.videoId
        val copy = runCatching { AlbumAppearances.likedCopy(song)?.videoId }.getOrNull()?.takeIf { it in _ids.value }
            ?: runCatching {
                val byName = named()
                OwnFileMatcher.titleKeys(song.title).asSequence().flatMap { byName[it].orEmpty() }
                    .firstOrNull { OwnFileMatcher.sameArtist(song.artist, it.artist) && AlbumAppearances.same(song, it) }?.videoId
            }.getOrNull()
        if (copy == null) found.remove(song.videoId) else found[song.videoId] = copy
        return copy
    }

    /** BitChord Audio: drops rebuildable name/verdict caches under memory pressure without flashing badges. */
    fun releaseCaches() {
        named = null
        judged.clear()
        found.clear()
    }

    private fun withCopies(keys: Set<String>, links: Map<String, String>): Set<String> {
        if (keys.isEmpty()) return keys
        val out = HashSet<String>(keys.size * 3)
        out.addAll(keys)
        runCatching {
            val v = "${LibraryLinks.version.value}|${NotSame.version.value}|${refresh.value}"
            if (v != copiesFor) { copiesOf.clear(); copiesFor = v }
            copiesOf.keys.retainAll(keys)
            val missing = keys.filter { it !in copiesOf }
            if (missing.isNotEmpty()) {
                // BitChord Audio: batch lookup (~11 chunked queries instead of ~4,051 individual SQLite queries).
                val recs = LibraryLinks.recsForBatch(missing)
                for (k in missing) {
                    val rec = recs[k]
                    copiesOf[k] = if (rec == null || LibraryLinks.isOtherRecordingId(rec, k)) {
                        emptyList()
                    } else {
                        (rec.ytm + listOfNotNull(LibraryLinks.fileIdOf(rec.file)))
                            .filter { c -> c != k && !NotSame.blocked(k, c) && !LibraryLinks.isOtherRecordingId(rec, c) }
                    }
                }
            }
            for (k in keys) {
                copiesOf[k]?.let(out::addAll)
            }
            for ((file, yt) in links) {
                if (NotSame.blocked(file, yt)) continue
                if (file in keys) out.add(yt)
                if (yt in keys) out.add(file)
            }
        }
        return out
    }
}
