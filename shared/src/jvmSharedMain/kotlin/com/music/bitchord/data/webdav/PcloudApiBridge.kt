package com.music.bitchord.data.webdav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Base64

/**
 * BitChord Audio: pCloud's own HTTP API standing in for its WebDAV, when the
 * WebDAV server stops answering (404 even for the drive's root, as it did
 * for this library on 17 Nov 2026, or WebDAV turned off for an account).
 *
 * The rest of the app keeps speaking WebDAV to `ewebdav.`/`webdav.pcloud.com`
 * — addresses, file ids, links to files all stay as they were. Under that,
 * a refused request is answered here instead:
 *  - PROPFIND (depth 0, 1 or infinity) from `listfolder`, written back as the
 *    multistatus XML a WebDAV server would have sent;
 *  - GET/HEAD from `getfilelink`: the file's own download address on
 *    pCloud's storage servers, fetched with the caller's Range header.
 * Writes (lyrics, tags) are not bridged and fail as before.
 *
 * Signs in with the same email and password (the Basic credential the app
 * already sends), on the API host of the same region (`eapi.` for EU,
 * `api.` for US), and keeps the token for the session.
 */
object PcloudApiBridge {

    private val json = Json { ignoreUnknownKeys = true }

    /** WebDAV refused recently: requests go straight to the API for a while. */
    @Volatile private var webdavDownUntil = 0L

    @Volatile private var token: String? = null

    /**
     * A token from pCloud's own sign-in page (OAuth, which takes the emailed code a
     * password sign-in can't), and the API host it belongs to. When set, every pCloud
     * request goes through the API with it — no password involved at all.
     */
    @Volatile var oauthToken: String? = null
    @Volatile var oauthApi: String? = null

    fun signedInWithPcloud(): Boolean = !oauthToken.isNullOrBlank()
    @Volatile private var preferredApi: String? = null
    private val refusedUntil = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String?>>()
    @Volatile private var tokenFor: String? = null

    @Volatile var lastError: String? = null
        private set

    fun isPcloudHost(host: String): Boolean =
        host.equals("webdav.pcloud.com", true) || host.equals("ewebdav.pcloud.com", true)

    private fun apiHost(webdavHost: String): String =
        if (webdavHost.startsWith("e", ignoreCase = true)) "eapi.pcloud.com" else "api.pcloud.com"

    fun webdavDown(): Boolean = System.currentTimeMillis() < webdavDownUntil

    fun markWebdavDown() {
        webdavDownUntil = System.currentTimeMillis() + 10 * 60_000L
    }

    /** Whether a WebDAV answer is one the API should be asked about instead. */
    fun refusal(code: Int): Boolean = code == 404 || code == 403 || code == 401 || code == 405 || code in 500..599

    /**
     * A request with the email and password pCloud just refused: answered 401 here, without
     * reaching pCloud — each WebDAV request is a sign-in attempt to pCloud too, and the phone
     * playing through a library kept its address blocked. A changed password goes through.
     */
    fun blocked(request: Request): Response? {
        if (!isPcloudHost(request.url.host)) return null
        val credentials = credentials(request.header("Authorization")) ?: return null
        val now = System.currentTimeMillis()
        val hit = refusedUntil.entries.firstOrNull { (key, value) ->
            key.endsWith("|" + credentials.first + "|" + credentials.second.hashCode()) && now < value.first
        } ?: return null
        lastError = hit.value.second
        return synthetic(request, 401, "Unauthorized", "", "text/plain", null)
    }

    /** The bridged answer to [request], or null when the API can't give one either. */
    fun answer(chain: Interceptor.Chain, request: Request): Response? {
        if (!isPcloudHost(request.url.host)) return null
        val method = request.method.uppercase()
        if (method in MUTATION_METHODS) {
            invalidateFolder(pathOf(request))
            return null
        }
        if (method != "PROPFIND" && method != "GET" && method != "HEAD" && method != "PUBLINK") return null
        oauthToken?.takeIf { it.isNotBlank() }?.let { bearer ->
            lastError = null
            val api = oauthApi ?: apiHost(request.url.host)
            val path = pathOf(request)
            return runCatching {
                when (method) {
                    "PROPFIND" -> propfind(chain, request, api, "", path, bearer)
                    "PUBLINK" -> publink(chain, request, api, "", path, bearer)
                    else -> download(chain, request, api, "", path, bearer)
                }
            }.onFailure { lastError = it.message; if (it is java.io.IOException) throw it }.getOrNull()
        }
        val credentials = credentials(request.header("Authorization")) ?: return null
        lastError = null
        // The region's API host first, then the other (an account lives in one only).
        var api = preferredApi ?: apiHost(request.url.host)
        var auth = auth(chain, api, credentials)
        if (auth == null && lastError?.contains("(2321") == true) {
            val other = if (api.startsWith("e")) "api.pcloud.com" else "eapi.pcloud.com"
            auth(chain, other, credentials)?.let { api = other; auth = it; preferredApi = other }
        }
        val signed = auth ?: return null
        val path = pathOf(request)
        return runCatching {
            when (method) {
                "PROPFIND" -> propfind(chain, request, api, signed, path)
                "PUBLINK" -> publink(chain, request, api, signed, path)
                else -> download(chain, request, api, signed, path)
            }
        }.onFailure { lastError = it.message; if (it is java.io.IOException) throw it }.getOrNull()
    }

