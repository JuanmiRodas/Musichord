package com.music.bitchord.data.library

import android.content.Context
import android.os.Build
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * BitChord Audio: the sync server (Cloudflare, or Oracle Cloud) — one database of likes for this phone and
 * the Mac, instead of a file each in pCloud.
 *
 * - Where it is comes from pCloud (`.bitchord-library/server.json`: `url`, and for a server
 *   with its own certificate `pin`, the hash of its key — not secret); the access key is
 *   typed in Settings › Services.
 * - Every like and un-like made here goes to it a few seconds later ([send]); what waits for
 *   a connection is kept in order and sent when there is one.
 * - What the other devices did comes back at once: while the app is open, a request waits on
 *   the server until something changes (up to 50 s, then again); in the background, every
 *   15 minutes. Each one is applied like a BitChord Likes line ([BitChordLikes.applyOther]).
 * - A server with its own certificate (Oracle) is trusted by that exact key only; one on
 *   Cloudflare by the system, like any site.
 *
 * pCloud's BitChord Likes files go on being written too, until the Mac talks to the server.
 */
object SyncServer {

    private const val TAG = "BitChord"
    private const val PREFS = "bitchord_sync_server"
    private const val PENDING = "pending"
    private const val CURSOR = "cursor"
    private const val CONFIG = "config"
    private const val CONFIG_FILE = ".bitchord-library/server.json"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendLock = Mutex()
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var foreground = false
    @Volatile private var lastError: String? = null

    private val device: String
        get() = "phone-" + (Build.MODEL ?: "android").lowercase().replace(Regex("[^a-z0-9_-]+"), "_")

