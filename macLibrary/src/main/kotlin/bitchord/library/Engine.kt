package bitchord.library

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Which library file is which song (`<library>/.bitchord-library/built.json`, version 2 — the
 * contract with the phone in LIBRARY_LINK.md): for each file, a stable `id` (also in the MP3, tag
 * TXXX:BITCHORD_ID), its `source` and every other source `copies` merged into it, its length and
 * names; plus the last 5000 `moves` and `removed` files. Kept on the Mac (`~/Music/.bitchord-live`)
 * and put in the library after each step. Reads version 1 (file → source) too.
 */
class Manifest(root: String) {
    data class Entry(val id: String, val source: String, val copies: List<String> = emptyList(), val seconds: Double? = null,
                     val title: String? = null, val artist: String? = null, val album: String? = null,
                     /** The version of the tags the app wrote into the file (0: never written by it — moved only). */
                     val written: Int = 0, val cover: String? = null, val releases: List<Builder.Release> = emptyList())

    companion object {
        /** Raised when the tags the app writes change: every file written with an older one is written again. */
        const val TAGS = 2
    }

    private val local = File(Live.dir, "built-" + Integer.toHexString(Words.nfc(root).hashCode()) + ".json")
    private val inLibrary = File(root, ".bitchord-library/built.json")
    private val entries = LinkedHashMap<String, Entry>()
    private val moves = ArrayList<JSONObject>()
    private val removed = ArrayList<JSONObject>()

    init {
        // The newest copy that is whole (one cut short while written is passed over).
        val text = listOf(local, inLibrary).filter { it.isFile }.sortedByDescending { it.lastModified() }
            .firstNotNullOfOrNull { f -> runCatching { f.readText().also { t -> JSONObject(t) } }.getOrNull() }
        runCatching {
            val o = JSONObject(text!!)
            val f = o.getJSONObject("files")
            f.keys().forEach { k ->
                val v = f.get(k)
                entries[Words.nfc(k)] = if (v is JSONObject) Entry(
                    v.optString("id").ifBlank { java.util.UUID.randomUUID().toString() }, Words.nfc(v.optString("source")),
                    v.optJSONArray("copies")?.let { a -> (0 until a.length()).map { Words.nfc(a.getString(it)) } }.orEmpty(),
                    v.optDouble("seconds").takeIf { !it.isNaN() }, v.optString("title").ifBlank { null }, v.optString("artist").ifBlank { null }, v.optString("album").ifBlank { null },
                    v.optInt("written", 0), v.optString("cover").ifBlank { null },
                ) else Entry(java.util.UUID.randomUUID().toString(), Words.nfc(v.toString()))
            }
            // Sources the user moved: their files' paths follow.
            entries.replaceAll { _, en -> en.copy(source = Words.nfc(Sources.moved(en.source)), copies = en.copies.map { Words.nfc(Sources.moved(it)) }) }
            o.optJSONArray("moves")?.let { a -> (0 until a.length()).forEach { moves += a.getJSONObject(it) } }
            o.optJSONArray("removed")?.let { a -> (0 until a.length()).forEach { removed += a.getJSONObject(it) } }
        }
    }

    @Synchronized fun source(rel: String): String? = entries[rel]?.source
    @Synchronized fun id(rel: String): String? = entries[rel]?.id
    @Synchronized fun has(rel: String) = entries.containsKey(rel)

    /** [rel] now holds [item] (made from [source]); its id is kept when it had one ([keepId]). */
    @Synchronized fun put(rel: String, item: Builder.Item, source: String = Words.nfc(item.track.path), keepId: String? = null, written: Int? = null, cover: String? = null): String {
        val old = entries[rel]
        val id = keepId ?: old?.id ?: java.util.UUID.randomUUID().toString()
        entries[rel] = Entry(id, source, item.copies.map { Words.nfc(it) }.filter { it != source }, item.track.seconds, item.title, item.artist, item.album,
            written ?: old?.written ?: 0, cover ?: old?.cover, item.releases)
        return id
    }

    @Synchronized fun written(rel: String) = entries[rel]?.written ?: 0
    @Synchronized fun cover(rel: String) = entries[rel]?.cover

    @Synchronized fun adopt(rel: String, source: String) { if (!entries.containsKey(rel)) entries[rel] = Entry(java.util.UUID.randomUUID().toString(), source) }

    @Synchronized fun move(from: String, to: String, item: Builder.Item) {
        val old = entries.remove(from)
        val id = put(to, item, old?.source ?: Words.nfc(item.track.path), old?.id, old?.written ?: 0, old?.cover)
        moves += JSONObject().put("id", id).put("from", from).put("to", to).put("at", System.currentTimeMillis())
        while (moves.size > 5000) moves.removeAt(0)
    }

    @Synchronized fun remove(rel: String, keptAs: String? = null) {
        val old = entries.remove(rel) ?: return
        removed += JSONObject().put("id", old.id).put("path", rel).put("keptAs", keptAs ?: JSONObject.NULL).put("at", System.currentTimeMillis())
        while (removed.size > 5000) removed.removeAt(0)
    }

    /** Drops stale entries whose files no longer exist on storage (reconciles built.json 1:1 with disk/pCloud). */
    @Synchronized fun pruneMissing(presentNfc: Set<String>): Int {
        if (presentNfc.isEmpty()) return 0
        val stale = entries.keys.filter { it !in presentNfc }
        stale.forEach { entries.remove(it) }
        return stale.size
    }

    /** The cover file (in `.bitchord-library/covers/`) of an album's source folder, when known. */
    @Volatile var coverOf: ((String) -> String?)? = null

    /** Photos and logos of the artists (fanart.tv), for the phone's artist pages: "artists" in built.json. */
    private fun artistsJson(): JSONObject = JSONObject().also { o ->
        entries.values.mapNotNull { it.artist?.substringBefore(",")?.trim() }.filter { it.isNotBlank() }.distinct().forEach { a -> Fanart.of(a)?.let { o.put(a, it) } }
    }