    /** Set by the app: keeps a session from [finishLogin] (stored encrypted, "auth:<token>"). */
    @Volatile var onToken: ((token: String, apiHost: String) -> Unit)? = null

    /** The challenge pCloud answered the last [startLogin] with: its token and API host. */
    @Volatile private var pendingTfa: Pair<String, String>? = null

    sealed interface Login {
        object Done : Login
        /** pCloud has sent a code (by email, or SMS/app for 2FA accounts): give it to [finishLogin]. */
        data class NeedsCode(val tfaType: Int?) : Login
    }

    private fun post(client: okhttp3.OkHttpClient, api: String, method: String, params: Map<String, String>): JsonObject? {
        val body = okhttp3.FormBody.Builder().apply { params.forEach { (k, v) -> add(k, v) } }.build()
        return runCatching {
            client.newCall(Request.Builder().url("https://$api/$method").post(body).build()).execute().use { r ->
                json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
            }
        }.getOrNull()
    }

    private fun deviceParams() = mapOf(
        "deviceid" to "bitchord-audio-android",
        "device" to "BitChord Audio",
        "os" to "4",
        // A year, renewed by use; revocable from pcloud.com → Settings → Devices.
        "authexpire" to (365 * 24 * 3600).toString(),
        "authinactiveexpire" to (90 * 24 * 3600).toString(),
    )

