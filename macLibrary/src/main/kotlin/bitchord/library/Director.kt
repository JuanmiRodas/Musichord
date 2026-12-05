package bitchord.library

import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.audio.mp3.MP3File
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.TagOptionSingleton
import org.jaudiotagger.tag.id3.ID3v23Frame
import org.jaudiotagger.tag.id3.ID3v23Tag
import org.jaudiotagger.tag.id3.framebody.FrameBodyTXXX
import org.jaudiotagger.tag.id3.valuepair.TextEncoding
import org.jaudiotagger.tag.images.ArtworkFactory
import org.jaudiotagger.tag.mp4.Mp4Tag
import org.jaudiotagger.tag.mp4.field.Mp4TagReverseDnsField
import org.jaudiotagger.tag.reference.ID3V2Version
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * BitChord Audio: Claude as the director (macLibrary/DIRECTOR.md).
 *
 * 1. **Transport.** Orders reach the app's inbox (`~/Music/.bitchord-live/inbox/`, see [Inbox])
 *    either straight from this Mac or from the private repo `JuanmiRodas/bitchord-logs`:
 *    every 30 s the app takes `mac/inbox/<orden>.json` from GitHub into the local inbox, and sends
 *    back its answers (`outbox/`) to `mac/outbox/` and its live status to `mac/status/live.json`.
 *    The repo is only used when a GitHub token is typed in Ajustes (kept in keys.json).
 * 2. **Jobs.** `{"cmd": "job", …}` runs a list of steps from a closed set of operations
 *    (tags, rename, cover, fetch, verify, readTags, list, write, cli). Nothing is ever deleted,
 *    no code is run, every write stays inside the library and every download comes from an
 *    allowed host. A job can be re-sent: what is done is remembered by its id and skipped.
 */
object Director {
    const val REPO = "JuanmiRodas/bitchord-logs"
    private const val UA = "BitChord-Library/1.0 (https://github.com/JuanmiRodas/Musichord)"
    val running = AtomicBoolean(false)

    /** The job in hand: its own progress, so it can run beside a scan or a build (in live.json as "job2"). */
    object Job {
        @Volatile var id: String? = null
        @Volatile var phase = ""
        @Volatile var current = ""
        @Volatile var total = 0
        @Volatile var stop = false
        val done = java.util.concurrent.atomic.AtomicInteger()
        val failed = java.util.concurrent.atomic.AtomicInteger()
        private val errors = ArrayDeque<String>()
        fun begin(name: String) { id = name; phase = "empezando"; current = ""; total = 0; stop = false; done.set(0); failed.set(0); synchronized(errors) { errors.clear() } }
        fun error(text: String) { failed.incrementAndGet(); synchronized(errors) { errors.addLast(text); while (errors.size > 30) errors.removeFirst() } }
        fun end(summary: String) { id = null; phase = summary; current = "" }
        fun json(): JSONObject = JSONObject().put("id", id ?: JSONObject.NULL).put("phase", phase).put("current", current)
            .put("total", total).put("done", done.get()).put("failed", failed.get()).put("errors", JSONArray(synchronized(errors) { errors.toList() }))
    }
    @Volatile var lastPoll = ""
    private val jobsDir get() = File(Live.dir, "jobs").apply { mkdirs() }

    init {
        Logger.getLogger("org.jaudiotagger").level = Level.OFF
        TagOptionSingleton.getInstance().setID3V2Version(ID3V2Version.ID3_V23)
    }

    // ---------------------------------------------------------------- GitHub transport

    private fun token() = Keys.get(Keys.GITHUB)

    private fun gh(method: String, path: String, body: JSONObject? = null, raw: Boolean = false): Pair<Int, ByteArray> {
        val c = URL("https://api.github.com/repos/$REPO/$path").openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        c.setRequestProperty("Authorization", "Bearer ${token()}")
        c.setRequestProperty("Accept", if (raw) "application/vnd.github.raw" else "application/vnd.github+json")
        c.setRequestProperty("User-Agent", UA)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = c.responseCode
        val bytes = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        return code to bytes
    }

    private fun enc(p: String) = p.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    /** A file of the repo, as bytes (up to 100 MB). */
    fun repoFile(path: String): ByteArray? = gh("GET", "contents/${enc(path)}", raw = true).let { (c, b) -> if (c == 200) b else null }

