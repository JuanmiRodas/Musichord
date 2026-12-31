package com.music.bitchord.data.webdav

import android.content.Context
import com.music.bitchord.data.Http
import com.music.bitchord.data.JobCost
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.library.LibraryRoot
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * BitChord Audio: where in pCloud the app keeps its own things — lyrics, logs, settings, details
 * edited by hand and the weekly backup. The one place that knows the address: everything else asks
 * [base].
 *
 * It was `Music/.bitchord-audio`; it is `<library>/.bitchord-library/app`. The change is made by
 * the app itself ([move]): pCloud copies the folder (nothing goes through the phone), both are
 * listed, and only when every file is in the new one with the same contents does the app start
 * using it. The old folder is never written to again, nor deleted.
 *
 * Until then, or on a server that isn't pCloud or has no library, it is the old one.
 */
object CloudFolder {
    private const val TAG = "CloudFolder"
    private const val OLD = ".bitchord-audio/"
    private const val NEW = ".bitchord-library/app/"
    /** In the new folder once the copy is whole: another phone, or a new install, goes straight to it. */
    private const val MARK = "moved.json"
    private const val PREFS = "bitchord_cloud_folder"
    private const val KEY_MOVED = "moved"
    private const val KEY_SWEPT = "swept"
    private const val ROUNDS = 6
    private const val AGAIN_MS = 6 * 60 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + JobCost("CloudFolder"))
    private var prefs: android.content.SharedPreferences? = null
    @Volatile private var moved = false
    private val known = CompletableDeferred<Unit>()

    private val user get() = AppSettings.webdavUsername.value
    private val pass get() = AppSettings.webdavPassword.value
    private fun wifi() = AppSettings.meteredConnection.value == false

    fun init(context: Context) {
        if (prefs != null) return
        LibraryRoot.init(context)
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        moved = prefs?.getBoolean(KEY_MOVED, false) == true
        if (moved) known.complete(Unit)
        scope.launch { settle() }
    }

    /** The folder's address, ending in "/"; null without a WebDAV server set up. */
    fun base(): String? {
        val root = AppSettings.webdavUrl.value
        if (!WebDavConfig.isConfigured(root)) return null
        val url = WebDavConfig.normalizeUrl(root).trimEnd('/') + "/"
        return if (moved && onPcloud(url)) LibraryRoot.urlOn(url).trimEnd('/') + "/" + NEW else url + OLD
    }

    /** Waits (not for long) until it is known which of the two it is: before reading what a new install lacks. */
    suspend fun ready() {
        if (!WebDavConfig.isConfigured(AppSettings.webdavUrl.value)) return
        withTimeoutOrNull(30_000) { known.await() }
    }

    private fun onPcloud(url: String) = PcloudApiBridge.isPcloudHost(url.substringAfter("://").substringBefore('/'))

    private suspend fun settle() {
        AppSettings.webdavUrl.first { WebDavConfig.isConfigured(it) }
        val root = WebDavConfig.normalizeUrl(AppSettings.webdavUrl.value).trimEnd('/') + "/"
        if (!onPcloud(root)) { known.complete(Unit); return }
        if (!moved) {
            val there = LibraryRoot.urlOn(root).trimEnd('/') + "/" + NEW + MARK
            if (WebDavClient.exists(there, user, pass).getOrNull() == true) {
                prefs?.edit()?.putBoolean(KEY_SWEPT, true)?.apply()
                use("found there")
            }
            known.complete(Unit)
        }
        delay(2 * 60_000L)
        while (!moved) {
            if (wifi()) runCatching { move(root) }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                TrackLog.w(TAG, "app folder: not moved: ${it.message}")
            }
            if (!moved) delay(AGAIN_MS)
        }
        if (prefs?.getBoolean(KEY_SWEPT, false) != true) {
            // What was being written in the old one at the moment of the change.
            delay(2 * 60_000L)
            runCatching { sweep(root) }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                TrackLog.w(TAG, "app folder: the last files not looked at: ${it.message}")
            }
        }
    }

    private fun use(why: String) {
        prefs?.edit()?.putBoolean(KEY_MOVED, true)?.apply()
        moved = true
        TrackLog.d(TAG, "app folder: now ${LibraryRoot.name}/$NEW ($why)")
    }

    private fun oldPath(root: String): String =
        java.net.URI(root).path.trimEnd('/') + "/" + OLD.trimEnd('/')

    private fun newPath() = "/" + LibraryRoot.name + "/" + NEW.trimEnd('/')

    private fun contents(path: String): List<FolderCopy.Item>? =
        PcloudApiBridge.contents(Http.client, path)?.map { FolderCopy.Item(it.path, it.size, it.hash, it.modified, it.fileId, it.folder) }

    private suspend fun move(root: String) {
        LibraryRoot.refresh()
        // Only into a library that is there: it isn't made for this.
        if (PcloudApiBridge.folderId(Http.client, "/${LibraryRoot.name}/.bitchord-library") == null) return
        val from = oldPath(root)
        val to = newPath()
        val began = System.currentTimeMillis()
        val target = PcloudApiBridge.makeFolder(Http.client, to) ?: error("$to can't be made: ${PcloudApiBridge.lastError}")
        val source = PcloudApiBridge.folderId(Http.client, from)
        if (source != null && contents(to)?.isEmpty() == true) {
            TrackLog.d(TAG, "app folder: pCloud is copying $from to $to")
            // Whether it says yes or not, what counts is what is there afterwards.
            if (!PcloudApiBridge.copyFolder(Http.client, source, target)) TrackLog.w(TAG, "app folder: the whole copy wasn't made (${PcloudApiBridge.lastError}); file by file")
        }
        for (round in 1..ROUNDS) {
            if (source == null) break
            val old = contents(from) ?: error("$from can't be listed: ${PcloudApiBridge.lastError}")
            val new = contents(to) ?: error("$to can't be listed: ${PcloudApiBridge.lastError}")
            val missing = FolderCopy.missing(old, new)
            TrackLog.d(TAG, "app folder: ${old.size} files (${old.sumOf { it.size } / (1024 * 1024)} MB) in the old one, ${missing.size} not in the new one yet")
            if (missing.isEmpty()) {
                mark(old.size)
                use("${old.size} files checked in ${(System.currentTimeMillis() - began) / 1000} s")
                return
            }
            if (round == ROUNDS) error("${missing.size} files still differ, as ${missing.first().path}")
            copy(missing, to)
        }
        if (source == null) {
            // Asked twice: an answer that failed isn't a folder that isn't there.
            if (contents(from) != null || !PcloudApiBridge.absent(Http.client, from)) return
            mark(0)
            use("there was no old one")
        }
    }

    private suspend fun mark(files: Int) {
        val bytes = org.json.JSONObject().put("at", System.currentTimeMillis()).put("files", files).toString().toByteArray()
        val url = LibraryRoot.urlOn(AppSettings.webdavUrl.value).trimEnd('/') + "/" + NEW + MARK
        WebDavClient.putFile(url, bytes.inputStream(), bytes.size.toLong(), "application/json", user, pass, overwrite = true).getOrThrow()
    }

    private suspend fun copy(items: List<FolderCopy.Item>, to: String) {
        val ids = HashMap<String, Long>()
        ids[""] = PcloudApiBridge.makeFolder(Http.client, to) ?: error("$to isn't there")
        for (f in FolderCopy.folders(items)) ids[f] = PcloudApiBridge.makeFolder(Http.client, "$to/$f") ?: error("$to/$f can't be made")
        for (i in items) {
            val into = ids[i.path.substringBeforeLast('/', "")] ?: continue
            if (!PcloudApiBridge.copyFile(Http.client, i.fileId, into, i.path.substringAfterLast('/'))) {
                TrackLog.w(TAG, "app folder: ${i.path} not copied: ${PcloudApiBridge.lastError}")
            }
            delay(50)
        }
    }

    private suspend fun sweep(root: String) {
        val old = contents(oldPath(root))
        val new = contents(newPath())
        if (new == null || (old == null && !PcloudApiBridge.absent(Http.client, oldPath(root)))) return
        val late = FolderCopy.late(old.orEmpty(), new)
        if (late.isNotEmpty()) copy(late, newPath())
        prefs?.edit()?.putBoolean(KEY_SWEPT, true)?.apply()
        TrackLog.d(TAG, "app folder: ${late.size} files written during the change taken too; the old folder is no longer used")
    }
}