    private fun keep(api: String, result: JsonObject): Boolean {
        val t = result["auth"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return false
        val host = result["apiserver"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: api
        preferredApi = host
        refusedUntil.clear()
        pendingTfa = null
        oauthToken = "auth:$t"
        oauthApi = host
        onToken?.invoke("auth:$t", host)
        return true
    }

    /**
     * Signing in the way pCloud's own apps do since it stopped taking a bare
     * email and password from the API (April 2026): `login` with a device, and
     * when pCloud wants a code it sends one and answers with a token for it —
     * [finishLogin] trades token and code for a session. The session is kept
     * (encrypted, by the app), so this happens once.
     */
    fun startLogin(client: okhttp3.OkHttpClient, username: String, password: String): Result<Login> {
        var last = "pCloud sign-in failed"
        for (api in listOf(preferredApi ?: "eapi.pcloud.com", "eapi.pcloud.com", "api.pcloud.com").distinct()) {
            val result = post(client, api, "login", mapOf("getauth" to "1", "username" to username, "password" to password) + deviceParams())
                ?: continue
            val code = result["result"]?.jsonPrimitive?.intOrNull ?: -1
            if (code == 0 && keep(api, result)) return Result.success(Login.Done)
            val token = result["token"]?.jsonPrimitive?.content
            if (!token.isNullOrBlank()) {
                pendingTfa = token to (result["apiserver"]?.jsonPrimitive?.content ?: api)
                return Result.success(Login.NeedsCode(result["tfatype"]?.jsonPrimitive?.intOrNull))
            }
            last = "pCloud sign-in refused ($code: ${result["error"]?.jsonPrimitive?.content})"
            if (code == 2321) continue
            if (code != 2000 && code != 1022) break
        }
        lastError = last
        return Result.failure(IllegalStateException(last))
    }

    /** The code pCloud sent, for the challenge [startLogin] got (started again when there is none). */
    fun finishLogin(client: okhttp3.OkHttpClient, username: String, password: String, code: String): Result<Login> {
        val (token, api) = pendingTfa ?: run {
            val started = startLogin(client, username, password).getOrElse { return Result.failure(it) }
            if (started == Login.Done) return Result.success(Login.Done)
            pendingTfa ?: return Result.failure(IllegalStateException("pCloud sent no code"))
        }
        val result = post(client, api, "tfa_login", mapOf("getauth" to "1", "token" to token, "code" to code.trim(), "trustdevice" to "1") + deviceParams())
            ?: return Result.failure(IllegalStateException("pCloud didn't answer"))
        val c = result["result"]?.jsonPrimitive?.intOrNull ?: -1
        if (c == 0 && keep(api, result)) return Result.success(Login.Done)
        val why = "pCloud refused the code ($c: ${result["error"]?.jsonPrimitive?.content})"
        lastError = why
        return Result.failure(IllegalStateException(why))
    }

    // ---- sign-in ---------------------------------------------------------------------

    private fun credentials(header: String?): Pair<String, String>? {
        val h = header ?: return null
        if (!h.startsWith("Basic ", ignoreCase = true)) return null
        val raw = runCatching { String(Base64.getDecoder().decode(h.substring(6).trim()), Charsets.UTF_8) }.getOrNull() ?: return null
        val at = raw.indexOf(':')
        if (at <= 0) return null
        return raw.substring(0, at) to raw.substring(at + 1)
    }

    private fun auth(chain: Interceptor.Chain, api: String, credentials: Pair<String, String>): String? {
        val key = api + "|" + credentials.first + "|" + credentials.second.hashCode()
        token?.takeIf { tokenFor == key }?.let { return it }
        // A refused sign-in is not asked again with the same email and password for a
        // while: every file request used to try again, and pCloud then blocks the
        // phone's address for too many attempts (4000).
        refusedUntil[key]?.let { (until, why) ->
            if (System.currentTimeMillis() < until) {
                lastError = why
                return null
            }
        }
        val url = "https://$api/userinfo?getauth=1&username=" + enc(credentials.first) + "&password=" + enc(credentials.second)
        val result = call(chain, url) ?: return null
        val code = result["result"]?.jsonPrimitive?.intOrNull ?: -1
        if (code != 0) {
            lastError = "pCloud sign-in refused (${code}: ${result["error"]?.jsonPrimitive?.content})"
            if (code == 1022) lastError = "pCloud asks for the code it emails you (1022): write it in the code field and tap Test"
            refusedUntil[key] = (System.currentTimeMillis() + if (code == 4000) 60 * 60_000L else 15 * 60_000L) to lastError
            return null
        }
        val t = result["auth"]?.jsonPrimitive?.content ?: return null
        token = t
        tokenFor = key
        return t
    }

    private fun call(chain: Interceptor.Chain, url: String): JsonObject? {
        val response = chain.proceed(Request.Builder().url(url).header("Accept", "application/json").build())
        return response.use { r ->
            val text = r.body?.string() ?: return null
            // BitChord Audio: pCloud in trouble (a page that isn't its answer, an internal error)
            // is said as such. Taken for "no such file", the library lost songs and covers to it.
            val answer = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw java.io.IOException("pCloud answered HTTP ${r.code}")
            val code = answer["result"]?.jsonPrimitive?.intOrNull ?: 0
            if (code in 5000..5999) throw java.io.IOException("pCloud error $code: ${answer["error"]?.jsonPrimitive?.content}")
            answer
        }
    }

    /** A token that went stale: dropped, so the next request signs in again. */
    private fun checkToken(result: JsonObject) {
        val code = result["result"]?.jsonPrimitive?.intOrNull ?: return
        if (code == 1000 || code == 2000 || code == 2094 || code == 2095) token = null
    }

    // ---- paths -------------------------------------------------------------------------

    private fun pathOf(request: Request): String {
        val decoded = runCatching { URLDecoder.decode(request.url.encodedPath.replace("+", "%2B"), "UTF-8") }
            .getOrDefault(request.url.encodedPath)
        val trimmed = decoded.trimEnd('/')
        return if (trimmed.isEmpty()) "/" else trimmed
    }

    private fun authParam(auth: String, bearer: String?) = when {
        bearer == null -> "auth=$auth"
        bearer.startsWith("auth:") -> "auth=" + enc(bearer.removePrefix("auth:"))
        else -> "access_token=" + enc(bearer)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** The path as given, then in the other Unicode form (a Mac's "Música" vs the precomposed one). */
    private fun forms(path: String): List<String> =
        listOf(path, Normalizer.normalize(path, Normalizer.Form.NFC), Normalizer.normalize(path, Normalizer.Form.NFD)).distinct()

    /**
     * BitChord Audio: a public link to a file (pCloud's "share a link"), for sharing a song
     * that is nowhere else. Asked as a made-up PUBLINK request on the file's WebDAV address;
     * answered with the link as plain text. The same file gives the same link each time.
     */
    private fun publink(chain: Interceptor.Chain, request: Request, api: String, auth: String, path: String, bearer: String? = null): Response? {
        for (p in forms(path)) {
            val result = call(chain, "https://$api/getfilepublink?" + authParam(auth, bearer) + "&path=" + enc(p)) ?: continue
            checkToken(result)
            val code = result["result"]?.jsonPrimitive?.intOrNull ?: -1
            if (code != 0) { lastError = "pCloud link refused ($code: ${result["error"]?.jsonPrimitive?.content})"; continue }
            val link = result["link"]?.jsonPrimitive?.content ?: continue
            return synthetic(request, 200, "OK", link, "text/plain", null)
        }
        return synthetic(request, 404, "Not Found", lastError.orEmpty(), "text/plain", null)
    }

    // ---- PROPFIND ------------------------------------------------------------------------

    private class CachedList(val xml: String, val expiresAt: Long)

    private const val LIST_TTL_MS = 60_000L
    private const val MAX_LIST_CACHE = 200
    private val MUTATION_METHODS = setOf("PUT", "DELETE", "MKCOL", "MOVE", "COPY")
    private val folderLists = java.util.concurrent.ConcurrentHashMap<String, CachedList>()
    private val listLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun normPath(path: String): String =
        Normalizer.normalize(path.trimEnd('/'), Normalizer.Form.NFC).ifEmpty { "/" }

    private fun listKey(api: String, depth: String, path: String): String =
        "$api|$depth|" + normPath(path)

    /** BitChord Audio: drops cached listings for [path] and its parent folder after a mutation. */
    fun invalidateFolder(path: String) {
        val norm = normPath(path)
        val parent = norm.substringBeforeLast('/').ifEmpty { "/" }
        folderLists.keys.removeIf { k ->
            val p = k.substringAfterLast('|')
            p == norm || p == parent
        }
    }

    /** BitChord Audio: cached PROPFIND folder listings (for the memory census). */
    fun listingCacheSize(): Int = folderLists.size

    /** BitChord Audio: clears cached PROPFIND folder listings under memory pressure. */
    fun clearListingCache() {
        folderLists.clear()
    }

    private fun propfind(chain: Interceptor.Chain, request: Request, api: String, auth: String, path: String, bearer: String? = null): Response? {
        val depth = request.header("Depth") ?: "1"
        val base = request.url.newBuilder().encodedPath("/").build().toString().trimEnd('/')
        if (depth != "infinity") {
            val cacheKey = listKey(api, depth, path)
            val now = System.currentTimeMillis()
            folderLists[cacheKey]?.takeIf { now < it.expiresAt }?.let { cached ->
                return synthetic(request, 207, "Multi-Status", cached.xml, "application/xml; charset=utf-8", base)
            }
            val lock = listLocks.computeIfAbsent(cacheKey) { Any() }
            synchronized(lock) {
                val now2 = System.currentTimeMillis()
                folderLists[cacheKey]?.takeIf { now2 < it.expiresAt }?.let { cached ->
                    return synthetic(request, 207, "Multi-Status", cached.xml, "application/xml; charset=utf-8", base)
                }
                val xml = buildPropfindXml(chain, request, api, auth, path, depth, bearer) ?: return notFound(request)
                if (folderLists.size >= MAX_LIST_CACHE) {
                    val expired = folderLists.entries.filter { now2 >= it.value.expiresAt }.map { it.key }
                    if (expired.isNotEmpty()) expired.forEach(folderLists::remove) else folderLists.clear()
                }
                folderLists[cacheKey] = CachedList(xml, now2 + LIST_TTL_MS)
                return synthetic(request, 207, "Multi-Status", xml, "application/xml; charset=utf-8", base)
            }
        }
        val xml = buildPropfindXml(chain, request, api, auth, path, depth, bearer) ?: return notFound(request)
        return synthetic(request, 207, "Multi-Status", xml, "application/xml; charset=utf-8", base)
    }

    private fun buildPropfindXml(chain: Interceptor.Chain, request: Request, api: String, auth: String, path: String, depth: String, bearer: String?): String? {
        var listed: JsonObject? = null
        for (p in forms(path)) {
            val whole = if (depth == "infinity") "&recursive=1" else ""
            val result = call(chain, "https://$api/listfolder?" + authParam(auth, bearer) + whole + "&path=" + enc(p)) ?: continue
            checkToken(result)
            if (result["result"]?.jsonPrimitive?.intOrNull == 0) {
                listed = result["metadata"]?.jsonObject
                break
            }
            lastError = "pCloud listfolder $p: ${result["error"]?.jsonPrimitive?.content}"
        }
        val folder = listed ?: return null
        val selfHref = request.url.encodedPath.let { if (it.endsWith("/")) it else "$it/" }
        val xml = StringBuilder()
        xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:multistatus xmlns:D=\"DAV:\">\n")
        entry(xml, selfHref, folder)
        fun inside(at: String, of: JsonObject, inPath: String) {
            for (child in of["contents"] as? JsonArray ?: return) {
                val o = child.jsonObject
                val name = o["name"]?.jsonPrimitive?.content ?: continue
                val isFolder = o["isfolder"]?.jsonPrimitive?.booleanOrNull == true
                val href = at + enc(name) + if (isFolder) "/" else ""
                entry(xml, href, o)
                if (!isFolder) noteContents(api, "$inPath/$name", o["hash"]?.jsonPrimitive?.content)
                if (isFolder && depth == "infinity") inside(href, o, "$inPath/$name")
            }
        }
        if (depth != "0") inside(selfHref, folder, path.trimEnd('/'))
        xml.append("</D:multistatus>\n")
        com.music.bitchord.data.DebugLog.d("BitChord", "pCloud: $path listed through its API")
        return xml.toString()
    }

    private fun entry(xml: StringBuilder, href: String, o: JsonObject) {
        val name = o["name"]?.jsonPrimitive?.content.orEmpty()
        val isFolder = o["isfolder"]?.jsonPrimitive?.booleanOrNull == true
        xml.append("<D:response><D:href>").append(esc(href)).append("</D:href><D:propstat><D:prop>")
        xml.append("<D:displayname>").append(esc(name)).append("</D:displayname>")
        if (isFolder) {
            xml.append("<D:resourcetype><D:collection/></D:resourcetype>")
        } else {
            xml.append("<D:resourcetype/>")
            o["size"]?.jsonPrimitive?.longOrNull?.let { xml.append("<D:getcontentlength>").append(it).append("</D:getcontentlength>") }
            o["contenttype"]?.jsonPrimitive?.content?.let { xml.append("<D:getcontenttype>").append(esc(it)).append("</D:getcontenttype>") }
        }
        o["modified"]?.jsonPrimitive?.content?.let { xml.append("<D:getlastmodified>").append(esc(it)).append("</D:getlastmodified>") }
        o["created"]?.jsonPrimitive?.content?.let { xml.append("<D:creationdate>").append(esc(it)).append("</D:creationdate>") }
        xml.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>\n")
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    // ---- GET / HEAD -----------------------------------------------------------------------

    /** [hash]: which contents the link gives, as pCloud numbers them. */
    private class CachedLink(val url: String, val expiresAt: Long, val hash: String?)

    private fun linkKey(api: String, path: String) = api + "|" + Normalizer.normalize(path, Normalizer.Form.NFC)

    /**
     * BitChord Audio: a link gives the very file it was asked for, also once another has taken
     * its place, so one kept could bring the old contents under the new date. What the Mac
     * publishes is small and changes often: its links aren't kept.
     */
    private fun keepsLink(path: String) = "/.bitchord-library/" !in path

    /** A listing says what the file at [path] is now: a link to what it was is let go of. */
    private fun noteContents(api: String, path: String, hash: String?) {
        val key = linkKey(api, path)
        val kept = fileLinks[key] ?: return
        if (hash != null && kept.hash != null && kept.hash != hash) fileLinks.remove(key, kept)
    }

    private const val FILE_LINK_TTL_MS = 20 * 60_000L
    private const val MAX_FILE_LINKS = 500
    private val fileLinks = java.util.concurrent.ConcurrentHashMap<String, CachedLink>()

    private fun fetchDirect(chain: Interceptor.Chain, request: Request, directUrl: String): Response {
        val direct = Request.Builder().url(directUrl).method(request.method, null).apply {
            request.header("Range")?.let { header("Range", it) }
            request.header("If-Range")?.let { header("If-Range", it) }
        }.build()
        return chain.proceed(direct)
    }

    private fun download(chain: Interceptor.Chain, request: Request, api: String, auth: String, path: String, bearer: String? = null): Response? {
        val cacheKey = linkKey(api, path)
        val now = System.currentTimeMillis()
        fileLinks[cacheKey]?.takeIf { now < it.expiresAt }?.let { cached ->
            val real = runCatching { fetchDirect(chain, request, cached.url) }.getOrNull()
            if (real != null && real.code != 401 && real.code != 403 && real.code != 404 && real.code != 410) {
                return real.newBuilder().request(request).build()
            }
            real?.close()
            fileLinks.remove(cacheKey, cached)
        }
        for (p in forms(path)) {
            val result = call(chain, "https://$api/getfilelink?" + authParam(auth, bearer) + "&forcedownload=1&path=" + enc(p)) ?: continue
            checkToken(result)
            if (result["result"]?.jsonPrimitive?.intOrNull != 0) {
                lastError = "pCloud getfilelink $p: ${result["error"]?.jsonPrimitive?.content}"
                continue
            }
            val hosts = result["hosts"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content } ?: continue
            val filePath = result["path"]?.jsonPrimitive?.content ?: continue
            val host = hosts.firstOrNull() ?: continue
            val directUrl = "https://$host$filePath"
            if (fileLinks.size >= MAX_FILE_LINKS) fileLinks.clear()
            if (keepsLink(path)) fileLinks[cacheKey] = CachedLink(directUrl, System.currentTimeMillis() + FILE_LINK_TTL_MS, result["hash"]?.jsonPrimitive?.content)
            val real = fetchDirect(chain, request, directUrl)
            // Handed back as the answer to the original address, so caches and the player
            // keep keying it by the WebDAV URL they asked for.
            return real.newBuilder().request(request).build()
        }
        return notFound(request)
    }

    // ---- BitChord Audio: appending to a file ----------------------------------------------

    /**
     * Its own client with a single connection: pCloud's file descriptors live on the TCP
     * connection that opened them (docs.pcloud.com, «File Descriptors»), so open, write and
     * close must go down the same one.
     */
    private val appendClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(1, 30, java.util.concurrent.TimeUnit.SECONDS))
            .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 1; maxRequestsPerHost = 1 })
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }
    private val appendLock = Any()