    private fun sha(path: String): String? = gh("GET", "contents/${enc(path)}").let { (c, b) ->
        if (c == 200) runCatching { JSONObject(String(b)).optString("sha").ifBlank { null } }.getOrNull() else null
    }

    fun putRepo(path: String, bytes: ByteArray, message: String): Boolean {
        val o = JSONObject().put("message", message).put("content", Base64.getEncoder().encodeToString(bytes))
        sha(path)?.let { o.put("sha", it) }
        return gh("PUT", "contents/${enc(path)}", o).first in 200..201
    }

    private fun deleteRepo(path: String, sha: String) =
        gh("DELETE", "contents/${enc(path)}", JSONObject().put("message", "mac: taken $path").put("sha", sha)).first == 200

    /**
     * One round of the GitHub transport: orders in, answers and status out. Quiet when no
     * token is set; errors only noted in [lastPoll].
     */
    fun poll() {
        if (token() == null) { lastPoll = "sin token de GitHub"; return }
        runCatching {
            // Orders in.
            val (code, body) = gh("GET", "contents/mac/inbox")
            if (code == 200) {
                val inbox = File(Live.dir, "inbox").apply { mkdirs() }
                val arr = JSONArray(String(body))
                for (k in 0 until arr.length()) {
                    val f = arr.getJSONObject(k)
                    val name = f.getString("name")
                    if (!name.endsWith(".json")) continue
                    val bytes = repoFile("mac/inbox/$name") ?: continue
                    // Big orders wait for the job in hand: they go in only when the app is free.
                    if (running.get() && runCatching { JSONObject(String(bytes)).optString("cmd") }.getOrNull() == "job") continue
                    File(inbox, name).writeBytes(bytes)
                    deleteRepo("mac/inbox/$name", f.getString("sha"))
                }
            }
            // Answers out.
            val out = File(Live.dir, "outbox").apply { mkdirs() }
            val sent = File(out, "sent").apply { mkdirs() }
            out.listFiles().orEmpty().filter { it.isFile }.forEach { f ->
                val bytes = f.readBytes().let { if (it.size > 900_000) it.copyOfRange(it.size - 900_000, it.size) else it }
                if (putRepo("mac/outbox/${f.name}", bytes, "mac: ${f.name}")) f.renameTo(File(sent, f.name))
            }
            pushStatus()
            lastPoll = "GitHub OK " + java.time.LocalTime.now().withNano(0)
        }.onFailure { lastPoll = "GitHub: ${it.message}" }
    }

    @Volatile private var statusAt = 0L
    fun pushStatus(force: Boolean = false) {
        if (token() == null) return
        val now = System.currentTimeMillis()
        if (!force && now - statusAt < 60_000) return
        statusAt = now
        val live = File(Live.dir, "live.json").takeIf { it.isFile }?.readBytes() ?: return
        putRepo("mac/status/live.json", live, "mac: status")
    }

    // ---------------------------------------------------------------- paths

