package com.music.bitchord.download

import com.music.bitchord.data.LocalLikes
import com.music.bitchord.data.library.LibraryLinks
import com.music.bitchord.data.sources.NotSame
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
                    _ids.value = withCopies(keys, links)
                }
        }
    }

    /** BitChord Audio: each download's other copies, worked out once per download (and per links/NotSame version). */
    private val copiesOf = HashMap<String, List<String>>()
    @Volatile private var copiesFor = ""

    private fun withCopies(keys: Set<String>, links: Map<String, String>): Set<String> {
        if (keys.isEmpty()) return keys
        val out = HashSet<String>(keys.size * 3)
        out.addAll(keys)
        runCatching {
            val v = "${LibraryLinks.version.value}|${NotSame.version.value}|${refresh.value}"
            if (v != copiesFor) { copiesOf.clear(); copiesFor = v }
            copiesOf.keys.retainAll(keys)
            for (k in keys) {
                val copies = copiesOf.getOrPut(k) {
                    val rec = LibraryLinks.recFor(k)
                    if (rec == null || LibraryLinks.isOtherRecordingId(rec, k)) {
                        emptyList()
                    } else {
                        (rec.ytm + listOfNotNull(LibraryLinks.fileIdOf(rec.file)))
                            .filter { c -> c != k && !NotSame.blocked(k, c) && !LibraryLinks.isOtherRecordingId(rec, c) }
                    }
                }
                out.addAll(copies)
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