    /**
     * BitChord Audio: [data] added at the end of the pCloud file at [fileUrl] (its WebDAV
     * address), created when missing — `file_open` with O_WRITE | O_CREAT | O_APPEND, then
     * `file_write` and `file_close`, all on one connection. Only the new bytes travel; nothing
     * already in the file is read or written again. Needs a pCloud session (the app's sign-in
     * token): without one, or on any error, it fails and the caller writes the file whole.
     */
    fun append(fileUrl: String, data: ByteArray): Result<Unit> = runCatching {
        val url = fileUrl.toHttpUrlOrNull() ?: error("not an address: $fileUrl")
        require(isPcloudHost(url.host)) { "not a pCloud address" }
        val bearer = oauthToken?.takeIf { it.isNotBlank() }
        val signed = if (bearer == null) token else null
        require(bearer != null || signed != null) { "no pCloud session" }
        val api = (if (bearer != null) oauthApi else null) ?: preferredApi ?: apiHost(url.host)
        val auth = authParam(signed.orEmpty(), bearer)
        val decoded = runCatching { URLDecoder.decode(url.encodedPath.replace("+", "%2B"), "UTF-8") }.getOrDefault(url.encodedPath)
        val path = Normalizer.normalize(decoded, Normalizer.Form.NFC)
        synchronized(appendLock) {
            fun send(method: String, params: String, body: ByteArray?): JsonObject {
                val builder = Request.Builder().url("https://$api/$method?$auth$params").header("Connection", "keep-alive")
                if (body != null) builder.put(body.toRequestBody(null, 0, body.size))
                return appendClient.newCall(builder.build()).execute().use { r ->
                    json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                }
            }
            fun ok(result: JsonObject, what: String) {
                checkToken(result)
                val code = result["result"]?.jsonPrimitive?.intOrNull ?: -1
                if (code != 0) error("pCloud $what refused ($code: ${result["error"]?.jsonPrimitive?.content})")
            }
            val opened = send("file_open", "&flags=0x0442&path=" + enc(path), null)
            ok(opened, "file_open")
            val fd = opened["fd"]?.jsonPrimitive?.longOrNull ?: error("pCloud gave no file descriptor")
            try {
                val written = send("file_write", "&fd=$fd", data)
                ok(written, "file_write")
                val bytes = written["bytes"]?.jsonPrimitive?.longOrNull
                if (bytes != null && bytes != data.size.toLong()) error("pCloud wrote $bytes of ${data.size} bytes")
            } finally {
                runCatching { send("file_close", "&fd=$fd", null) }
            }
        }
        invalidateFolder(path)
        Unit
    }.onFailure { lastError = it.message }

