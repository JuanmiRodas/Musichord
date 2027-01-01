package com.music.bitchord.data

import android.content.Context
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.BackupVersions
import com.music.bitchord.data.webdav.CloudFolder
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * BitChord Audio: what the app has learnt about your songs, backed up to your
 * pCloud once a day — and put back from there on a phone that has none of it
 * (a new phone, a reinstall).
 *
 * Kept on the device first; pCloud is the copy. Covered: the source chosen
 * for each song and the song each copy stands in for, video mode's linked
 * videos and its measured syncs, lyrics flagged wrong and lyrics offsets,
 * liked songs that aren't YouTube's, and learnt artist names. (Edited
 * details and the lyrics you kept already live in pCloud as you change them.)
 *
 * Files under `<CloudFolder>/backup/` in the WebDAV root.
 */
object CloudBackup {
    private const val TAG = "Backup"
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val KEY_LAST = "last_backup"

    private val PREFS = listOf(
        "bitchord_source_choices",
        "bitchord_song_origins",
        "bitchord_video_mode",
        "bitchord_videos_found",
        "bitchord_bad_lyrics",
        "bitchord_lyric_offsets",
        "bitchord_local_likes",
        "bitchord_not_same",
        "bitchord_artist_links",
        "bitchord_youtube_twins",
        "bitchord_youtube_refused",
        "bitchord_verified_copies",
        com.music.bitchord.data.sources.HeardLinks.PREFS,
        // BitChord Audio: un-likes and likes-again, with their times (merged: the latest wins).
        LikedMusicCache.UNLIKED_PREFS,
        LikedMusicCache.LIKED_AT_PREFS,
    )
    private val FILES = listOf(com.music.bitchord.playback.smart.VideoAligner.FILE)

    /**
     * BitChord Audio: the big databases, sent once a week at night, compressed, an entry at a
     * time. They used to be sent whole every day, each read into memory at once (the people alone
     * are 130 MB of text), and were too big to be read back.
     */
    private class Big(val file: String, val export: suspend (File) -> Boolean, val empty: () -> Boolean, val load: () -> Unit)
    private val BIG = listOf(
        Big(com.music.bitchord.data.dna.SongDna.FILE, { com.music.bitchord.data.dna.SongDna.export(it) }, { com.music.bitchord.data.dna.SongDna.isEmpty }, { com.music.bitchord.data.dna.SongDna.load() }),
        Big(com.music.bitchord.data.dna.DnaPeople.FILE, { com.music.bitchord.data.dna.DnaPeople.export(it) }, { com.music.bitchord.data.dna.DnaPeople.isEmpty }, { com.music.bitchord.data.dna.DnaPeople.load() }),
        Big(SongFamily.FILE, { SongFamily.export(it) }, { SongFamily.isEmpty }, { SongFamily.load() }),
    )
    private const val WEEK_MS = 7 * DAY_MS

    /** Whether the sync server has [name], so pCloud needn't. */
    private fun onServer(name: String): Boolean = when (name) {
        "bitchord_local_likes", LikedMusicCache.UNLIKED_PREFS, LikedMusicCache.LIKED_AT_PREFS ->
            com.music.bitchord.data.library.LikeBook.leads && com.music.bitchord.data.library.LikeBook.onServer
        else -> com.music.bitchord.data.library.PrefsDocs.has(name)
    }

    private fun wifi() = AppSettings.meteredConnection.value == false