    @Synchronized fun json(): String {
        val albumsMap = LinkedHashMap<String, MutableList<Pair<Pair<String, Entry>, Builder.Release>>>()
        val filesObj = JSONObject().apply {
            entries.forEach { (k, e) ->
                put(k, JSONObject().put("id", e.id).put("source", e.source).put("copies", JSONArray(e.copies)).put("seconds", e.seconds ?: JSONObject.NULL)
                    .put("title", e.title ?: JSONObject.NULL).put("artist", e.artist ?: JSONObject.NULL).put("album", e.album ?: JSONObject.NULL)
                    .put("written", e.written).put("cover", e.cover ?: JSONObject.NULL)
                    // All releases where this song appeared (releases[0] is always the primary original release holding the physical file).
                    .put("releases", JSONArray(e.releases.mapIndexed { idx, r ->
                        val relFolder = r.libraryFolder.ifBlank { if (idx == 0) k.substringBeforeLast('/', "") else "" }
                        if (relFolder.isNotBlank() && r.album.isNotBlank()) {
                            albumsMap.getOrPut(relFolder) { ArrayList() }.add((k to e) to r)
                        }
                        JSONObject().put("album", r.album).put("artist", r.artist).put("year", r.year ?: JSONObject.NULL)
                            .put("track", r.no ?: JSONObject.NULL).put("disc", r.disc ?: JSONObject.NULL)
                            .put("title", r.trackTitle.ifBlank { e.title.orEmpty() })
                            .put("folder", relFolder.ifBlank { JSONObject.NULL })
                            .put("primary", idx == 0)
                            .put("cover", coverOf?.invoke(r.folder) ?: JSONObject.NULL)
                    })))
            }
        }
        // Per-album/single/compilation folder index for future BitChord: lets the app open any folder with its own cover & full tracklist (real + linked).
        val albumsObj = JSONObject().apply {
            albumsMap.forEach { (folder, list) ->
                val r0 = list.first().second
                val sorted = list.sortedWith(compareBy({ it.second.disc ?: 1 }, { it.second.no ?: 999 }, { it.second.trackTitle.ifBlank { it.first.second.title.orEmpty() }.lowercase() }))
                val coverFile = list.firstNotNullOfOrNull { (_, r) -> coverOf?.invoke(r.folder) }
                put(folder, JSONObject()
                    .put("album", r0.album).put("artist", r0.artist).put("year", r0.year ?: JSONObject.NULL)
                    .put("cover", coverFile ?: JSONObject.NULL)
                    .put("tracks", JSONArray(sorted.map { (ke, r) ->
                        val (fileRel, e) = ke
                        JSONObject().put("id", e.id).put("file", fileRel)
                            .put("title", r.trackTitle.ifBlank { e.title.orEmpty() })
                            .put("track", r.no ?: JSONObject.NULL).put("disc", r.disc ?: JSONObject.NULL)
                            .put("primary", fileRel.substringBeforeLast('/', "") == folder)
                    })))
            }
        }
        return JSONObject().put("version", 2).put("updated", System.currentTimeMillis()).put("artists", artistsJson())
            .put("files", filesObj).put("albums", albumsObj)
            .put("moves", JSONArray(moves)).put("removed", JSONArray(removed)).toString()
    }

    /** Written on the Mac at once (a .tmp then renamed); [publish] puts it in the library too. */
    // One at a time: two saves sharing one .tmp left built.json cut in the middle (a renamed half-written file).
    @Synchronized fun save(publish: ((File) -> Unit)? = null) = runCatching {
        val text = json()
        val tmp = File(local.parentFile, local.name + "." + java.util.UUID.randomUUID() + ".tmp")
        tmp.writeText(text)
        check(tmp.length() > 0 && runCatching { JSONObject(tmp.readText()) }.isSuccess) { "built.json incompleto" }
        java.nio.file.Files.move(tmp.toPath(), local.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        if (publish != null) publish(local) else { inLibrary.parentFile.mkdirs(); inLibrary.writeText(text) }
    }
}

/**
 * What the app is doing, for the window and for Claude: `~/Music/.bitchord-live/live.json`
 * (rewritten every few seconds) and one line per file in `log.txt`.
 */
object Live {
    /**
     * On the Mac's own disk (`~/Music/.bitchord-live`), not in pCloud Drive: pCloud shows a file
     * only once it has synced it, so status and orders there arrive late or half-written.
     */
    val dir: File get() = File(System.getProperty("user.home"), "Music/.bitchord-live").apply { mkdirs() }

    @Volatile var stop = false
    @Volatile var job: String? = null
    @Volatile var phase = ""
    @Volatile var current = ""
    @Volatile var total = 0
    val done = AtomicInteger()
    val copied = AtomicInteger()
    val moved = AtomicInteger()
    val deleted = AtomicInteger()
    val failed = AtomicInteger()
    private val errors = ArrayDeque<String>()
    @Volatile var unmatched: List<String> = emptyList()
    @Volatile var lastCommand = ""
    @Volatile private var started = 0L
    @Volatile private var written = 0L
    @Volatile var root: String? = null

    fun begin(name: String, root: String) {
        this.root = root; job = name; phase = "preparando"; current = ""; total = 0; stop = false
        listOf(done, copied, moved, deleted, failed).forEach { it.set(0) }
        synchronized(errors) { errors.clear() }
        started = System.currentTimeMillis()
        write(force = true)
    }

    fun error(text: String) { failed.incrementAndGet(); synchronized(errors) { errors.addLast(text); while (errors.size > 30) errors.removeFirst() } }

    fun end(summary: String) { phase = summary; job = null; current = ""; write(force = true) }

    fun summary(): String = when (val j = job) {
        null -> phase.ifBlank { "Sin tareas en marcha" }
        else -> "$j · $phase: ${done.get()} de $total (${copied.get()} copiadas, ${moved.get()} movidas, ${deleted.get()} quitadas, ${failed.get()} con error)"
    }

    @Synchronized fun write(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - written < 2000) return
        written = now
        val r = root ?: return
        runCatching {
            val o = JSONObject().put("version", Updater.current).put("pid", ProcessHandle.current().pid()).put("updated", now)
                .put("job", job ?: JSONObject.NULL).put("phase", phase).put("current", current).put("total", total)
                .put("done", done.get()).put("copied", copied.get()).put("moved", moved.get()).put("deleted", deleted.get()).put("failed", failed.get())
                .put("started", started).put("summary", summary()).put("lastCommand", lastCommand)
                .put("errors", JSONArray(synchronized(errors) { errors.toList() })).put("unmatched", JSONArray(unmatched.take(300)))
                .put("job2", Director.Job.json())
            val tmp = File(dir, "live.json.tmp")
            tmp.writeText(o.put("library", r).toString(2))
            tmp.renameTo(File(dir, "live.json"))
        }
    }
}

/**
 * Builds the library and keeps it in order with the plan: every song the plan wants is put at
 * its place — moved (re-tagged) when the library already holds it elsewhere, replaced when a
 * better copy turned up, copied when it isn't there — and every file the app made that the plan
 * no longer wants is removed. Files nobody can tell (not made by the app, matching no song)
 * are left where they are and listed. Sources are only read.
 */