    // ---- BitChord Audio: what changed in pCloud ---------------------------------------------

    /** [diffId]: where the account's history is now; [music]: whether something a music listing shows changed. */
    data class Changes(val diffId: Long, val music: Boolean, val places: Places? = null)

    /**
     * BitChord Audio: where in the library it changed, as paths under it: [look] are the folders to
     * list again, [all] every folder there is now (one that isn't in it was moved or deleted) and
     * [sizes] the files put somewhere: the history says where a file went, not where it was.
     */
    data class Places(val look: Set<String>, val all: Set<String>, val sizes: Set<Long>)

    /**
     * BitChord Audio: whether music, covers, lyrics or folders changed in pCloud since [since]
     * (`diff`, the account's history), so a library that hasn't changed isn't walked folder by
     * folder every night (4,973 requests). [since] null: only where the history is now. Null
     * when pCloud can't say — then the library must be listed as always. With [library], the name of
     * its folder, only what changed inside it counts, and [Changes.places] says where; without
     * places, it changed and can't be told where.
     */
    fun changes(client: okhttp3.OkHttpClient, since: Long?, library: String? = null): Changes? = runCatching {
        val bearer = oauthToken?.takeIf { it.isNotBlank() } ?: return null
        val api = oauthApi ?: preferredApi ?: return null
        var at = since
        val events = ArrayList<JsonObject>()
        fun answer(now: Long): Changes {
            if (events.isEmpty() || library == null) return Changes(now, events.isNotEmpty())
            val tree = client.newCall(Request.Builder().url("https://$api/listfolder?" + authParam("", bearer) + "&recursive=1&nofiles=1&path=" + enc("/$library")).build())
                .execute().use { r -> json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }
            val top = (tree["metadata"] as? JsonObject)?.takeIf { tree["result"]?.jsonPrimitive?.intOrNull == 0 }
            return Changes(now, true, top?.let { placesIn(events, it) })
        }
        repeat(MAX_DIFF_PAGES) {
            val from = if (at == null) "&last=0" else "&diffid=$at&limit=$DIFF_PAGE"
            val request = Request.Builder().url("https://$api/diff?" + authParam("", bearer) + from).build()
            val o = client.newCall(request).execute().use { r -> json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }
            if (o["result"]?.jsonPrimitive?.intOrNull != 0) return null
            val now = o["diffid"]?.jsonPrimitive?.longOrNull ?: return null
            if (at == null) return Changes(now, false)
            val entries = (o["entries"] as? JsonArray).orEmpty()
            entries.forEach { e -> e.jsonObject.takeIf(::musicEvent)?.let { events += it } }
            if (library == null && events.isNotEmpty()) return Changes(now, true)
            if (entries.size < DIFF_PAGE || now == at) return answer(now)
            at = now
        }
        // Too much history to read: taken as changed.
        Changes(at ?: return null, true)
    }.getOrNull()