    private suspend fun sendBig(context: Context) {
        val dir = dir() ?: return
        val meta = context.getSharedPreferences("bitchord_backup", Context.MODE_PRIVATE)
        for (b in BIG) {
            if (System.currentTimeMillis() - meta.getLong("big:" + b.file, 0L) < WEEK_MS) continue
            if (!NightShift.breathe(::wifi)) return
            val tmp = File(context.cacheDir, b.file + ".gz")
            try {
                if (!b.export(tmp)) continue
                sendVersion(dir, b.file, tmp)
                meta.edit().putLong("big:" + b.file, System.currentTimeMillis()).apply()
                TrackLog.d(TAG, "backup: ${b.file} sent (${tmp.length() / 1024} KB)")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "backup: ${b.file} not sent: ${e.message}")
            } finally {
                tmp.delete()
            }
        }
    }

    /**
     * BitChord Audio: this week's [file], under a name of its own, so the one before stays whole while
     * it goes up. Tried again when it fails, each time read from its start, and only good when pCloud
     * has it at its full size; then the versions before the last two go.
     */
    private suspend fun sendVersion(dir: String, file: String, from: File) {
        WebDavClient.ensureCollection(dir, user, pass)
        val name = BackupVersions.name(file, java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date()))
        var why: Throwable? = null
        for (attempt in 1..SENDS) {
            val sent = from.inputStream().use {
                WebDavClient.putFile(dir + name, it, from.length(), "application/gzip", user, pass, overwrite = true)
            }
            var there = WebDavClient.listFiles(dir, user, pass).getOrNull()
            // Just sent, it may take pCloud a moment to list it: looked for again before it is sent again.
            if (sent.isSuccess && there?.any { it.displayName == name } != true) {
                delay(10_000L)
                there = WebDavClient.listFiles(dir, user, pass).getOrNull()
            }
            val size = there?.firstOrNull { it.displayName == name }?.size
            if (size == from.length()) {
                // Only in the app's folder in the library: nothing of the old one is deleted.
                if (dir.contains("/.bitchord-library/")) BackupVersions.old(file, there.map { it.displayName }).forEach { WebDavClient.delete(dir + it, user, pass) }
                return
            }
            why = sent.exceptionOrNull() ?: java.io.IOException("pCloud has $size of ${from.length()} bytes")
            TrackLog.w(TAG, "backup: $file, try $attempt of $SENDS: ${why.javaClass.simpleName} ${why.message}")
            delay(20_000L * attempt)
        }
        throw why ?: java.io.IOException("not sent")
    }
    private const val SENDS = 3

    /** The big databases this phone has nothing of, taken from pCloud. */
    private suspend fun restoreBig(context: Context, dir: String): Int {
        var n = 0
        for (b in BIG) {
            val out = File(context.filesDir, b.file)
            if (!wifi() || out.isFile || !b.empty()) continue
            val gz = File(context.cacheDir, b.file + ".gz")
            try {
                val versions = BackupVersions.of(b.file, WebDavClient.listFiles(dir, user, pass).getOrNull().orEmpty().map { it.displayName })
                if (versions.any { WebDavClient.download(dir + it, user, pass, gz).isSuccess && whole(gz) }) {
                    java.util.zip.GZIPInputStream(gz.inputStream().buffered()).use { i -> out.outputStream().use { i.copyTo(it) } }
                } else if (WebDavClient.download(dir + b.file, user, pass, out).isFailure) { // As it was sent before.
                    out.delete()
                    continue
                }
                b.load()
                n++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                out.delete()
                TrackLog.w(TAG, "backup: ${b.file} not restored: ${e.message}")
            } finally {
                gz.delete()
            }
        }
        return n
    }

    /** Whether [gz] opens to its end: one cut short gives way to the version before. */
    private fun whole(gz: File): Boolean = gz.length() > 0 && runCatching {
        java.util.zip.GZIPInputStream(gz.inputStream().buffered()).use { i -> val b = ByteArray(64 * 1024); while (i.read(b) >= 0) Unit }
    }.isSuccess

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + JobCost("CloudBackup"))

    @Volatile private var appContext: Context? = null
    private val pending = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** Sets that are merged with pCloud's on every start, not only restored when empty. */
    private val MERGED = setOf("bitchord_local_likes")

    /**
     * BitChord Audio: [name] sent to pCloud a few seconds after it changes —
     * for what must not live only on the phone (likes YouTube doesn't hold),
     * rather than waiting for the daily backup.
     */
    fun soon(name: String) {
        val app = appContext ?: return
        if (onServer(name)) return
        pending.remove(name)?.cancel()
        pending[name] = scope.launch {
            delay(8_000)
            val dir = dir() ?: return@launch
            runCatching {
                WebDavClient.ensureCollection(dir.removeSuffix("backup/"), user, pass)
                WebDavClient.ensureCollection(dir, user, pass)
                val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                if (put(dir + "$name.json", encode(prefs.all).toString())) TrackLog.d(TAG, "backup: $name sent to pCloud")
            }.onFailure { TrackLog.w(TAG, "backup: $name not sent: ${it.message}") }
        }
    }

    /**
     * BitChord Audio: the songs set apart, by hand and by ear, for the Mac's mapping to respect:
     * `apart.json` beside the backups' folder, whatever the app itself keeps them in.
     * `{"version":1,"pairs":[{"a":"<id>","b":"<id>","by":"hand"|"ear"}]}`.
     */
    fun sendApart(afterMs: Long = 8_000) {
        if (appContext == null) return
        pending.remove(APART)?.cancel()
        pending[APART] = scope.launch {
            delay(afterMs)
            val base = CloudFolder.base() ?: return@launch
            val text = com.music.bitchord.data.sources.NotSame.export()
            val meta = appContext?.getSharedPreferences("bitchord_backup", Context.MODE_PRIVATE) ?: return@launch
            if (meta.getInt(APART, 0) == text.hashCode()) return@launch
            WebDavClient.ensureCollection(base, user, pass)
            if (put(base + APART, text)) {
                meta.edit().putInt(APART, text.hashCode()).apply()
                TrackLog.d(TAG, "songs set apart sent to pCloud, for the mapping")
            } else TrackLog.w(TAG, "songs set apart not sent to pCloud: tried again on the next start or change")
        }
    }
    private const val APART = "apart.json"

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        scope.launch {
            // After start-up has settled, and only with pCloud set up.
            delay(20_000)
            CloudFolder.ready()
            val dir = dir() ?: return@launch
            runCatching { restoreMissing(app, dir) }
                .onFailure { TrackLog.w(TAG, "backup: restore failed: ${it.message}") }
            sendApart()
            val meta = app.getSharedPreferences("bitchord_backup", Context.MODE_PRIVATE)
            launch {
                while (true) {
                    if (BIG.any { System.currentTimeMillis() - meta.getLong("big:" + it.file, 0L) >= WEEK_MS }) {
                        NightShift.work("weekly backup", ready = ::wifi) { sendBig(app) }
                    }
                    delay(6 * 60 * 60_000L)
                }
            }
            if (System.currentTimeMillis() - meta.getLong(KEY_LAST, 0L) < DAY_MS) return@launch
            if (runCatching { backUp(app, dir) }.getOrDefault(false)) {
                meta.edit().putLong(KEY_LAST, System.currentTimeMillis()).apply()
            }
        }
    }

    private fun dir(): String? = CloudFolder.base()?.let { it + "backup/" }

    private val user get() = AppSettings.webdavUsername.value
    private val pass get() = AppSettings.webdavPassword.value

    private suspend fun backUp(context: Context, dir: String): Boolean {
        WebDavClient.ensureCollection(dir.removeSuffix("backup/"), user, pass)
        WebDavClient.ensureCollection(dir, user, pass)
        var sent = 0
        for (name in PREFS) {
            if (onServer(name)) continue
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            if (prefs.all.isEmpty()) continue
            if (put(dir + "$name.json", encode(prefs.all).toString())) sent++
        }
        for (name in FILES) {
            val f = File(context.filesDir, name).takeIf { it.isFile } ?: continue
            if (com.music.bitchord.data.library.PrefsDocs.settingsThere) continue
            if (put(dir + name, f.readText())) sent++
        }
        TrackLog.d(TAG, "backup: $sent sets sent to pCloud")
        return true
    }

    private suspend fun put(url: String, text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        return WebDavClient.putFile(url, bytes.inputStream(), bytes.size.toLong(), "application/json", user, pass, overwrite = true)
            .isSuccess
    }

    /** Whatever this phone has nothing of, taken back from pCloud. */
    private suspend fun restoreMissing(context: Context, dir: String) {
        var restored = 0
        // Merge manual unlinks ("not the same song") first so restored likes/links respect them.
        if (!onServer("bitchord_not_same")) run {
            val name = "bitchord_not_same"
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val text = WebDavClient.readText(dir + "$name.json", user, pass, 16 * 1024 * 1024).getOrNull()
            val remote = text?.let { runCatching { JSONObject(it) }.getOrNull() }
            val remotePairs = remote?.optJSONObject("pairs")?.optJSONArray("v")?.let { a ->
                (0 until a.length()).mapTo(HashSet()) { a.getString(it) }
            }.orEmpty()
            val localPairs = prefs.getStringSet("pairs", emptySet()).orEmpty()
            if (remotePairs.any { it !in localPairs }) {
                prefs.edit().putStringSet("pairs", localPairs + remotePairs).apply()
                com.music.bitchord.data.sources.NotSame.reload(context)
                restored++
            }
            if (localPairs.any { it !in remotePairs }) soon(name)
        }
        // Once the one list of likes leads, an old copy has nothing to add to it.
        com.music.bitchord.data.library.LikeBook.read()
        val merge = !com.music.bitchord.data.library.LikeBook.leads
        if (merge) for (name in MERGED) {
            // Added from pCloud: what another phone (or an old install) liked or un-liked.
            // BitChord Audio: for each song the latest of the two wins — a like here and an
            // un-like there (or the reverse) by their times; marks without a time count as 0.
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val text = WebDavClient.readText(dir + "$name.json", user, pass, 16 * 1024 * 1024).getOrNull() ?: continue
            val remote = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val local = prefs.all
            fun likedAt(v: Any?): Long = runCatching { JSONObject(v as String).optLong("at", 0L) }.getOrDefault(0L)
            fun goneAt(v: Any?): Long = (v as? Long) ?: 0L
            fun remoteGoneAt(e: JSONObject?): Long = if (e?.optString("t") == "l") e.optLong("v", 0L) else 0L
            fun remoteLikedAt(e: JSONObject?): Long =
                runCatching { JSONObject(e?.optString("v").orEmpty()).optLong("at", 0L) }.getOrDefault(0L)
            val add = JSONObject()
            val drop = HashSet<String>()
            var newer = 0
            remote.keys().forEach { k ->
                val id = k.substringAfter(':')
                val e = remote.optJSONObject(k)
                when {
                    k.startsWith("liked:") -> when {
                        k in local -> {}
                        "gone:$id" in local -> if (remoteLikedAt(e) > goneAt(local["gone:$id"])) {
                            add.put(k, e); drop += "gone:$id"; newer++
                        }
                        else -> add.put(k, e)
                    }
                    k.startsWith("gone:") -> when {
                        "liked:$id" in local -> if (remoteGoneAt(e) > likedAt(local["liked:$id"])) {
                            add.put(k, e); drop += "liked:$id"; newer++
                        }
                        k !in local -> add.put(k, e)
                    }
                    k.startsWith("link:") -> {
                        val blocked = com.music.bitchord.data.sources.NotSame.blocked(id, e?.optString("v"))
                        if (k !in local && "gone:$id" !in local && !blocked) add.put(k, e)
                    }
                    else -> if (k !in local) add.put(k, e)
                }
                Unit
            }
            if (add.length() > 0 || drop.isNotEmpty()) {
                runCatching {
                    prefs.edit().apply { drop.forEach { remove(it) } }.apply()
                    decodeInto(add, prefs)
                }.onSuccess {
                    restored++
                    TrackLog.d(TAG, "backup: ${add.length()} entries of $name taken from pCloud ($newer later than this phone's)")
                    if (name == "bitchord_local_likes") LocalLikes.init(context)
                }
            }
            // And this phone's own, if pCloud lacks any or has older ones.
            soon(name)
        }
        // BitChord Audio: Liked Music's un-likes and likes-again, merged the same way.
        if (merge) run {
            suspend fun times(name: String): Map<String, Long>? {
                val text = WebDavClient.readText(dir + "$name.json", user, pass, 16 * 1024 * 1024).getOrNull() ?: return null
                val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
                val out = HashMap<String, Long>()
                o.keys().forEach { k -> o.optJSONObject(k)?.takeIf { it.optString("t") == "l" }?.let { out[k] = it.optLong("v") } }
                return out
            }
            val un = times(LikedMusicCache.UNLIKED_PREFS)
            val again = times(LikedMusicCache.LIKED_AT_PREFS)
            if (un != null || again != null) {
                val changed = LikedMusicCache.mergeRemote(un.orEmpty(), again.orEmpty())
                if (changed > 0) {
                    restored++
                    TrackLog.d(TAG, "backup: $changed un-likes of Liked Music changed by pCloud's copy (the latest wins)")
                }
            }
            soon(LikedMusicCache.UNLIKED_PREFS)
            soon(LikedMusicCache.LIKED_AT_PREFS)
        }
        for (name in PREFS) {
            if (name in MERGED || name == "bitchord_not_same") continue
            if (name == LikedMusicCache.UNLIKED_PREFS || name == LikedMusicCache.LIKED_AT_PREFS || onServer(name)) continue
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            if (prefs.all.isNotEmpty()) continue
            val text = WebDavClient.readText(dir + "$name.json", user, pass, 16 * 1024 * 1024).getOrNull() ?: continue
            if (runCatching { decodeInto(JSONObject(text), prefs) }.isSuccess) restored++
        }
        for (name in FILES) {
            val f = File(context.filesDir, name)
            if (f.isFile) continue
            val text = WebDavClient.readText(dir + name, user, pass, 16 * 1024 * 1024).getOrNull() ?: continue
            runCatching { f.writeText(text) }.onSuccess { restored++ }
        }
        if (restored > 0) {
            TrackLog.d(TAG, "backup: $restored sets restored from pCloud")
            com.music.bitchord.playback.smart.VideoAligner.reload(context)
        }
        restoreBig(context, dir).let { if (it > 0) TrackLog.d(TAG, "backup: $it databases restored from pCloud") }
    }

    private fun encode(all: Map<String, *>): JSONObject = JSONObject().apply {
        all.forEach { (k, v) ->
            val e = when (v) {
                is String -> JSONObject().put("t", "s").put("v", v)
                is Boolean -> JSONObject().put("t", "b").put("v", v)
                is Long -> JSONObject().put("t", "l").put("v", v)
                is Int -> JSONObject().put("t", "i").put("v", v)
                is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                is Set<*> -> JSONObject().put("t", "set").put("v", JSONArray(v.map { it.toString() }))
                else -> null
            }
            if (e != null) put(k, e)
        }
    }

    private fun decodeInto(o: JSONObject, prefs: android.content.SharedPreferences) {
        val e = prefs.edit()
        o.keys().forEach { k ->
            val x = o.getJSONObject(k)
            when (x.getString("t")) {
                "s" -> e.putString(k, x.getString("v"))
                "b" -> e.putBoolean(k, x.getBoolean("v"))
                "l" -> e.putLong(k, x.getLong("v"))
                "i" -> e.putInt(k, x.getInt("v"))
                "f" -> e.putFloat(k, x.getDouble("v").toFloat())
                "set" -> {
                    val a = x.getJSONArray("v")
                    e.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet())
                }
            }
        }
        e.apply()
    }
}