object Engine {
    /** Beside the library (and one more source): files found in it that the app didn't make. */
    const val SPARE_FOLDER = "Sobrantes de la Biblioteca"

    fun build(sources: List<Source>, tracks: List<Track>, root: String, workers: Int = 3): String {
        val ops = Ops(root)
        Live.begin("Construir y ordenar", root)
        Live.phase = "calculando el plan"
        Live.phase = "planeando"; Live.write()
        val plan = Builder.planLookingUp(sources, tracks.filter { !it.path.startsWith("$root/") }, root)
        runCatching { File(Live.dir, "plan-overview.txt").writeText(Builder.overview(plan, root)) }
        val manifest = Manifest(root)
        val covers = Covers(root)
        manifest.coverOf = { f -> covers.known(f) }
        // The cover of every album, single, and compilation folder (including alias-only folders), so BitChord has each release's own cover.
        run {
            val folders = plan.copy.flatMap { i -> i.releases.map { it.folder } }.filter { it.isNotBlank() }.distinct().filter { covers.known(it) == null }
            val until = System.currentTimeMillis() + 5 * 60_000
            Live.phase = "portadas de cada álbum"; Live.total = folders.size; Live.done.set(0)
            for (f in folders) { if (Live.stop || System.currentTimeMillis() > until) break; Live.current = f; Live.done.incrementAndGet(); Live.write(); runCatching { covers.forFolder(f) } }
            runCatching { covers.save() }
            Live.total = 0; Live.done.set(0)
        }
        fun rel(p: String) = Words.nfc(p.removePrefix(root).trimStart('/'))
        val lib: Lib = if (PCloud.isDrive(root)) PCloudLib.open(root) ?: run {
            val msg = "La biblioteca está en pCloud Drive: inicia sesión en pCloud en Ajustes para construirla (la app trabaja con pCloud directamente)"
            Live.end(msg); return msg
        } else LocalLib(root)
        val bySource = HashMap<String, Builder.Item>()
        plan.copy.forEach { i -> i.copies.forEach { bySource[Words.nfc(it)] = i } }
        val byTarget = plan.copy.associateBy { rel(it.target).lowercase() }
        val byTargetStem = plan.copy.associateBy { rel(it.target).substringBeforeLast('.').lowercase() }
        val skippedPaths = plan.skipped.mapTo(HashSet()) { Words.nfc(it.first.path) }
        // Instrumentals of series' soundtracks: out of the library, into a folder beside it (to decide on later).
        val outside = plan.skipped.filter { it.second.startsWith(Builder.OUTSIDE) }.mapTo(HashSet()) { Words.nfc(it.first.path) }
        val known = tracks.associateBy { Words.nfc(it.path) }
        val temp = File(System.getProperty("user.home"), "Music/.bitchord-staging").apply { mkdirs() }
        // built.json and covers.json go into the library through the same way as the songs (pCloud's API there).
        val publish: (File) -> Unit = { f -> val t = File(temp, "built-" + java.util.UUID.randomUUID() + ".json"); f.copyTo(t, true); lib.put(t, ".bitchord-library/built.json"); t.delete() }
        val publishCovers: (File) -> Unit = { f -> val t = File(temp, "covers-" + java.util.UUID.randomUUID() + ".json"); f.copyTo(t, true); lib.put(t, ".bitchord-library/covers.json"); t.delete() }

        // What the library holds now.
        Live.phase = "mirando lo que ya hay (${lib.name})"
        val present = runCatching { lib.list() }.getOrElse { val msg = "No se pudo leer la biblioteca: ${it.message}"; Live.end(msg); return msg }
        runCatching { covers.save(publishCovers) }
        val held = HashMap<String, LibFile>() // item's target → file holding it
        val unwanted = ArrayList<LibFile>()
        // NFD vs NFC duplicate files already present on pCloud Drive: queued for clean removal.
        unwanted += lib.duplicates()
        val leftovers = ArrayList<LibFile>()
        for (f in present.values.sortedBy { it.rel }) {
            val src = manifest.source(f.rel)
            val item = src?.let { bySource[it] } ?: byTarget[f.rel.lowercase()] ?: byTargetStem[f.rel.substringBeforeLast('.').lowercase()]
            when {
                item == null && src != null && src in skippedPaths -> unwanted += f // made by the app, now left out (karaoke, quarantine…)
                item == null -> leftovers += f
                held.containsKey(item.target) -> unwanted += f // a second copy of one song (or a pCloud "(1)" / .mp3+.m4a twin)
                else -> held[item.target] = f
            }
        }
        // Files the app made before it kept a manifest: told by length and title (from what the app read of them).
        val byLength = plan.copy.filter { it.target !in held }.groupBy { ((it.track.seconds ?: 0.0) * 2).toInt() }
        val unknown = ArrayList<String>()
        val spare = ArrayList<LibFile>()
        for (f in leftovers) {
            val t = lib.local(f)?.let { Scanner.get(it.path) }
            val s = t?.seconds
            val name = Words.plain(File(f.rel).nameWithoutExtension)
            val match = if (s == null) null else (-1..1).flatMap { byLength[(s * 2).toInt() + it].orEmpty() }
                .filter { it.target !in held && kotlin.math.abs((it.track.seconds ?: 0.0) - s) < 1.0 && Words.plain(it.title).let { w -> w.length >= 2 && name.contains(w) } }
                .distinctBy { it.target }.singleOrNull()
            if (match != null) { held[match.target] = f; manifest.adopt(f.rel, Words.nfc(match.track.path)); continue }
            spare += f
        }
        // Files in the library the app didn't make and can't place ("Pokémon(1)/…", a soundtrack under the wrong name):
        // out to a folder beside it that is one more source, so the next build puts each where it belongs (a second
        // copy of a song already here is simply left there, to delete when you like).
        if (spare.size <= 2000) for (f in spare) {
            val e = lib.moveOut(f, SPARE_FOLDER + "/" + f.rel)
            if (e == null) ops.log("app", "set aside ${f.rel} → $SPARE_FOLDER (placed by the next build)") else unknown += f.rel
        } else spare.forEach { unknown += it.rel }
        Live.unmatched = unknown
        if (unknown.isNotEmpty()) ops.log("app", "library: ${unknown.size} files not made by the app and matching no song (left where they are): ${unknown.take(5)}")
        // A plan far smaller than the library means the sources weren't read: then nothing is removed.
        if (unwanted.size > 50 && plan.copy.size < present.size * 0.7) { ops.log("app", "build: plan smaller than the library (sources not read?) — nothing removed"); unwanted.clear() }

        Live.total = plan.copy.size + unwanted.size
        // 1. Remove what the plan no longer wants (only files the app made, or second copies).
        Live.phase = "quitando lo que sobra"
        for (f in unwanted) {
            if (Live.stop) break
            Live.current = f.rel
            if (manifest.source(f.rel) in outside) {
                val out = Builder.OUTSIDE_FOLDER + "/" + f.rel.replace("/Bandas sonoras/", "/")
                val e = lib.moveOut(f, out)
                if (e == null) { manifest.remove(f.rel); Live.moved.incrementAndGet(); ops.log("app", "moved out ${f.rel} → $out") } else Live.error("no se pudo apartar ${f.rel}: $e")
                Live.done.incrementAndGet(); Live.write(); continue
            }
            val err = lib.delete(f)
            if (err == null) {
                Live.deleted.incrementAndGet()
                val kept = manifest.source(f.rel)?.let { bySource[it] }?.let { held[it.target] }?.let { manifest.id(it.rel) }
                manifest.remove(f.rel, kept); ops.log("app", "removed ${f.rel}")
            }
            else Live.error("no se pudo quitar ${f.rel}: $err")
            Live.done.incrementAndGet(); Live.write()
        }
        // 2. Put each song held at its place (a move: nothing is copied or uploaded again).
        Live.phase = "ordenando lo ya copiado"
        val pending = ArrayDeque(plan.copy.filter { it.target in held })
        val placed = ArrayList<Pair<Builder.Item, LibFile>>()
        val replace = ArrayList<Builder.Item>()
        var stuck = 0
        val reformat = HashMap<String, LibFile>() // item's target → the file in another format it replaces
        val notSame = ArrayList<String>() // better copies not used: they sound like another recording
        while (pending.isNotEmpty() && !Live.stop) {
            val i = pending.removeFirst()
            val cur = held[i.target]!!
            val target = rel(i.target)
            Live.current = target
            // Kept now in another format (an MP3 320 whose FLAC is here: AAC 320): written anew, the old file goes after.
            if (cur.rel.substringAfterLast('.').lowercase() != target.substringAfterLast('.').lowercase()) { reformat[i.target] = cur; Live.done.incrementAndGet(); continue }
            val curSource = manifest.source(cur.rel)
            val curTrack = curSource?.let { known[it] }
            var better = curSource != null && curSource != Words.nfc(i.track.path) && Builder.rank(i.track) > (curTrack?.let { Builder.rank(it) } ?: 9)
            // A phone download must represent a real quality gain (never swap AAC 263k -> 268k or overwrite MP3 320 / lossless).
            if (better && i.track.path.contains("/Music/BitChord/") && curTrack != null) {
                if (curTrack.lossless || curTrack.mp3_320 && curTrack.fake320 != true || (curTrack.codec == "aac" && curTrack.bitrate >= 290) || (i.track.bitrate - curTrack.bitrate) < 32) {
                    better = false
                }
            }
            // A better copy replaces the song only if it sounds the same (fail-closed if fingerprint cannot be computed).
            if (better) {
                val old = curSource?.takeIf { File(it).isFile } ?: lib.local(cur)?.path
                val s = old?.let { Fingerprint.similarity(it, i.track.path) }
                if (s == null || s < Fingerprint.SAME) {
                    better = false
                    if (s != null) {
                        notSame += "%.0f %% · $target ← ${i.track.path}".format(s * 100)
                        ops.log("app", "kept $target: ${i.track.path} sounds ${"%.0f".format(s * 100)} % alike")
                    } else {
                        ops.log("app", "kept $target: could not verify audio fingerprint for ${i.track.path}")
                    }
                }
            }
            if (cur.actual == target) {
                manifest.put(target, i, curSource ?: Words.nfc(i.track.path), manifest.id(target), manifest.written(target))
                if (better) replace += i else placed += i to cur; Live.done.incrementAndGet(); continue
            }
            if (lib.exists(target) && cur.rel.lowercase() != target.lowercase()) {
                if (++stuck <= pending.size + 1) { pending.addLast(i); continue }
                // Still taken by a file no song of the plan holds (a pCloud "(1)" copy, an old duplicate with the
                // same name): that file goes, and this one takes its place.
                val occupant = present.values.firstOrNull { it.rel.equals(target, ignoreCase = true) || Words.nfc(it.rel) == Words.nfc(target) }
                val holder = occupant?.let { o -> held.entries.firstOrNull { it.value.rel == o.rel } }
                if (occupant != null && holder != null) {
                    // Two songs in each other's place (A where B goes, B where A goes): B steps aside first.
                    val aside = target.substringBeforeLast('/', "") .let { if (it.isEmpty()) "" else "$it/" } + ".aparte-" + java.util.UUID.randomUUID() + "." + target.substringAfterLast('.')
                    val hi = plan.copy.firstOrNull { it.target == holder.key }
                    if (hi == null || lib.move(occupant, aside) != null) { Live.error("sitio ocupado: $target"); Live.done.incrementAndGet(); continue }
                    manifest.move(occupant.rel, aside, hi)
                    held[holder.key] = occupant.copy(rel = aside, actual = aside)
                    ops.log("app", "moved ${occupant.rel} aside (its place is for ${cur.rel})")
                } else {
                    if (occupant == null || lib.delete(occupant) != null) { Live.error("sitio ocupado: $target"); Live.done.incrementAndGet(); continue }
                    manifest.remove(occupant.rel, cur.rel); Live.deleted.incrementAndGet(); ops.log("app", "removed ${occupant.rel} (its place is for ${cur.rel})")
                }
            }
            stuck = 0
            val err = lib.move(cur, target)
            if (err == null) {
                manifest.move(cur.rel, target, i)
                lib.local(cur)?.let { old -> Scanner.moved(old.path, File(root, target).path) }
                Live.moved.incrementAndGet()
                ops.log("app", "moved ${cur.rel} → $target")
                if (better) replace += i else placed += i to cur.copy(rel = target, actual = target)
            } else { Live.error("no se pudo mover ${cur.rel}: $err"); ops.log("app", "error moving ${cur.rel} → $target: $err") }
            Live.done.incrementAndGet()
            if (Live.done.get() % 200 == 0) manifest.save(publish)
            Live.write()
        }
        manifest.save(publish)

        // 3. Write what is missing, what has wrong tags and what has a better copy now — each made
        // on the Mac from its source, then put in the library (uploaded, on pCloud).
        fun differs(i: Builder.Item): Boolean {
            val t = Scanner.get(File(root, rel(i.target)).path)?.tags ?: return false // unknown tags: left as they are
            fun same(k: String, v: String?) = Words.nfc(t[k].orEmpty()).trim() == Words.nfc(v.orEmpty()).trim()
            return !(same("title", i.title) && same("artist", i.artist) && same("album", i.album) && same("album_artist", i.albumArtist) &&
                (t["date"] ?: t["year"]).orEmpty().take(4) == i.year.orEmpty() && t["track"]?.substringBefore('/')?.trim()?.toIntOrNull() == i.trackNo)
        }
        // New songs whose best copy is a phone download (JioSaavn, YouTube Music): written from it only if it sounds
        // like the copy found elsewhere (fail-closed if fingerprint is null); tries all BitChord candidates before falling back.
        val missing = plan.copy.filter { it.target !in held && !lib.exists(rel(it.target)) }.map { i ->
            if (!i.track.path.contains("/Music/BitChord/")) return@map i
            val other = i.copies.filter { !it.contains("/Music/BitChord/") }.mapNotNull { Scanner.get(it) }
                .maxWithOrNull(compareBy({ Builder.rank(it) }, { it.kbps })) ?: return@map i
            val bcCandidates = (listOf(i.track) + i.copies.filter { it.contains("/Music/BitChord/") && it != i.track.path }.mapNotNull { Scanner.get(it) })
                .distinctBy { it.path }
                .sortedWith(compareByDescending<Track> { Builder.rank(it) }.thenByDescending { it.bitrate })
            Live.current = "comparando cómo suena: " + i.target.substringAfterLast('/'); Live.write()
            var lastSim: Double? = null
            for (cand in bcCandidates) {
                val realGain = !(other.lossless || other.mp3_320 && other.fake320 != true || (other.codec == "aac" && other.bitrate >= 290)) && (cand.bitrate - other.bitrate >= 32 || Builder.rank(cand) > Builder.rank(other))
                if (!realGain) continue
                val s = Fingerprint.similarity(other.path, cand.path)
                lastSim = s
                if (s != null && s >= Fingerprint.SAME) {
                    val ext = Builder.Formats.extOf(cand) ?: continue
                    return@map i.copy(track = cand, target = i.target.substringBeforeLast('.') + "." + ext)
                }
            }
            if (lastSim != null) {
                notSame += "%.0f %% · ${rel(i.target)} ← ${i.track.path}".format(lastSim * 100)
                ops.log("app", "${i.track.path} sounds different from ${other.path} (${"%.0f".format(lastSim * 100)} %): written from local copy")
            } else {
                ops.log("app", "could not verify ${i.track.path} against ${other.path}: written from local copy")
            }
            val ext = Builder.Formats.extOf(other) ?: return@map i
            i.copy(track = other, target = i.target.substringBeforeLast('.') + "." + ext)
        }
        // Every file whose tags (or cover) the app hasn't written with the current rules is written again:
        // files only moved keep the tags they came with.
        val rewrite = placed.map { it.first }.filter { i ->
            val r = rel(i.target)
            manifest.written(r) < Manifest.TAGS || differs(i) || CoverChoice.approvedFor(root, i)?.name.let { c -> c != null && manifest.cover(r) != c }
        } + replace
        val work = rewrite.map { it to "rewrite" } + missing.map { it to "copy" } + plan.copy.filter { it.target in reformat }.map { it to "reformat" }
        Live.total = Live.done.get() + work.size
        Live.phase = "escribiendo: ${missing.size} que faltan, ${rewrite.size} con etiquetas o copia mejor"
        val pool = Executors.newFixedThreadPool(workers)
        for ((i, why) in work) pool.submit {
            if (Live.stop) return@submit
            val target = rel(i.target)
            Live.current = target
            val tmp = File(temp, java.util.UUID.randomUUID().toString() + "." + target.substringAfterLast('.'))
            val id = manifest.id(target) ?: java.util.UUID.randomUUID().toString()
            val chosenCover = CoverChoice.approvedFor(root, i)
            Builder.copy(i.copy(target = tmp.path), covers, id = id, coverFile = chosenCover).onSuccess {
                val err = lib.put(tmp, target)
                if (err == null) {
                    if (why == "reformat") reformat[i.target]?.let { old -> if (lib.delete(old) == null) { manifest.remove(old.rel, target); ops.log("app", "removed ${old.rel} (now $target)") } }
                    manifest.put(target, i, keepId = id, written = Manifest.TAGS, cover = chosenCover?.name)
                    Scanner.put(libraryTrack(i, File(root, target), tmp.length().takeIf { it > 0 } ?: i.track.size))
                    if (why == "copy") { Live.copied.incrementAndGet(); synchronized(covers) { covers.propose(i.key, plan.alternatives[i.key].orEmpty()) } } else Live.moved.incrementAndGet()
                    ops.log("app", (if (why == "copy") "copied ${i.track.path} → " else "rewritten ") + "$target [${i.reason}]")
                } else { Live.error("no se pudo escribir $target: $err"); ops.log("app", "error writing $target: $err") }
            }.onFailure { Live.error("${i.track.path}: ${it.message}"); ops.log("app", "error converting ${i.track.path}: ${it.message}") }
            tmp.delete()
            if (Live.done.incrementAndGet() % 100 == 0) { manifest.save(publish); synchronized(covers) { covers.save(publishCovers) } }
            Live.write()
        }
        pool.shutdown()
        while (!pool.awaitTermination(2, TimeUnit.SECONDS)) Live.write()
        if (notSame.isNotEmpty()) runCatching {
            File(Live.dir, "no-sustituidas.txt").writeText("Copias mejores que no se usaron porque no suenan igual (${notSame.size}; % de parecido: 97–100 misma grabación, 60–80 dudosa — otra velocidad o mezcla —, menos de 60 otra versión o canción):\n" + notSame.joinToString("\n"))
            ops.log("app", "${notSame.size} better copies not used: they sound like another recording (no-sustituidas.txt)")
        }
        // Beside each single's or compilation's own songs: its whole track list (.m3u playlist and .txt). Lists from an
        // earlier build whose folder no longer needs one are taken away.
        if (!Live.stop) runCatching {
            val record = File(Live.dir, "sidecars.json")
            val before = runCatching { org.json.JSONArray(record.readText()).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrDefault(emptyList())
            val now = plan.sidecars.mapKeys { rel(it.key) }
            var written = 0
            for ((r, text) in now) {
                val tmpS = File.createTempFile("sidecar", "." + r.substringAfterLast('.'))
                try { tmpS.writeText(text); if (lib.put(tmpS, r) == null) written++ } finally { tmpS.delete() }
            }
            before.filter { it !in now }.forEach { lib.deletePath(it) }
            record.writeText(org.json.JSONArray(now.keys.toList()).toString())
            ops.log("app", "track lists for singles and compilations: $written written, ${before.count { it !in now }} removed")
        }
        // Covers and scans copied alongside singles, compilations and One Piece Discografía (copied to a temp file first so read-only sources are never touched).
        if (!Live.stop && plan.sidecarFiles.isNotEmpty()) runCatching {
            val recordF = File(Live.dir, "sidecar-files.json")
            val beforeF = runCatching { org.json.JSONArray(recordF.readText()).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrDefault(emptyList()).toSet()
            val nowF = plan.sidecarFiles.mapKeys { rel(it.key) }
            var copiedImg = 0
            Live.phase = "copiando portadas y scans de singles/recopilatorios"; Live.total = nowF.size; Live.done.set(0)
            for ((r, srcPath) in nowF) {
                if (Live.stop) break
                Live.done.incrementAndGet()
                if (r in beforeF && lib.exists(r)) continue
                val src = File(srcPath)
                if (!src.isFile) continue
                val tmpI = File(temp, "scan-" + java.util.UUID.randomUUID() + "." + src.extension.ifBlank { "jpg" })
                try {
                    src.copyTo(tmpI, overwrite = true)
                    if (lib.put(tmpI, r) == null) copiedImg++
                } finally { tmpI.delete() }
                if (Live.done.get() % 25 == 0) Live.write()
            }
            val removedImg = beforeF.filter { it !in nowF }
            removedImg.forEach { lib.deletePath(it) }
            recordF.writeText(org.json.JSONArray(nowF.keys.toList()).toString())
            ops.log("app", "sidecar covers/scans: $copiedImg copied, ${removedImg.size} removed")
        }
        // macOS Finder Aliases for linked songs in albums, singles, compilations, and One Piece Discografía (0-space pointers on pCloud.fs / APFS).
        if (!Live.stop && System.getProperty("os.name").lowercase().contains("mac")) runCatching {
            val recordA = File(Live.dir, "aliases.json")
            val beforeA = runCatching { org.json.JSONArray(recordA.readText()).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrDefault(emptyList()).toSet()
            val nowA = plan.aliases.mapKeys { rel(it.key) }
            val toCreate = org.json.JSONArray()
            for ((r, targetAbs) in nowA) {
                val aliasAbs = File(root, r).path
                if (r in beforeA && File(aliasAbs).isFile) continue
                toCreate.put(org.json.JSONObject().put("alias", aliasAbs).put("target", targetAbs))
            }
            var created = 0
            if (toCreate.length() > 0) {
                Live.phase = "creando alias de macOS (${toCreate.length()})"; Live.total = toCreate.length(); Live.done.set(0); Live.write(force = true)
                val pairsFile = File(temp, "aliases-" + java.util.UUID.randomUUID() + ".json")
                val scriptFile = File(temp, "mkalias-" + java.util.UUID.randomUUID() + ".js")
                try {
                    pairsFile.writeText(toCreate.toString())
                    scriptFile.writeText("""
                        ObjC.import('Foundation');
                        var fm = $.NSFileManager.defaultManager;
                        var raw = $.NSString.stringWithContentsOfFileEncodingError(${org.json.JSONObject.quote(pairsFile.path)}, $.NSUTF8StringEncoding, $());
                        var arr = JSON.parse(ObjC.unwrap(raw));
                        var okCount = 0;
                        for (var i = 0; i < arr.length; i++) {
                            var a = arr[i].alias, t = arr[i].target;
                            if (!fm.fileExistsAtPath(t)) continue;
                            var parent = $(a).stringByDeletingLastPathComponent;
                            fm.createDirectoryAtPathWithIntermediateDirectoriesAttributesError(parent, true, $(), $());
                            var tUrl = $.NSURL.fileURLWithPath(t);
                            var aUrl = $.NSURL.fileURLWithPath(a);
                            var data = tUrl.bookmarkDataWithOptionsIncludingResourceValuesForKeysRelativeToURLError($.NSURLBookmarkCreationSuitableForBookmarkFile, $(), $(), $());
                            if (data && !data.isNil() && $.NSURL.writeBookmarkDataToURLOptionsError(data, aUrl, 0, $())) okCount++;
                        }
                        console.log("OK:" + okCount);
                    """.trimIndent())
                    val (code, out) = Tools.run("osascript", "-l", "JavaScript", scriptFile.path, timeoutSec = 300)
                    if (code == 0) created = Regex("OK:(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                } finally { pairsFile.delete(); scriptFile.delete() }
            }
            val removedA = beforeA.filter { it !in nowA }
            removedA.forEach { r -> lib.deletePath(r); runCatching { File(root, r).delete() } }
            val keptA = nowA.keys.filter { File(root, it).isFile }
            recordA.writeText(org.json.JSONArray(keptA).toString())
            ops.log("app", "macOS aliases: $created created, ${removedA.size} removed (${keptA.size}/${nowA.size} active)")
        }
        // Reconcile built.json against actual live files so stale/ghost entries never accumulate.
        if (!Live.stop) {
            val liveKeys = lib.currentKeys()
            if (liveKeys.size >= plan.copy.size * 0.7) {
                val pruned = manifest.pruneMissing(liveKeys)
                if (pruned > 0) ops.log("app", "manifest: pruned $pruned stale entries")
            }
        }
        manifest.save(publish); covers.save(publishCovers); Scanner.saveIndex()
        // Publish romanizations.json & anime-catalog.json into .bitchord-library/ so BitChord (phone/future) can use them too.
        runCatching {
            listOf(Romanizer.cacheFile to "romanizations.json", AnimeCatalog.cacheFile to "anime-catalog.json").forEach { (src, name) ->
                if (src.isFile && src.length() > 10) {
                    val tmpC = File(temp, "$name-" + java.util.UUID.randomUUID() + ".json")
                    try { src.copyTo(tmpC, true); lib.put(tmpC, ".bitchord-library/$name") } finally { tmpC.delete() }
                }
            }
        }
        // What would be better at 320 (AAC under 290 kbps, MP3 under 320, false 320s, Opus): a list for the phone,
        // which can download those songs at 320 into Music/BitChord — the next build swaps them in by itself.
        runCatching {
            val want = plan.copy.filter { i -> val t = i.track
                !t.lossless && (t.codec == "aac" && t.bitrate < 290 || t.codec == "opus" || t.codec == "mp3" && (t.kbps < 315 || t.fake320 == true)) }
            val arr = org.json.JSONArray(want.map { i ->
                org.json.JSONObject().put("file", rel(i.target)).put("title", i.title).put("artist", i.artist).put("album", i.album).put("year", i.year ?: org.json.JSONObject.NULL)
                    .put("seconds", i.track.seconds ?: org.json.JSONObject.NULL).put("have", (i.track.codec ?: "?") + " " + i.track.bitrate + (if (i.track.fake320 == true) " (falso 320)" else ""))
                    .put("id", manifest.id(rel(i.target)) ?: org.json.JSONObject.NULL)
            })
            val t = File(temp, "wanted-" + java.util.UUID.randomUUID() + ".json")
            t.writeText(org.json.JSONObject().put("updated", System.currentTimeMillis()).put("songs", arr).toString())
            lib.put(t, ".bitchord-library/wanted-320.json"); t.delete()
            ops.log("app", "wanted-320.json: ${want.size} songs better at 320")
        }
        // 4. Empty folders go.
        if (!Live.stop) { Live.phase = "quitando carpetas vacías"; Live.write(force = true); runCatching { lib.tidy() } }
        val summary = (if (Live.stop) "Parado" else "Terminado") +
            ": ${Live.copied.get()} copiadas, ${Live.moved.get()} movidas o corregidas, ${Live.deleted.get()} quitadas, ${Live.failed.get()} con error" +
            (if (unknown.isNotEmpty()) ", ${unknown.size} archivos sin identificar (en live.json)" else "")
        ops.log("app", "build: $summary")
        ops.flush()
        Live.end(summary)
        return summary
    }

    /** A file the app just wrote, as the index will know it. */
    private fun libraryTrack(i: Builder.Item, f: File, size: Long) = i.track.copy(
        path = f.path, size = size, modified = System.currentTimeMillis(), codec = if (f.extension.lowercase() == "m4a") "aac" else "mp3",
        kbps = if (Builder.Formats.encodes(i.track)) 320 else i.track.kbps, hasCover = true,
        tags = mapOf("title" to i.title, "artist" to i.artist, "album" to i.album, "album_artist" to i.albumArtist) +
            listOfNotNull(i.year?.let { "date" to it }, i.trackNo?.let { "track" to it.toString() }),
        fake320 = if (Builder.Formats.encodes(i.track)) false else i.track.fake320,
    )
}

/**
 * Orders from Claude (or anyone) while the app is open: JSON files dropped in
 * `~/Music/.bitchord-live/inbox/` — {"cmd": "build"}, {"cmd": "stop"}, {"cmd": "scan"},
 * {"cmd": "update"}, {"cmd": "status"}, or {"cmd": "cli", "args": ["build", "--dry-run"]} for
 * any command-line order. Each is answered in `outbox/<same name>.txt` and the file moves to
 * `inbox/done/`.
 */
object Inbox {
    data class Order(val file: File, val cmd: String, val args: List<String>, val then: String?, val raw: JSONObject = JSONObject())

    fun take(root: String): List<Order> {
        val dir = File(Live.dir, "inbox").apply { mkdirs() }
        return dir.listFiles().orEmpty().filter { it.isFile && it.extension == "json" }.sortedBy { it.name }.mapNotNull { f ->
            val o = runCatching { JSONObject(f.readText()) }.getOrNull()
            // A job waits in the inbox while another one runs (Director, one at a time).
            if (o?.optString("cmd") == "job" && Director.running.get()) return@mapNotNull null
            val done = File(dir, "done").apply { mkdirs() }
            f.renameTo(File(done, f.name))
            if (o == null) { answer(root, f.name, "No es JSON válido"); null }
            else Order(f, o.optString("cmd"), o.optJSONArray("args")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(), o.optString("then").ifBlank { null }, o)
        }
    }

    fun answer(root: String, name: String, text: String) {
        runCatching { File(File(Live.dir, "outbox").apply { mkdirs() }, name.removeSuffix(".json") + ".txt").writeText(text) }
    }

    /** A command-line order run inside the app, its printout as the answer. */
    @Synchronized fun runCli(args: List<String>): String {
        val buf = java.io.ByteArrayOutputStream()
        val old = System.out
        val ps = java.io.PrintStream(buf, true, "UTF-8")
        System.setOut(ps)
        try { cli(args.toTypedArray(), inApp = true) } catch (e: Throwable) { println("ERROR: $e") } finally { System.setOut(old); ps.flush() }
        return buf.toString("UTF-8")
    }
}

/**
 * Updates the app itself from the project's Mac releases (`mac-library-1.0.N` on GitHub):
 * downloads the newest .dmg, then — once the app has closed — swaps it into place and opens it
 * again. Nothing in the library is touched.
 */
object Updater {
    val current: String by lazy { Updater::class.java.getResource("/bitchord-library-version.txt")?.readText()?.trim() ?: "0" }
    private const val API = "https://api.github.com/repos/JuanmiRodas/Musichord/releases?per_page=40"

    data class Release(val version: String, val dmg: String)

    private fun num(v: String) = v.split('.').map { it.toIntOrNull() ?: 0 }.let { p -> p.getOrElse(0) { 0 } * 1_000_000 + p.getOrElse(1) { 0 } * 1000 + p.getOrElse(2) { 0 } }

    private fun get(url: String): String? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "BitChord-Library"); c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 15000; c.readTimeout = 20000
        if (c.responseCode != 200) null else c.inputStream.bufferedReader().readText()
    }.getOrNull()

    private fun release(r: JSONObject): Release? {
        if (!r.optString("tag_name").startsWith("mac-library-")) return null
        val v = r.getString("tag_name").removePrefix("mac-library-")
        val assets = r.optJSONArray("assets") ?: return null
        val dmg = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name").endsWith(".dmg") } ?: return null
        return Release(v, dmg.getString("browser_download_url"))
    }

    /** The newest Mac release: from the list, and by asking for the next versions one by one (the list can lag). */
    fun latest(): Release? {
        val listed = get(API.replace("per_page=40", "per_page=100"))?.let { t -> runCatching { JSONArray(t) }.getOrNull() }
            ?.let { a -> (0 until a.length()).mapNotNull { release(a.getJSONObject(it)) } }.orEmpty()
        val parts = current.split('.')
        val base = parts.dropLast(1).joinToString(".")
        val n = parts.lastOrNull()?.toIntOrNull()
        val probed = if (n == null || base.isEmpty()) emptyList() else (n + 1..n + 6).mapNotNull { i ->
            get("https://api.github.com/repos/JuanmiRodas/Musichord/releases/tags/mac-library-$base.$i")?.let { runCatching { release(JSONObject(it)) }.getOrNull() }
        }
        return (listed + probed).maxByOrNull { num(it.version) }
    }

    fun newer(): Release? = latest().also { note("check: running $current, newest ${it?.version ?: "not found"}") }?.takeIf { num(it.version) > num(current) }

    /** Downloads [r] and leaves a helper waiting for this app to close; the caller then quits. */
    /** Each step of an update, in `~/Music/.bitchord-live/update.log` (so a failed one can be read). */
    fun note(text: String) = runCatching {
        File(Live.dir, "update.log").appendText(java.time.LocalDateTime.now().toString().take(19) + " " + text + "\n")
    }

    fun prepare(r: Release, logTo: File? = null, progress: (String) -> Unit = {}): Result<Unit> = runCatching {
        note("from $current to ${r.version}: downloading ${r.dmg}")
        val dir = File(System.getProperty("user.home"), "Library/Caches/BitChord Library").apply { mkdirs() }
        val dmg = File(dir, "BitChord-Library-${r.version}.dmg")
        progress("Descargando la versión ${r.version}…")
        var c = URL(r.dmg).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true; c.setRequestProperty("User-Agent", "BitChord-Library")
        var hops = 0
        while (c.responseCode in 300..399 && hops++ < 5) { val to = c.getHeaderField("Location"); c = URL(to).openConnection() as HttpURLConnection; c.setRequestProperty("User-Agent", "BitChord-Library") }
        c.inputStream.use { input -> dmg.outputStream().use { input.copyTo(it) } }
        note("downloaded ${dmg.length()} bytes to ${dmg.path}")
        check(dmg.length() > 5_000_000) { "descarga incompleta" }
        val launcher = System.getProperty("jpackage.app-path")
        val app = launcher?.let { File(it).parentFile?.parentFile?.parentFile }?.takeIf { it.name.endsWith(".app") } ?: File("/Applications/BitChord Library.app")
        val script = File(dir, "update.sh")
        script.writeText(
            """
            #!/bin/bash
            set -x
            date
            while kill -0 ${ProcessHandle.current().pid()} 2>/dev/null; do sleep 0.5; done
            MP=${'$'}(mktemp -d)
            hdiutil attach -nobrowse -quiet -mountpoint "${'$'}MP" "${dmg.path}" || exit 1
            SRC=${'$'}(ls -d "${'$'}MP"/*.app | head -1)
            rm -rf "${app.path}.old"
            mv "${app.path}" "${app.path}.old" 2>/dev/null
            ditto "${'$'}SRC" "${app.path}" || mv "${app.path}.old" "${app.path}"
            hdiutil detach -quiet "${'$'}MP"
            xattr -cr "${app.path}"
            rm -rf "${app.path}.old"
            open "${app.path}"
            """.trimIndent() + "\n"
        )
        script.setExecutable(true)
        val log = logTo ?: File(dir, "update.log")
        // Detached twice over, so it outlives the app it is waiting for.
        ProcessBuilder("/bin/bash", "-c", "( nohup /bin/bash '${script.path}' >> '${log.path}' 2>&1 & ) ; exit 0")
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null"))).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
            .start().waitFor(10, TimeUnit.SECONDS)
        note("helper started for ${app.path}; the app quits now")
        progress("Versión ${r.version} descargada: la app se cierra y se vuelve a abrir sola")
    }
}

/**
 * pCloud Drive: files it hasn't uploaded yet can't be moved or deleted, and what is written
 * there waits in its cache on the Mac's disk until uploaded. The app asks pCloud how many
 * operations it still has pending (its own database, read only); if that can't be read, it tries
 * moving a test file back and forth.
 */
object PCloud {
    const val BATCH = 10L * 1024 * 1024 * 1024
    fun isDrive(path: String) = path.contains("/pCloud Drive/") || path.endsWith("/pCloud Drive")

    /** Operations pCloud still has to upload, from ~/.pcloud/data.db; null if it can't be read. */
    fun pending(): Int? = runCatching {
        val db = File(System.getProperty("user.home"), ".pcloud/data.db")
        if (!db.isFile) return null
        val (code, out) = Tools.run("/usr/bin/sqlite3", "-readonly", db.path, "SELECT COUNT(*) FROM fstask;", timeoutSec = 20)
        if (code != 0) null else out.trim().lines().lastOrNull()?.trim()?.toIntOrNull()
    }.getOrNull()

    /** Whether pCloud lets a file be renamed (it doesn't while uploading it). */
    private fun probe(root: File): Boolean {
        val f = File(root, ".bitchord-check")
        if (!f.exists()) { runCatching { f.writeText("ok") }; return false }
        val g = File(root, ".bitchord-check2")
        return f.renameTo(g) && g.renameTo(f)
    }

    /** Waits (telling what) until pCloud has uploaded everything and the disk has room for a batch. */
    fun waitReady(root: File, why: String) {
        var since = System.currentTimeMillis()
        var idleSince = 0L
        while (!Live.stop) {
            val p = pending()
            val free = File(System.getProperty("user.home")).usableSpace
            val roomy = free > BATCH + 3L * 1024 * 1024 * 1024
            val idle = if (p != null) p == 0 else probe(root)
            if (idle && roomy) return
            // Uploaded but the disk still full (pCloud keeps its cache): go on after 20 minutes anyway if 5 GB are free.
            if (idle) { if (idleSince == 0L) idleSince = System.currentTimeMillis() } else idleSince = 0L
            if (idle && System.currentTimeMillis() - idleSince > 1_200_000 && free > 5L * 1024 * 1024 * 1024) return
            Live.phase = "esperando a pCloud $why: " + (if (p != null) "$p operaciones por subir" else "aún subiendo") +
                (if (!roomy) " · ${free / 1_000_000_000} GB libres en el Mac" else "")
            Live.current = ""
            Live.write(force = true)
            if (System.currentTimeMillis() - since > 600_000) { Ops(root.path).log("app", "pCloud: ${Live.phase}"); since = System.currentTimeMillis() }
            Thread.sleep(30_000)
        }
    }
}