    /** Where [events] happened in the library whose folders are [top]; null when that can't be told. */
    internal fun placesIn(events: List<JsonObject>, top: JsonObject): Places? {
        val paths = HashMap<Long, String>()
        fun walk(folder: JsonObject, path: String) {
            folder["folderid"]?.jsonPrimitive?.longOrNull?.let { paths[it] = path }
            for (child in folder["contents"] as? JsonArray ?: return) {
                val o = child.jsonObject
                val name = Normalizer.normalize(o["name"]?.jsonPrimitive?.content ?: continue, Normalizer.Form.NFC)
                if (!name.startsWith(".")) walk(o, if (path.isEmpty()) name else "$path/$name")
            }
        }
        walk(top, "")
        val look = HashSet<String>()
        val sizes = HashSet<Long>()
        for (e in events) {
            val kind = e["event"]?.jsonPrimitive?.content.orEmpty()
            val about = e["metadata"] as? JsonObject ?: return null
            fun id(key: String) = about[key]?.jsonPrimitive?.longOrNull
            if (kind.endsWith("folder")) {
                // One deleted, or moved out, is no longer in [top].
                if (!kind.startsWith("delete")) paths[id("folderid") ?: return null]?.let { look += it }
                continue
            }
            if (!kind.startsWith("delete")) id("size")?.takeIf { it > 0 }?.let { sizes += it }
            paths[id("parentfolderid") ?: return null]?.let { look += it }
        }
        // The top itself is the whole library.
        if ("" in look) return null
        val apart = look.filterTo(HashSet()) { p -> generateSequence(p.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }.takeWhile { it.isNotEmpty() }.none { it in look } }
        return Places(apart, paths.values.filterTo(HashSet()) { it.isNotEmpty() }, sizes)
    }