    private fun nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)
    private fun nfd(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD)
    private val pcloud get() = File(System.getProperty("user.home"), "pCloud Drive").path

    /** The roots a job may read: the library and pCloud Drive's OnlineOnly (videos). It writes only in the library. */
    private fun readRoots(root: String) = listOf(root, "$pcloud/OnlineOnly")

    /** [rel] under [base], whatever Unicode form the disk uses; null when it doesn't exist. */
    fun find(base: String, rel: String): File? {
        var at = File(base)
        for (seg in rel.split('/').filter { it.isNotEmpty() }) {
            if (seg == "." || seg == "..") return null
            val direct = File(at, seg)
            at = if (direct.exists()) direct else at.listFiles()?.firstOrNull { nfc(it.name) == nfc(seg) } ?: return null
        }
        return at
    }

    private fun inside(f: File, roots: List<String>) = roots.any { r -> f.canonicalPath.let { nfc(it) == nfc(File(r).canonicalPath) || nfc(it).startsWith(nfc(File(r).canonicalPath) + "/") } }

    /** A path for reading: relative to the library, or starting with "OnlineOnly/". */
    private fun readable(root: String, rel: String): File? {
        val f = if (rel.startsWith("OnlineOnly/") || rel == "OnlineOnly") find(pcloud, rel) else find(root, rel)
        return f?.takeIf { inside(it, readRoots(root)) }
    }

    private fun writable(root: String, rel: String): File? = find(root, rel)?.takeIf { inside(it, listOf(root)) }

    // ---------------------------------------------------------------- downloads

    private val allowedHosts = listOf(
        "itunes.apple.com", "mzstatic.com", "api.deezer.com", "dzcdn.net", "pocketmonsters.net",
        "v3.sg.media-imdb.com", "media-amazon.com", "api.tvmaze.com", "static.tvmaze.com", "graphql.anilist.co",
        "anilist.co", "musicbrainz.org", "coverartarchive.org", "archive.org", "vgmdb.info", "vgm.io",
        "canta-per-me.net", "wikipedia.org", "wikimedia.org",
    )

    private fun allowed(url: String): Boolean {
        val host = runCatching { URL(url).host.lowercase() }.getOrNull() ?: return false
        return url.startsWith("https://") && allowedHosts.any { host == it || host.endsWith(".$it") }
    }

    /** GET (or POST with [post]) an allowed URL. */
    fun download(url: String, post: String? = null): ByteArray {
        require(allowed(url)) { "host no permitido: $url" }
        var u = url
        repeat(5) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000; c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 ($UA)")
            if (post != null) {
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("Accept", "application/json")
                c.outputStream.use { it.write(post.toByteArray()) }
            }
            val code = c.responseCode
            if (code in 300..399) { u = URL(URL(u), c.getHeaderField("Location")).toString(); require(allowed(u)) { "redirección a un host no permitido: $u" }; return@repeat }
            require(code == 200) { "HTTP $code" }
            return c.inputStream.use { it.readBytes() }
        }
        error("demasiadas redirecciones")
    }

    // ---------------------------------------------------------------- tags

    private val std = mapOf(
        "title" to FieldKey.TITLE, "artist" to FieldKey.ARTIST, "album" to FieldKey.ALBUM, "album_artist" to FieldKey.ALBUM_ARTIST,
        "date" to FieldKey.YEAR, "track" to FieldKey.TRACK, "disc" to FieldKey.DISC_NO, "genre" to FieldKey.GENRE,
        "grouping" to FieldKey.GROUPING, "comment" to FieldKey.COMMENT, "composer" to FieldKey.COMPOSER,
    )
    private val audioExt = setOf("mp3", "m4a", "mp4", "aac", "flac")
    private fun isAudio(f: File) = f.isFile && f.extension.lowercase() in audioExt

    private fun customGet(tag: Tag, name: String): String? = when (tag) {
        is Mp4Tag -> tag.getFirst("----:com.apple.iTunes:$name").ifBlank { null }
        else -> tag.getFields("TXXX").mapNotNull { (it as? org.jaudiotagger.tag.id3.AbstractID3v2Frame)?.body as? FrameBodyTXXX }
            .firstOrNull { it.description == name }?.text?.ifBlank { null }
    }

    /** Sets (or with null, removes) the custom tags in one go. */
    private fun customSet(tag: Tag, values: Map<String, String?>) {
        if (values.isEmpty()) return
        when (tag) {
            is Mp4Tag -> values.forEach { (k, v) ->
                val id = "----:com.apple.iTunes:$k"
                tag.deleteField(id)
                if (!v.isNullOrBlank()) tag.setField(Mp4TagReverseDnsField(id, "com.apple.iTunes", k, v))
            }
            else -> {
                // All TXXX frames, rebuilt: kept, changed or dropped by description.
                val keep = LinkedHashMap<String, String>()
                tag.getFields("TXXX").forEach { f ->
                    val b = (f as? org.jaudiotagger.tag.id3.AbstractID3v2Frame)?.body as? FrameBodyTXXX ?: return@forEach
                    keep[b.description] = b.text
                }
                values.forEach { (k, v) -> if (v.isNullOrBlank()) keep.remove(k) else keep[k] = v }
                tag.deleteField("TXXX")
                keep.forEach { (k, v) ->
                    val frame = ID3v23Frame("TXXX")
                    frame.body = FrameBodyTXXX(TextEncoding.UTF_16, k, v)
                    tag.addField(frame)
                }
            }
        }
    }

    private fun open(f: File): AudioFile {
        // Read it whole first: pCloud Drive downloads on demand, and a half-read file can't be written.
        f.inputStream().use { s -> val b = ByteArray(1 shl 20); while (s.read(b) > 0) Unit }
        val af = AudioFileIO.read(f)
        if (af is MP3File && af.hasID3v2Tag() && af.getID3v2Tag() !is ID3v23Tag) {
            val v23 = ID3v23Tag(af.getID3v2Tag())
            af.setID3v2Tag(v23)
            af.setTag(v23)
        }
        return af
    }

    /** One item of a "tags" step. Returns what changed (empty: nothing to do). */
    fun applyTags(file: File, item: JSONObject, dryRun: Boolean, cover: File? = null): List<String> {
        val af = open(file)
        val tag = af.tagOrCreateAndSetDefault
        val changes = mutableListOf<String>()
        item.optJSONObject("set")?.let { s ->
            for (k in s.keys()) {
                val key = std[k] ?: continue
                val v = if (s.isNull(k)) null else s.get(k).toString()
                val cur = tag.getFirst(key).ifBlank { null }
                if (cur == v) continue
                changes += "$k: ${cur ?: "∅"} → ${v ?: "∅"}"
                if (!dryRun) { if (v == null) tag.deleteField(key) else tag.setField(key, v) }
            }
        }
        item.optJSONObject("custom")?.let { c ->
            val want = LinkedHashMap<String, String?>()
            for (k in c.keys()) {
                val v = if (c.isNull(k)) null else c.get(k).toString()
                if (customGet(tag, k) != v?.ifBlank { null }) { want[k] = v; changes += "$k → ${v ?: "∅"}" }
            }
            if (!dryRun) customSet(tag, want)
        }
        if (cover != null) {
            changes += "portada"
            if (!dryRun) { tag.deleteArtworkField(); tag.setField(ArtworkFactory.createArtworkFromFile(cover)) }
        }
        if (changes.isNotEmpty() && !dryRun) {
            AudioFileIO.write(af)
            // Never leave a broken file: it must still read, with a length.
            val back = AudioFileIO.read(file)
            check(back.audioHeader.trackLength > 0) { "tras escribir, el archivo no tiene duración" }
        }
        return changes
    }

    /** Every tag of a file, for Claude to look at. */
    fun dump(f: File): JSONObject {
        val af = AudioFileIO.read(f)
        val o = JSONObject().put("path", f.path).put("seconds", af.audioHeader.trackLength).put("format", af.audioHeader.format)
            .put("bitrate", af.audioHeader.bitRate)
        val tag = af.tag ?: return o
        val t = JSONObject()
        std.forEach { (k, key) -> tag.getFirst(key).ifBlank { null }?.let { t.put(k, it) } }
        o.put("tags", t)
        val c = JSONObject()
        when (tag) {
            is Mp4Tag -> tag.fields.forEach { f2 -> (f2 as? Mp4TagReverseDnsField)?.let { c.put(it.descriptor, it.content) } }
            else -> tag.getFields("TXXX").forEach { f2 -> ((f2 as? org.jaudiotagger.tag.id3.AbstractID3v2Frame)?.body as? FrameBodyTXXX)?.let { c.put(it.description, it.text) } }
        }
        o.put("custom", c).put("cover", tag.firstArtwork?.let { "${it.width}x${it.height}" } ?: JSONObject.NULL)
        if (af is MP3File) o.put("id3", af.getID3v2Tag()?.majorVersion?.toInt() ?: JSONObject.NULL)
        return o
    }

    // ---------------------------------------------------------------- covers

    /** A cover ready to embed: a JPEG or PNG of at least 420 px, made a JPEG of at most [maxSide] px. */
    private fun prepareCover(bytes: ByteArray, maxSide: Int): File {
        require(bytes.size > 5_000) { "imagen demasiado pequeña (${bytes.size} bytes)" }
        val jpeg = bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        val png = bytes.size > 8 && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte()
        require(jpeg || png) { "no es una imagen JPEG/PNG" }
        val src = File.createTempFile("director-cover-", if (png) ".png" else ".jpg").apply { writeBytes(bytes); deleteOnExit() }
        val img = javax.imageio.ImageIO.read(src) ?: error("imagen ilegible")
        require(minOf(img.width, img.height) >= 420) { "imagen de ${img.width}x${img.height}: menos de 420 px" }
        val out = File.createTempFile("director-cover-", ".jpg").apply { deleteOnExit() }
        val scale = if (img.width >= img.height) "scale='min($maxSide,iw)':-2" else "scale=-2:'min($maxSide,ih)'"
        val (code, msg) = Tools.run(Tools.ffmpeg, "-nostdin", "-v", "error", "-y", "-i", src.path, "-vf", scale, "-q:v", "2", out.path, timeoutSec = 60)
        check(code == 0 && out.length() > 0) { "ffmpeg: ${msg.take(200)}" }
        return out
    }

    // ---------------------------------------------------------------- jobs

    private fun items(step: JSONObject): JSONArray {
        step.optJSONArray("items")?.let { return it }
        val plan = step.optString("plan").ifBlank { null } ?: return JSONArray()
        val bytes = if (plan.startsWith("mac/")) repoFile(plan) ?: error("no encuentro $plan en el repo")
            else File(Live.dir, plan).takeIf { it.isFile && inside(it, listOf(Live.dir.path)) }?.readBytes() ?: error("no encuentro $plan")
        val t = String(bytes, Charsets.UTF_8).trim()
        return if (t.startsWith("[")) JSONArray(t) else JSONObject(t).getJSONArray("items")
    }

    /**
     * Runs a job (see DIRECTOR.md). Its result goes to `outbox/<name>.result.json`; progress to
     * live.json like any other task. [answer] writes a text answer for the order.
     */
    fun run(root: String, order: JSONObject, name: String, ops: Ops) {
        if (!running.compareAndSet(false, true)) { Inbox.answer(root, name, "Ocupada con otra orden: se queda en la cola"); return }
        val id = order.optString("id").ifBlank { name.removeSuffix(".json") }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dryRun = order.optBoolean("dryRun", false)
        val doneFile = File(jobsDir, "$id.done")
        val done = (if (doneFile.isFile) doneFile.readLines() else emptyList()).toMutableSet()
        val result = JSONObject().put("id", id).put("dryRun", dryRun).put("started", System.currentTimeMillis())
        val steps = JSONArray()
        Job.begin(id)
        ops.log("director", "job $id${if (dryRun) " (prueba)" else ""}: ${order.optJSONArray("steps")?.length() ?: 0} pasos")
        try {
            val arr = order.optJSONArray("steps") ?: JSONArray()
            for (s in 0 until arr.length()) {
                if (Job.stop) break
                val step = arr.getJSONObject(s)
                val op = step.optString("op")
                Job.phase = "paso ${s + 1}/${arr.length()}: $op"
                val r = runCatching { step(root, op, step, id, s, dryRun, done, doneFile, ops) }
                    .getOrElse { JSONObject().put("error", it.toString()) }
                steps.put(r.put("op", op))
                Live.write(force = true)
            }
        } finally {
            result.put("steps", steps).put("stopped", Job.stop).put("finished", System.currentTimeMillis())
            Job.end("$id terminado${if (Job.stop) " (parado)" else ""}")
            Live.write(force = true)
            Inbox.answer(root, "$id.result", result.toString(1))
            ops.log("director", "job $id terminado")
            running.set(false)
            pushStatus(force = true)
        }
    }

    private fun step(root: String, op: String, step: JSONObject, id: String, s: Int, dryRun: Boolean, done: MutableSet<String>, doneFile: File, ops: Ops): JSONObject {
        val r = JSONObject()
        val errors = JSONArray()
        fun err(path: String, e: Any) { if (errors.length() < 500) errors.put(JSONObject().put("path", path).put("error", e.toString())); Job.error("$path: $e") }
        fun mark(key: String) { if (!dryRun) synchronized(done) { done += key; doneFile.appendText(key + "\n") } }
        when (op) {
            "cli" -> r.put("output", Inbox.runCli(step.optJSONArray("args")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()).takeLast(400_000))

            "fetch" -> {
                val body = download(step.getString("url"), step.optString("post").ifBlank { null })
                r.put("bytes", body.size).put("body", String(body, Charsets.UTF_8).take(800_000))
            }

            "list" -> {
                val dir = readable(root, step.optString("path")) ?: error("no existe: ${step.optString("path")}")
                val depth = step.optInt("depth", 1).coerceIn(1, 6)
                val out = JSONArray()
                dir.walkTopDown().maxDepth(depth).drop(1).take(5000).forEach { f ->
                    out.put(JSONObject().put("path", nfc(f.relativeTo(dir).path)).put("dir", f.isDirectory).put("size", if (f.isFile) f.length() else JSONObject.NULL))
                }
                r.put("entries", out)
            }

            "readTags" -> {
                val files = targets(root, step, readOnly = true).take(step.optInt("max", 200).coerceAtMost(500))
                r.put("files", JSONArray(files.map { f -> runCatching { dump(f) }.getOrElse { JSONObject().put("path", f.path).put("error", it.toString()) } }))
            }

            "verify" -> {
                val files = targets(root, step, readOnly = true)
                val need = step.optJSONArray("requireCustom")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                val needStd = step.optJSONArray("requireTags")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                var ok = 0; var noCover = 0
                Job.total = files.size; Job.done.set(0)
                parallel(files, step.optInt("workers", 3)) { f ->
                    Job.current = f.name
                    runCatching {
                        val af = AudioFileIO.read(f)
                        val tag = af.tag
                        val miss = need.filter { tag == null || customGet(tag, it) == null } +
                            needStd.filter { k -> tag == null || std[k]?.let { tag.getFirst(it).isBlank() } ?: true }
                        when {
                            af.audioHeader.trackLength <= 0 -> err(f.path, "sin duración")
                            miss.isNotEmpty() -> err(f.path, "faltan: ${miss.joinToString()}")
                            else -> synchronized(r) { ok++ }
                        }
                        if (tag?.firstArtwork == null) synchronized(r) { noCover++ }
                    }.onFailure { err(f.path, it) }
                    Job.done.incrementAndGet(); Live.write()
                }
                r.put("files", files.size).put("ok", ok).put("withoutCover", noCover)
            }

            "tags" -> {
                val list = items(step)
                val base = step.optString("base")
                var changed = 0; var same = 0
                val todo = (0 until list.length()).map { list.getJSONObject(it) }.filter { "$s:" + it.getString("path") !in done }
                Job.total = todo.size; Job.done.set(0)
                val coverCache = HashMap<String, File>()
                parallel(todo, step.optInt("workers", 3).coerceIn(1, 4)) { item ->
                    if (Job.stop) return@parallel
                    val rel = (if (base.isNotEmpty()) "$base/" else "") + item.getString("path")
                    Job.current = rel.substringAfterLast('/')
                    val f = writable(root, rel)
                    if (f == null || !isAudio(f)) { err(rel, "no existe"); Job.done.incrementAndGet(); return@parallel }
                    runCatching {
                        val cover = item.optJSONObject("cover")?.let { c -> coverFor(root, c, coverCache, step.optInt("maxSide", 1000)) }
                        val ch = applyTags(f, item, dryRun, cover)
                        synchronized(r) { if (ch.isEmpty()) same++ else changed++ }
                        if (dryRun && ch.isNotEmpty() && (r.optJSONArray("preview")?.length() ?: 0) < 50) synchronized(r) { r.append("preview", JSONObject().put("path", rel).put("changes", JSONArray(ch))) }
                        mark("$s:" + item.getString("path"))
                    }.onFailure { err(rel, it) }
                    Job.done.incrementAndGet(); Live.write()
                }
                r.put("items", list.length()).put("changed", changed).put("unchanged", same).put("skippedDone", list.length() - todo.size)
                if (!dryRun) ops.log("director", "tags: $changed cambiados, $same sin cambios, ${errors.length()} errores")
            }

            "cover" -> {
                val c = step.getJSONObject("source")
                val img = coverFor(root, c, HashMap(), step.optInt("maxSide", 1000))
                val files = targets(root, step, readOnly = false)
                var n = 0
                files.forEach { f ->
                    runCatching { if (applyTags(f, JSONObject(), dryRun, img).isNotEmpty()) n++ }.onFailure { err(f.path, it) }
                }
                r.put("files", files.size).put("embedded", n)
                // Also kept as the folder's cover.jpg when asked.
                if (step.optBoolean("saveAsFolderJpg") && !dryRun) files.map { it.parentFile }.distinct().forEach { d ->
                    val jpg = File(d, "cover.jpg"); if (!jpg.exists()) img.copyTo(jpg)
                }
            }

            "rename" -> {
                val list = items(step)
                val moves = File(jobsDir, "$id.moves.jsonl")
                var n = 0
                for (k in 0 until list.length()) {
                    val m = list.getJSONObject(k)
                    val from = writable(root, m.getString("from"))
                    if (from == null) { err(m.getString("from"), "no existe"); continue }
                    val toRel = m.getString("to")
                    require(!toRel.split('/').any { it == ".." || it == "." }) { "ruta no válida: $toRel" }
                    // The folders that exist already as the disk spells them, the new names in NFD (pCloud Drive).
                    val segs = toRel.split('/').filter { it.isNotEmpty() }
                    var at = File(root)
                    for ((i, seg) in segs.withIndex()) {
                        val existing = File(at, seg).takeIf { it.exists() } ?: at.listFiles()?.firstOrNull { nfc(it.name) == nfc(seg) }
                        at = if (existing != null && i < segs.size - 1) existing else File(at, nfd(seg))
                    }
                    val to = at
                    if (!inside(to.parentFile ?: File(root), listOf(root))) { err(toRel, "fuera de la biblioteca"); continue }
                    if (to.exists() && to.canonicalPath != from.canonicalPath) { err(toRel, "ya existe"); continue }
                    if (!dryRun) {
                        to.parentFile.mkdirs()
                        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        moves.appendText(JSONObject().put("from", from.path).put("to", to.path).put("at", System.currentTimeMillis()).toString() + "\n")
                    }
                    n++
                }
                r.put("moved", n)
                if (!dryRun) ops.log("director", "rename: $n movidos (deshacer: jobs/$id.moves.jsonl)")
            }

            "write" -> {
                val rel = step.getString("path")
                require(rel.substringAfterLast('.').lowercase() in setOf("json", "txt", "m3u")) { "solo .json, .txt o .m3u" }
                val bytes = step.optString("content").ifBlank { null }?.toByteArray()
                    ?: step.optString("from").ifBlank { null }?.let { repoFile(it) } ?: error("sin contenido")
                val parent = writable(root, rel.substringBeforeLast('/', "")) ?: error("no existe la carpeta de $rel")
                val target = parent.listFiles()?.firstOrNull { nfc(it.name) == nfc(rel.substringAfterLast('/')) } ?: File(parent, nfd(rel.substringAfterLast('/')))
                if (!dryRun) {
                    if (target.isFile) target.copyTo(File(jobsDir, "$id.${target.name}.bak"), overwrite = true)
                    val tmp = File(parent, ".tmp-" + target.name)
                    tmp.writeBytes(bytes)
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                r.put("path", target.path).put("bytes", bytes.size)
            }

            else -> error("operación desconocida: $op (cli, fetch, list, readTags, verify, tags, cover, rename, write)")
        }
        if (errors.length() > 0) r.put("errors", errors)
        return r
    }

    private fun coverFor(root: String, c: JSONObject, cache: HashMap<String, File>, maxSide: Int): File {
        val key = c.toString()
        cache[key]?.let { return it }
        val bytes = c.optString("url").ifBlank { null }?.let { download(it) }
            ?: c.optString("file").ifBlank { null }?.let { (readable(root, it) ?: error("no existe: $it")).readBytes() }
            ?: error("portada sin url ni file")
        var img = prepareCover(bytes, maxSide)
        // A two-panel booklet spread (back + front): the right half is the front.
        if (c.optBoolean("rightHalf")) {
            val half = File.createTempFile("director-cover-", ".jpg").apply { deleteOnExit() }
            Tools.run(Tools.ffmpeg, "-nostdin", "-v", "error", "-y", "-i", img.path, "-vf", "crop=iw/2:ih:iw/2:0", "-q:v", "2", half.path)
            if (half.length() > 0) img = half
        }
        return img.also { cache[key] = it }
    }

    /** The audio files a step is about: "paths" (files) and/or "folder" (recursive). */
    private fun targets(root: String, step: JSONObject, readOnly: Boolean): List<File> {
        val get: (String) -> File? = if (readOnly) { p -> readable(root, p) } else { p -> writable(root, p) }
        val out = mutableListOf<File>()
        step.optJSONArray("paths")?.let { a -> for (k in 0 until a.length()) get(a.getString(k))?.takeIf { isAudio(it) }?.let { out += it } }
        step.optString("folder").ifBlank { null }?.let { d -> get(d)?.walkTopDown()?.filter { isAudio(it) && !it.name.startsWith(".") }?.sortedBy { it.path }?.let { out += it } }
        return out
    }

    private fun <T> parallel(list: List<T>, workers: Int, body: (T) -> Unit) {
        val pool = Executors.newFixedThreadPool(workers.coerceIn(1, 4))
        list.forEach { x -> pool.submit { runCatching { body(x) } } }
        pool.shutdown()
        while (!pool.awaitTermination(2, TimeUnit.SECONDS)) { Live.write(); pushStatus() }
    }
}
