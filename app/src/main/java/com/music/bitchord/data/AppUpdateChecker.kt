package com.music.bitchord.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.music.bitchord.BuildConfig
import com.music.bitchord.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.io.File

/**
 * BitChord ships as a sideloaded APK off GitHub Releases rather than through
 * a store, so there's nothing to push an update notice on its own — this
 * polls the repo's "latest release" once per launch and compares its tag
 * against the running build.
 *
 * The update itself is also handled here: the release's `.apk` asset is
 * downloaded into the app's cache and handed to the system package installer,
 * so the whole round trip stays inside the app instead of bouncing out to a
 * browser.
 */
object AppUpdateChecker {

    data class UpdateInfo(
        val version: String,
        val releaseUrl: String,
        val apkUrl: String?,
        /** The release's own Markdown body, shown as this update's "what's new". */
        val notes: String?,
        /** BitChord Audio: a patch from the version installed now, when the release has one. */
        val patchUrl: String? = null,
        /** The full APK's SHA-256, which a patched APK has to match before it is installed. */
        val sha256Url: String? = null,
    )

    private const val CACHE_SUBDIR = "updates"

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/JuanmiRodas/Musichord/releases/latest"

    private val json = Json { ignoreUnknownKeys = true }

    private val _available = MutableStateFlow<UpdateInfo?>(null)
    val available = _available.asStateFlow()