    private const val DIFF_PAGE = 1000
    private const val MAX_DIFF_PAGES = 10

    /** Files the app itself or the Mac writes all day, which a music listing never shows. */
    private val NOT_LISTED = setOf("json", "jsonl", "log", "gz", "tmp", "ds_store", "md")

    /** Whether a `diff` event may change a music listing. When in doubt, yes. */
    internal fun musicEvent(event: JsonObject): Boolean {
        val kind = event["event"]?.jsonPrimitive?.content.orEmpty()
        if (kind == "reset") return true
        if (!kind.endsWith("file") && !kind.endsWith("folder")) return false
        val name = (event["metadata"] as? JsonObject)?.get("name")?.jsonPrimitive?.content ?: return true
        if (name.startsWith(".")) return false
        return kind.endsWith("folder") || name.substringAfterLast('.', "").lowercase() !in NOT_LISTED
    }

    // ---- BitChord Audio: copying inside pCloud ------------------------------------------------

    /** A file inside a folder: [path] under it, [hash] pCloud's number for its contents, [folder] the id of the folder it is in. */
    data class Held(val path: String, val size: Long, val hash: String, val modified: Long, val fileId: Long, val folder: Long)

    /** pCloud's "Directory does not exist." */
    private const val NO_FOLDER = 2005

    /** [method] of pCloud's API with the app's session; null without one, or with no answer. Copies can take minutes. */
    private fun ask(client: okhttp3.OkHttpClient, method: String, params: String): JsonObject? = runCatching {
        val bearer = oauthToken?.takeIf { it.isNotBlank() } ?: run { lastError = "no pCloud session"; return null }
        val api = oauthApi ?: preferredApi ?: run { lastError = "no pCloud session"; return null }
        val patient = client.newBuilder().readTimeout(10, java.util.concurrent.TimeUnit.MINUTES).build()
        patient.newCall(Request.Builder().url("https://$api/$method?" + authParam("", bearer) + params).build())
            .execute().use { r -> json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }
            .also { if (codeOf(it) != 0) lastError = "$method: ${codeOf(it)} ${it["error"]?.jsonPrimitive?.content}" }
    }.onFailure { lastError = "$method: ${it.message ?: it.javaClass.simpleName}" }.getOrNull()

    private fun codeOf(answer: JsonObject) = answer["result"]?.jsonPrimitive?.intOrNull ?: -1

    private fun idIn(answer: JsonObject?): Long? =
        (answer?.takeIf { codeOf(it) == 0 }?.get("metadata") as? JsonObject)?.get("folderid")?.jsonPrimitive?.longOrNull

    fun folderId(client: okhttp3.OkHttpClient, path: String): Long? = idIn(ask(client, "listfolder", "&nofiles=1&path=" + enc(path)))

    /** pCloud says that [path] isn't there (which no answer, or a refusal, doesn't). */
    fun absent(client: okhttp3.OkHttpClient, path: String): Boolean =
        ask(client, "listfolder", "&nofiles=1&path=" + enc(path))?.let { codeOf(it) == NO_FOLDER } == true

    /** The folder at [path], made when missing (its parent must be there). */
    fun makeFolder(client: okhttp3.OkHttpClient, path: String): Long? =
        idIn(ask(client, "createfolderifnotexists", "&path=" + enc(path)))?.also { invalidateFolder(path) }

