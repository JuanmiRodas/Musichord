package com.music.bitchord.data.library

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.webdav.WebDavClient
import com.music.bitchord.data.webdav.WebDavConfig
import java.text.Normalizer

/**
 * BitChord Audio: the Mac's library folder at the top of pCloud — whichever folder there holds
 * `.bitchord-library`. Found by looking (once a week) and remembered, so the code fixes no
 * folder name; [DEFAULT] until it has been found.
 */
object LibraryRoot {
    private const val TAG = "LibraryRoot"
    private const val DEFAULT = "Biblioteca"
    private const val PREFS = "bitchord_library_root"
    private const val KEY_NAME = "name"
    private const val KEY_CHECKED = "checked_at"
    private const val EVERY_MS = 7 * 24 * 60 * 60_000L

    private var prefs: SharedPreferences? = null

    /** The folder's name, as pCloud has it (NFC). */
    @Volatile var name: String = DEFAULT
        private set

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs?.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }?.let { name = it }
    }

    /**
     * Whether [url] (a file or folder, or its "webdav:" id) is on pCloud and not in the library:
     * no song is taken from there.
     */
    fun outside(url: String): Boolean = outside(url, name)

    internal fun outside(url: String, library: String): Boolean {
        val u = url.removePrefix("webdav:")
        val host = u.substringAfter("://", "").substringBefore('/').lowercase()
        if (host !in com.music.bitchord.data.webdav.PcloudPreset.hosts) return false
        val first = u.substringAfter("://").substringAfter('/', "").trimStart('/').substringBefore('/')
        val folder = runCatching { java.net.URLDecoder.decode(first.replace("+", "%2B"), "UTF-8") }.getOrDefault(first)
        return !Normalizer.normalize(folder, Normalizer.Form.NFC).equals(Normalizer.normalize(library, Normalizer.Form.NFC), ignoreCase = true)
    }

    /** The library's address on the server of [url]. */
    fun urlOn(url: String): String =
        com.music.bitchord.data.webdav.PcloudPreset.urlFor(url.substringAfter("://").substringBefore('/').lowercase(), name)

    /** [n] (a folder name at the top of pCloud) is the library's. */
    fun isRoot(n: String): Boolean = n.equals(name, ignoreCase = true)

    /** The part after the library's folder in [path] ("…/<library>/Pokémon/x.m4a" → "Pokémon/x.m4a"), or null. */
    fun relative(path: String): String? {
        val mark = "/$name/"
        val i = path.indexOf(mark, ignoreCase = true)
        return if (i < 0) null else path.substring(i + mark.length)
    }

    /** Looks for the folder holding `.bitchord-library` at the top of pCloud, at most once a week. */
    suspend fun refresh(force: Boolean = false) {
        val p = prefs ?: return
        if (!force && System.currentTimeMillis() - p.getLong(KEY_CHECKED, 0L) < EVERY_MS) return
        val base = AppSettings.webdavUrl.value
        if (!WebDavConfig.isConfigured(base)) return
        val top = runCatching { java.net.URI(WebDavConfig.normalizeUrl(base)).let { "${it.scheme}://${it.host}/" } }.getOrNull() ?: return
        val user = AppSettings.webdavUsername.value
        val pass = AppSettings.webdavPassword.value
        val folders = WebDavClient.listFolders(top, user, pass).getOrNull() ?: return
        // The remembered one first: usually the only request.
        val names = folders.map { Normalizer.normalize(it.displayName, Normalizer.Form.NFC) }
            .filter { it.isNotBlank() && !it.startsWith(".") }
            .sortedByDescending { it.equals(name, true) }
            .take(40)
        for (n in names) {
            val url = top + android.net.Uri.encode(n) + "/.bitchord-library/"
            if (WebDavClient.exists(url, user, pass).getOrNull() == true) {
                if (n != name) TrackLog.d(TAG, "library folder: $n (was $name)")
                name = n
                p.edit().putString(KEY_NAME, n).putLong(KEY_CHECKED, System.currentTimeMillis()).apply()
                return
            }
        }
        TrackLog.w(TAG, "library folder: none of the ${names.size} folders at the top of pCloud holds .bitchord-library; keeping $name")
        p.edit().putLong(KEY_CHECKED, System.currentTimeMillis()).apply()
    }
}