    /** Where this update's APK download currently stands, for the dialog's progress row. */
    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val fraction: Float) : DownloadState
        data class Ready(val file: File) : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    private val _download = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val download = _download.asStateFlow()

    /** Set from the UI thread when the user cancels; polled between network reads. */
    @Volatile
    private var downloadCancelled = false

    @Volatile
    private var lastCheckAt = 0L

    /**
     * BitChord Audio: [check] again when the app comes back to the front and
     * the last check is older than [RECHECK_MS]. Playing music keeps the app
     * alive for hours, so checking only at process start missed every build
     * published in the meantime.
     */
    suspend fun checkIfStale() {
        if (System.currentTimeMillis() - lastCheckAt < RECHECK_MS) return
        check()
    }

    /** BitChord Audio: one check at a time — the app's start and its screen asked at once. */
    private val checking = java.util.concurrent.atomic.AtomicBoolean(false)

    private const val RECHECK_MS = 20L * 60 * 1000

    suspend fun check() = withContext(Dispatchers.IO) {
        if (!checking.compareAndSet(false, true)) return@withContext
        lastCheckAt = System.currentTimeMillis()
        try { runCatching {
            // BitChord Audio: GitHub's API allows 60 calls an hour per address without an
            // account, shared by every device behind the same router. When it says no, the
            // release is read from github.com's own pages, which that limit doesn't touch.
            val release = fromApi() ?: fromWebPage() ?: return@runCatching
            val latest = release.tag.removePrefix("v")
            val apkUrl = apkAssetUrl(release.assets)
            TrackLog.d(
                "BitChord",
                "update check (${release.source}): latest $latest, this ${BuildConfig.VERSION_NAME} (${BuildConfig.UPDATE_APK_PREFIX}) · apk ${apkUrl?.substringAfterLast('/') ?: "none"}",
            )
            if (isNewer(latest, BuildConfig.VERSION_NAME)) {
                val apkName = apkUrl?.substringAfterLast('/')
                val patchUrl = apkName?.let { name ->
                    release.assets["${name.removeSuffix(".apk")}-from-v${BuildConfig.VERSION_NAME}.bspatch"]
                }
                val shaUrl = apkName?.let { release.assets["$it.sha256"] }
                // BitChord Audio: a file downloaded for an older version isn't this one's.
                val ready = _download.value as? DownloadState.Ready
                if (ready != null && ready.file.name != apkFileName(latest)) _download.value = DownloadState.Idle
                _available.value = UpdateInfo(latest, release.pageUrl, apkUrl, release.notes, patchUrl, shaUrl)
            }
        }.onFailure { TrackLog.w("BitChord", "update check failed: ${it.message}") } } finally { checking.set(false) }
        Unit
    }

    /** BitChord Audio: a release as read from the API or from its web page: its files by name. */
    private class Release(val tag: String, val pageUrl: String, val notes: String?, val assets: Map<String, String>, val source: String)

    private fun fromApi(): Release? = runCatching {
        val request = Request.Builder().url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "BitChordAudio-updater")
            .build()
        val body = Http.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                TrackLog.w("BitChord", "update check: GitHub API answered HTTP ${response.code} — reading the releases page instead")
                null
            } else response.body?.string()
        } ?: return@runCatching null
        val release = json.parseToJsonElement(body) as? JsonObject ?: return@runCatching null
        val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
        val url = release["html_url"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
        Release(tag, url, release["body"]?.jsonPrimitive?.contentOrNull, assetUrls(release), "api")
    }.getOrNull()

    /**
     * BitChord Audio: the latest release from github.com itself: `releases/latest` redirects to
     * its tag, and `releases/expanded_assets/<tag>` lists its files (only those fully uploaded).
     */
    private fun fromWebPage(): Release? = runCatching {
        val latest = Request.Builder().url(LATEST_RELEASE_PAGE).header("User-Agent", "BitChordAudio-updater").build()
        val pageUrl = Http.client.newCall(latest).execute().use { response ->
            if (!response.isSuccessful) null else response.request.url.toString()
        } ?: return@runCatching null
        val tag = pageUrl.substringAfter("/releases/tag/", "").substringBefore('?').takeIf { it.isNotBlank() }
            ?: return@runCatching null
        val list = Request.Builder().url("$REPO_PAGE/releases/expanded_assets/$tag").header("User-Agent", "BitChordAudio-updater").build()
        val html = Http.client.newCall(list).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()
        } ?: return@runCatching null
        val assets = ASSET_HREF.findAll(html).associate { m ->
            val name = java.net.URLDecoder.decode(m.groupValues[2], "UTF-8")
            name to "https://github.com" + m.value.removePrefix("href=\"").removeSuffix("\"")
        }
        if (assets.isEmpty()) null else Release(tag, pageUrl, null, assets, "web page")
    }.getOrNull()

    private const val REPO_PAGE = "https://github.com/JuanmiRodas/Musichord"
    private const val LATEST_RELEASE_PAGE = "$REPO_PAGE/releases/latest"
    private val ASSET_HREF = Regex("""href="/JuanmiRodas/Musichord/releases/download/([^/"]+)/([^"]+)"""")

    /**
     * Wipes any APK left over from a previous run. Called once at cold start
     * so a downloaded update is only ever "Install Now" for the session that
     * downloaded it — the next launch starts clean rather than trying to work
     * out whether a leftover file is still good.
     *
     * BitChord Audio: once per process, whoever asks. The caller is the screen's
     * view model, which is made again each time the app is closed and reopened
     * while music keeps the process alive; wiping then took away an APK this
     * object still offered as [DownloadState.Ready], and the system installer
     * answered that there was a problem with the package.
     */
    suspend fun clearCache(context: Context) = withContext(Dispatchers.IO) {
        if (!cacheCleared.compareAndSet(false, true)) return@withContext
        File(context.cacheDir, CACHE_SUBDIR).listFiles()?.forEach { it.delete() }
        Unit
    }

    private val cacheCleared = java.util.concurrent.atomic.AtomicBoolean(false)

    /** BitChord Audio: one download at a time; two would write over each other's file. */
    private val downloading = kotlinx.coroutines.sync.Mutex()

    /**
     * One release carries the phone app and the TV app, each as a universal
     * APK plus per-ABI splits:
     *
     *     BitChord-v1.8.apk     BitChord-v1.8_arm64-v8a.apk     ...
     *     BitChordTV-v1.8.apk   BitChordTV-v1.8_arm64-v8a.apk   ...
     *
     * so this app's APKs are the ones named with its own
     * [BuildConfig.UPDATE_APK_PREFIX] — "BitChord-" never matches a TV file,
     * since the prefix ends at the hyphen. The universal build (no `_ABI`
     * suffix) is taken first, as it installs anywhere; failing that, the split
     * for this device's ABI. A release with neither leaves
     * [UpdateInfo.apkUrl] null and the UI falls back to opening the releases
     * page.
     */
    private fun assetUrls(release: JsonObject): Map<String, String> = runCatching {
        release["assets"]?.jsonArray.orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { asset ->
            val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (asset["state"]?.jsonPrimitive?.contentOrNull != "uploaded") return@mapNotNull null
            name to url
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun apkAssetUrl(assets: Map<String, String>): String? = runCatching {
        val apks = assets.mapNotNull { (name, url) ->
            val ours = name.startsWith(BuildConfig.UPDATE_APK_PREFIX, ignoreCase = true) &&
                name.endsWith(".apk", ignoreCase = true)
            if (ours) name.removeSuffix(".apk").removeSuffix(".APK") to url else null
        }
        apks.firstOrNull { (name, _) -> '_' !in name }?.second
            ?: Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
                apks.firstOrNull { (name, _) -> name.endsWith("_$abi") }?.second
            }
    }.getOrNull()

    /**
     * Streams the current update's APK into the app cache, reporting progress
     * through [download]. A finished file survives a cancelled dialog: until
     * the state is reset, "Install Now" comes straight back without a second
     * download.
     */
    suspend fun downloadApk(context: Context): Unit = withContext(Dispatchers.IO) {
        downloading.withLock {
            val info = _available.value ?: return@withLock
            val url = info.apkUrl ?: return@withLock
            // A second tap that waited for the first: its file is already here.
            val ready = (_download.value as? DownloadState.Ready)?.file
            if (ready != null && ready.name == apkFileName(info.version) && ready.length() > 0) return@withLock
            downloadCancelled = false
            _download.value = DownloadState.Downloading(0f)

            // BitChord Audio: a patch from the installed APK first — a few MB
            // instead of the whole app. Anything off (no patch, a different
            // installed build, a hash that doesn't match) falls back to the full APK.
            if (info.patchUrl != null && info.sha256Url != null) {
                val patched = runCatching { downloadByPatch(context, info) }
                    .onFailure { TrackLog.w("BitChord", "update ${info.version}: patch failed: ${it.message}") }
                    .getOrNull()
                if (downloadCancelled) {
                    _download.value = DownloadState.Idle
                    return@withLock
                }
                if (patched != null) {
                    TrackLog.d("BitChord", "update ${info.version}: ready from a patch, ${patched.length()} bytes, hash ok")
                    _download.value = DownloadState.Ready(patched)
                    return@withLock
                }
                _download.value = DownloadState.Downloading(0f)
            }

            runCatching {
                val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
                // Drop anything left over from an earlier attempt.
                dir.listFiles()?.forEach { it.delete() }
                val expected = info.sha256Url?.let { fetchHash(it, dir) }
                val target = File(dir, apkFileName(info.version))
                fetchTo(url, target) { _download.value = DownloadState.Downloading(it) }
                // BitChord Audio: the full APK has to match its hash too before it is offered.
                if (expected != null && sha256(target) != expected) {
                    target.delete()
                    error("The downloaded file is damaged")
                }
                TrackLog.d("BitChord", "update ${info.version}: ready from the full APK, ${target.length()} bytes")
                target
            }.onSuccess { target ->
                _download.value = if (downloadCancelled) DownloadState.Idle else DownloadState.Ready(target)
            }.onFailure { error ->
                if (!downloadCancelled) TrackLog.w("BitChord", "update ${info.version}: download failed: ${error.message}")
                _download.value = if (downloadCancelled) {
                    DownloadState.Idle
                } else {
                    DownloadState.Failed(error.message ?: "Download failed")
                }
            }
        }
    }

    private fun apkFileName(version: String) = "bitchord-$version.apk"

    /** The SHA-256 the release publishes for its APK. */
    private fun fetchHash(url: String, dir: File): String {
        val f = File(dir, "expected.sha256")
        fetchTo(url, f) {}
        return f.readText().trim().substringBefore(' ').lowercase()
    }

    private fun fetchTo(url: String, target: File, progress: (Float) -> Unit) {
        val request = Request.Builder().url(url).build()
        Http.client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Download failed: HTTP ${response.code}" }
            val body = response.body ?: error("Empty download body")
            val total = body.contentLength().takeIf { it > 0 }
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var readTotal = 0L
                    while (true) {
                        if (downloadCancelled) error("cancelled")
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        readTotal += read
                        total?.let { progress((readTotal.toFloat() / it).coerceIn(0f, 1f)) }
                    }
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** The update rebuilt from the installed APK and a patch, or null when that can't be done exactly. */
    private fun downloadByPatch(context: Context, info: UpdateInfo): File? {
        val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val expected = fetchHash(info.sha256Url ?: return null, dir)
        val patch = File(dir, "update.bspatch")
        fetchTo(info.patchUrl ?: return null, patch) { _download.value = DownloadState.Downloading(it * 0.8f) }
        val installed = File(context.applicationInfo.sourceDir)
        val target = File(dir, apkFileName(info.version))
        BsPatch.apply(installed, patch, target)
        patch.delete()
        _download.value = DownloadState.Downloading(0.95f)
        if (sha256(target) != expected) {
            target.delete()
            TrackLog.w("BitChord", "update ${info.version}: the patched APK does not match its hash")
            return null
        }
        return target
    }

    /** Stops an in-flight download; the next read loop sees this and bails. */
    fun cancelDownload() {
        downloadCancelled = true
    }

    /** Back to square one after a failure, so the dialog offers Download again. */
    fun resetDownload() {
        _download.value = DownloadState.Idle
    }

    /**
     * Hands a downloaded APK to the system installer.
     *
     * Sideloaded apps need the user's blessing per app ("install unknown apps");
     * without it the installer intent silently does nothing on most ROMs, so
     * the user is sent to that one switch first and taps Install again after.
     * Some TV builds have no such settings screen; there the installer is
     * launched anyway and shows its own "not allowed" prompt with a way in.
     *
     * BitChord Audio: a file that is gone (Android empties the cache when space
     * runs low) or can't be read as an APK is never handed over: the dialog
     * offers to download it again instead.
     */
    fun installApk(context: Context, file: File) {
        val found = runCatching { context.packageManager.getPackageArchiveInfo(file.path, 0) }.getOrNull()
        if (found == null || found.packageName != context.packageName) {
            TrackLog.w("BitChord", "update: ${file.name} can't be installed (exists ${file.exists()}, ${file.length()} bytes)")
            _download.value = DownloadState.Failed(context.getString(R.string.update_file_missing))
            return
        }
        TrackLog.d("BitChord", "update: installing ${found.versionName}, ${file.length()} bytes")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val opened = runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (opened) return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        context.startActivity(
            Intent(Intent.ACTION_INSTALL_PACKAGE)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                .addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK,
                ),
        )
    }

    /** A version split into its numeric dotted parts and whether it carries a "-suffix" (e.g. "-beta2"). */
    private data class ParsedVersion(val parts: List<Int>, val isPreRelease: Boolean)

    private fun parseVersion(raw: String): ParsedVersion {
        val dash = raw.indexOf('-')
        val base = if (dash >= 0) raw.substring(0, dash) else raw
        return ParsedVersion(base.split(".").map { it.toIntOrNull() ?: 0 }, dash >= 0)
    }

    /**
     * Numeric, dot-separated comparison — "1.10" outranks "1.9" — with one
     * extra rule: a "-betaN" build (see the debug build type's
     * `versionNameSuffix` in app/build.gradle.kts) is treated as older than a
     * plain release of the same numbers, since the beta by definition predates
     * the tag it was testing toward. Without this, a beta and the release it
     * matches compare equal and testers never get nudged onto the real build.
     */
    private fun isNewer(latest: String, current: String): Boolean {
        val l = parseVersion(latest)
        val c = parseVersion(current)
        for (i in 0 until maxOf(l.parts.size, c.parts.size)) {
            val a = l.parts.getOrElse(i) { 0 }
            val b = c.parts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return c.isPreRelease && !l.isPreRelease
    }
}