    /** What is inside the folder [from], copied into the folder [to] by pCloud itself. */
    fun copyFolder(client: okhttp3.OkHttpClient, from: Long, to: Long): Boolean =
        (ask(client, "copyfolder", "&folderid=$from&tofolderid=$to&copycontentonly=1")?.let { codeOf(it) == 0 } == true)
            .also { if (it) folderLists.clear() }

    /** The file [id] copied into the folder [to] as [name], over the one there. */
    fun copyFile(client: okhttp3.OkHttpClient, id: Long, to: Long, name: String): Boolean =
        (ask(client, "copyfile", "&fileid=$id&tofolderid=$to&toname=" + enc(name))?.let { codeOf(it) == 0 } == true)
            .also { if (it) folderLists.clear() }

    /** [body] written as the file at [fileUrl] (its WebDAV address), over the one there; its folder must exist. */
    fun upload(client: okhttp3.OkHttpClient, fileUrl: String, body: okhttp3.RequestBody): Boolean = runCatching {
        val url = fileUrl.toHttpUrlOrNull()?.takeIf { isPcloudHost(it.host) } ?: return false
        val bearer = oauthToken?.takeIf { it.isNotBlank() } ?: return false
        val api = oauthApi ?: preferredApi ?: return false
        val path = Normalizer.normalize(URLDecoder.decode(url.encodedPath.replace("+", "%2B"), "UTF-8"), Normalizer.Form.NFC)
        val folder = path.substringBeforeLast('/').ifEmpty { "/" }
        val form = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("file", path.substringAfterLast('/'), body).build()
        val patient = client.newBuilder().readTimeout(2, java.util.concurrent.TimeUnit.MINUTES).build()
        val request = Request.Builder().url("https://$api/uploadfile?" + authParam("", bearer) + "&nopartial=1&path=" + enc(folder)).post(form).build()
        val answer = patient.newCall(request).execute().use { r -> json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject }
        if (codeOf(answer) != 0) error("${codeOf(answer)} ${answer["error"]?.jsonPrimitive?.content}")
        val size = (answer["metadata"] as? JsonArray)?.firstOrNull()?.jsonObject?.get("size")?.jsonPrimitive?.longOrNull
        if (size != body.contentLength()) error("$size of ${body.contentLength()} bytes arrived")
        invalidateFolder(path)
        true
    }.onFailure { lastError = "uploadfile: ${it.message}" }.getOrDefault(false)

    /** The SHA-1 of what pCloud holds at [fileUrl] (its WebDAV address), as pCloud works it out; null when it can't be told. */
    fun sha1(client: okhttp3.OkHttpClient, fileUrl: String): String? {
        val url = fileUrl.toHttpUrlOrNull()?.takeIf { isPcloudHost(it.host) } ?: return null
        val path = Normalizer.normalize(URLDecoder.decode(url.encodedPath.replace("+", "%2B"), "UTF-8"), Normalizer.Form.NFC)
        return ask(client, "checksumfile", "&path=" + enc(path))?.takeIf { codeOf(it) == 0 }?.get("sha1")?.jsonPrimitive?.content?.lowercase()
    }

    /** Every file under [path], hidden ones too; null when it can't be told. */
    fun contents(client: okhttp3.OkHttpClient, path: String): List<Held>? =
        ask(client, "listfolder", "&recursive=1&timeformat=timestamp&path=" + enc(path))
            ?.takeIf { codeOf(it) == 0 }?.let { it["metadata"] as? JsonObject }?.let(::heldIn)

    fun heldIn(top: JsonObject): List<Held>? {
        val out = ArrayList<Held>()
        fun walk(folder: JsonObject, at: String): Boolean {
            val id = folder["folderid"]?.jsonPrimitive?.longOrNull ?: return false
            // A folder whose contents didn't come isn't an empty one.
            for (child in folder["contents"] as? JsonArray ?: return false) {
                val o = child.jsonObject
                val name = o["name"]?.jsonPrimitive?.content ?: return false
                if (o["isfolder"]?.jsonPrimitive?.booleanOrNull == true) {
                    if (!walk(o, "$at$name/")) return false
                    continue
                }
                out += Held(
                    at + name,
                    o["size"]?.jsonPrimitive?.longOrNull ?: return false,
                    o["hash"]?.jsonPrimitive?.content ?: return false,
                    (o["modified"]?.jsonPrimitive?.longOrNull ?: 0L) * 1000,
                    o["fileid"]?.jsonPrimitive?.longOrNull ?: return false,
                    id,
                )
            }
            return true
        }
        return if (walk(top, "")) out else null
    }

    private fun notFound(request: Request): Response =
        synthetic(request, 404, "Not Found", "", "text/plain", null)

    private fun synthetic(request: Request, code: Int, message: String, body: String, type: String, @Suppress("UNUSED_PARAMETER") base: String?): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(message)
            .body(body.toResponseBody(type.toMediaType()))
            .build()
}