    private data class Config(val url: String, val pin: String)

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        runCatching {
            androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onStart(owner: androidx.lifecycle.LifecycleOwner) { foreground = true }
                override fun onStop(owner: androidx.lifecycle.LifecycleOwner) { foreground = false }
            })
        }
        scope.launch {
            delay(20_000)
            var configCheckedAt = 0L
            while (true) {
                if (System.currentTimeMillis() - configCheckedAt > 6 * 60 * 60_000L) {
                    runCatching { refreshConfig() }.onFailure { TrackLog.w(TAG, "sync server: ${it.message}") }
                    configCheckedAt = System.currentTimeMillis()
                }
                val ready = config() != null && token().isNotEmpty() && AppSettings.meteredConnection.value != null
                if (!ready) { delay(60_000); continue }
                CloudDocs.tick()
                runCatching { send() }.onFailure { note("sending", it) }
                val waited = runCatching { receive(wait = foreground) }.onFailure { note("receiving", it) }.isSuccess
                if (!waited) delay(60_000) else if (!foreground) delay(15 * 60_000L)
            }
        }
    }

    private fun token(): String = AppSettings.syncServerToken.value.trim()

    /**
     * Settings › Services: whether the server takes [key] — as (HTTP code, body) for
     * ServiceKeys; -1 with why when it can't be reached or isn't set up yet.
     */
    fun check(key: String): Pair<Int, String> = runCatching {
        val c = config() ?: return -1 to "no server in pCloud yet (.bitchord-library/server.json)"
        client(c).newCall(
            Request.Builder().url(c.url + "/v1/likes?since=999999999999").header("Authorization", "Bearer " + key.trim())
                .header("X-BitChord-Device", device).build(),
        ).execute().use { r -> r.code to "" }
    }.getOrElse { -1 to (it.message ?: it.javaClass.simpleName) }

    private fun note(what: String, e: Throwable) {
        val msg = "${e.javaClass.simpleName}: ${e.message}"
        if (msg != lastError) TrackLog.w(TAG, "sync server: $what failed — $msg")
        lastError = msg
    }

    private fun config(): Config? = runCatching {
        val o = JSONObject(prefs?.getString(CONFIG, null) ?: return null)
        Config(o.getString("url").trimEnd('/'), o.optString("pin"))
    }.getOrNull()

    /** Where the server is, from pCloud (written when it was set up). */
    private suspend fun refreshConfig() {
        val lib = SeriesCatalog.libraryUrl() ?: return
        val text = WebDavClient.readText(
            lib + SeriesCatalog.encodePath(CONFIG_FILE), AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, 64 * 1024,
        ).getOrNull() ?: return
        val o = JSONObject(text)
        val url = o.optString("url").trimEnd('/')
        val pin = o.optString("pin")
        // A pin only for a server with its own certificate (Oracle); Cloudflare's is a normal one.
        if (!url.startsWith("https://") || (pin.isNotEmpty() && !pin.startsWith("sha256/"))) return
        val before = prefs?.getString(CONFIG, null)
        val now = JSONObject().put("url", url).put("pin", pin).toString()
        if (before != now) {
            prefs?.edit()?.putString(CONFIG, now)?.apply()
            clients.clear()
            TrackLog.d(TAG, "sync server: at $url")
        }
    }

    // ---- HTTP, trusting only the server's own key ----

    private val clients = java.util.concurrent.ConcurrentHashMap<String, OkHttpClient>()

    /** A server with an ordinary certificate (Cloudflare): the system's trust. */
    private val plainClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(70, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private fun client(c: Config): OkHttpClient = if (c.pin.isEmpty()) plainClient else clients.getOrPut(c.pin) {
        val want = c.pin.removePrefix("sha256/")
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = throw java.security.cert.CertificateException("no clients")
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull() ?: throw java.security.cert.CertificateException("no certificate")
                val got = android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded), android.util.Base64.NO_WRAP)
                if (got != want) throw java.security.cert.CertificateException("not the sync server's key")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trust)
            // The key itself is checked above; the address is an IP.
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(70, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private fun request(c: Config, path: String): Request.Builder =
        Request.Builder().url(c.url + path)
            .header("Authorization", "Bearer " + token())
            .header("X-BitChord-Device", device)

    /** BitChord Audio: whether there is a server and a key for it. */
    internal fun ready(): Boolean = config() != null && token().isNotEmpty()

    /** A request of [CloudDocs]: a GET, or a POST of [body]. [quick]: something is waiting on it. */
    internal fun call(path: String, body: JSONObject? = null, quick: Boolean = false): JSONObject {
        val c = config() ?: error("no server")
        val http = client(c).newBuilder().callTimeout(if (quick) 6 else 60, TimeUnit.SECONDS).build()
        val request = request(c, path)
        if (body != null) request.post(body.toString().toRequestBody("application/json".toMediaType()))
        return http.newCall(request.build()).execute().use { r ->
            if (!r.isSuccessful) error("HTTP ${r.code}")
            JSONObject(r.body?.string().orEmpty())
        }
    }

    // ---- Sending ----

    /** A BitChord Likes line made here ([BitChordLikes.record]): queued and sent shortly. */
    fun queue(op: JSONObject) {
        val p = prefs ?: return
        synchronized(this) {
            p.edit().putString(PENDING, (p.getString(PENDING, "") ?: "") + op.toString() + "\n").apply()
        }
        scope.launch {
            delay(3_000)
            runCatching { send() }.onFailure { note("sending", it) }
        }
    }

    private suspend fun send() = sendLock.withLock {
        val p = prefs ?: return@withLock
        val c = config() ?: return@withLock
        if (token().isEmpty()) return@withLock
        val pending = synchronized(this) { p.getString(PENDING, "") ?: "" }
        val lines = pending.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return@withLock
        val ops = JSONArray()
        lines.forEach { runCatching { ops.put(JSONObject(it)) } }
        val body = JSONObject().put("ops", ops).toString().toRequestBody("application/json".toMediaType())
        client(c).newCall(request(c, "/v1/likes").post(body).build()).execute().use { r ->
            if (!r.isSuccessful) error("HTTP ${r.code}")
            val accepted = JSONObject(r.body?.string().orEmpty()).optInt("accepted")
            TrackLog.d(TAG, "sync server: ${lines.size} changes sent ($accepted new)")
        }
        synchronized(this) {
            val now = p.getString(PENDING, "") ?: ""
            p.edit().putString(PENDING, now.removePrefix(pending)).apply()
        }
        lastError = null
    }

    // ---- Receiving ----

    private suspend fun receive(wait: Boolean) {
        val p = prefs ?: return
        val c = config() ?: return
        var cursor = p.getLong(CURSOR, 0L)
        do {
            val path = "/v1/likes?since=$cursor" + if (wait) "&wait=50" else ""
            val o = client(c).newCall(request(c, path).get().build()).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code}")
                JSONObject(r.body?.string().orEmpty())
            }
            if (o.optBoolean("reset")) {
                // Away longer than the server keeps changes: every recording's latest instead.
                val s = client(c).newCall(request(c, "/v1/state").get().build()).execute().use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    JSONObject(r.body?.string().orEmpty())
                }
                applyAll(s.optJSONArray("state"))
                cursor = s.optLong("seq", cursor)
                p.edit().putLong(CURSOR, cursor).apply()
                TrackLog.d(TAG, "sync server: caught up from its state")
                return
            }
            applyAll(o.optJSONArray("ops"))
            cursor = o.optLong("seq", cursor)
            p.edit().putLong(CURSOR, cursor).apply()
            lastError = null
        } while (o.optBoolean("more"))
    }

    private fun applyAll(ops: JSONArray?) {
        ops ?: return
        var liked = 0; var unliked = 0; var back = 0
        for (i in 0 until ops.length()) {
            val o = ops.optJSONObject(i) ?: continue
            if (o.optString("device") == device) continue
            when (BitChordLikes.applyOther(o, o.optLong("at"), o.optString("device"))) {
                BitChordLikes.Applied.LIKED -> liked++
                BitChordLikes.Applied.UNLIKED -> unliked++
                BitChordLikes.Applied.BACK -> back++
                BitChordLikes.Applied.NOTHING -> {}
            }
        }
        if (liked + unliked + back > 0) {
            TrackLog.d(TAG, "sync server: $liked liked and $unliked un-liked here from the other devices; $back un-likes undone by a later like there")
        }
    }
}
