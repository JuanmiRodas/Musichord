package com.music.bitchord.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.settings.AppSettings
import androidx.annotation.RequiresApi
import com.music.bitchord.data.model.Song
import java.io.File
import java.io.OutputStream
import java.util.Locale

/**
 * Where a downloaded track goes, and how it gets there.
 *
 * The destination is the device's own Music folder, in a `BitChord`
 * subfolder — somewhere the file manager lists, other players can open, and a
 * user can back up or delete without going through this app. That choice is
 * what makes this class necessary at all: an app-private directory would be
 * four lines of [File], but a shared one crosses the scoped-storage line and
 * the two sides of that line have nothing in common.
 *
 * It goes through the audio collection rather than Downloads because that is
 * where audio belongs and where every other player on the device looks. What
 * first ruled Downloads out was narrower and is worth keeping on the record:
 * the files were `.webm` then — a container extension Android's own mime table
 * ties to video regardless of what MIME type this class declares for it — and a
 * Gallery app crawling Downloads for video-looking files does not care what a
 * column says otherwise. Nothing writes `.webm` any more (see [storable] and
 * `StreamResolver.resolveForDownload`), so that particular trap is behind us;
 * the conclusion it led to is still the right one.
 *
 *  - **API 29+** goes through [MediaStore]. There is no filesystem path to
 *    write to; the store mints a row, hands back a content uri, and the file
 *    exists at a location it chooses. `IS_PENDING` keeps the row invisible to
 *    everything else until the bytes are all there, so a cancelled download is
 *    never a half-file somebody can find and play.
 *  - **API 26–28** is a real path and a runtime permission. The file is written
 *    beside its final name with a `.part` suffix and renamed on completion,
 *    which is the same guarantee `IS_PENDING` gives for free above, and the
 *    media scanner is told afterwards or the file stays invisible to everything
 *    that reads the index rather than the disk.
 *
 * Neither side writes tags — this class only ever copies the bytes the server
 * on the other end sent. [MediaTagger] rewrites the finished file afterwards to
 * add them; the filename below is what every downloaded track carries
 * regardless of whether that rewrite finds a layout it recognises.
 */
object DownloadStore {

    private const val TAG = "BitChord"

    /** The subfolder of Music that everything lands in. */
    const val FOLDER = "BitChord"

    private val relativePath = "${Environment.DIRECTORY_MUSIC}/$FOLDER"

    /**
     * Whether saving needs `WRITE_EXTERNAL_STORAGE` asked for at runtime.
     *
     * Only below API 29. From there on the app writes through the media store,
     * which grants access to rows it created and needs no permission for them —
     * and the permission it would ask for isn't grantable anyway.
     *
     * Every version check in this file is written out inline rather than
     * routed through this, deliberately: lint reads an inline `SDK_INT`
     * comparison as a guard around the API-29 calls beside it and does not
     * read a boolean property the same way, so hiding the check behind a name
     * costs a `NewApi` error on the release build.
     */
    fun needsLegacyPermission(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    // ---- Naming -------------------------------------------------------------

    /**
     * What the file is called: `Artist - Title.ext`.
     *
     * Artist first because a Music folder is sorted by name and nothing
     * else — no tags to group by — so leading with the artist is the only thing
     * that puts an album back together in the listing.
     */
    fun fileNameFor(song: Song, extension: String): String {
        val artist = if (com.music.bitchord.data.model.UploadCredits.isNobody(song.artist)) "" else sanitise(song.artist)
        val title = sanitise(song.title)
        val stem = when {
            artist.isEmpty() -> title
            title.isEmpty() -> artist
            else -> "$artist - $title"
        }.ifEmpty { song.videoId }
        return "${forkTakeUtf8(stem.take(MAX_STEM_CHARS), FORK_MAX_STEM_BYTES).trimEnd()}.$extension" // fork: + the byte cut (ForkDownloadHelpers.kt)
    }

    /**
     * Everything a FAT32 volume, the media store or a shell would each object
     * to for its own reasons, plus the whitespace that survives them.
     */
    private fun sanitise(raw: String): String = raw
        .replace(ILLEGAL, " ")
        .replace(WHITESPACE, " ")
        .trim()
        .trim('.')

    private val ILLEGAL = Regex("""[\\/:*?"<>|\x00-\x1F]""")
    private val WHITESPACE = Regex("""\s+""")

    /** Long enough for anything real, short of the 255-byte filename ceiling. */
    private const val MAX_STEM_CHARS = 120

    /** What a file of some codec is called and what the store is told it is. */
    class Storable(val extension: String, val mimeType: String)

    /**
     * How to file a track of [codec], or null if this device won't have it.
     *
     * A source that can serve lossless does not thereby serve something Android
     * will keep: the media store's audio collection accepts a closed list of
     * MIME types, and one it doesn't recognise is refused outright at [begin] —
     * which is a download that cannot start rather than one that sounds worse
     * than hoped.
     *
     * Only asked of manifests now, whose segments [ManifestFile] joins into one
     * of these. A plain file is named for what its opening bytes are — see
     * [Downloader.Container] — because a codec label alone can't tell raw ADTS
     * from AAC-in-MP4, and this table used to send every addon `aac` and `mp3`
     * to YouTube for want of an entry.
     *
     * Kept as a table rather than derived from the codec string because two of
     * these are not the identity mapping they look like. WAV's registered type
     * is `audio/x-wav` on Android, and ALAC ships inside an MP4 container, so an
     * ALAC file is an `.m4a` as far as both the store and [Mp4Tagger] are
     * concerned — the tagger works on the box tree and never asks what the
     * samples inside are.
     */
    fun storable(codec: String?): Storable? = when (codec?.lowercase(Locale.ROOT)?.trim()) {
        "flac", "x-flac" -> Storable("flac", "audio/flac")
        "wav", "x-wav", "wave" -> Storable("wav", "audio/x-wav")
        "alac", "m4a", "mp4", "eac3-joc", "ec3-joc", "dolby-atmos" -> Storable("m4a", "audio/mp4")
        else -> null
    }

    // ---- Lookup -------------------------------------------------------------

    /**
     * The uri of a file already saved under this name, or null.
     *
     * Worth asking before every download because the media store does not
     * refuse a duplicate — it silently renames it to `… (1)`, and a user who
     * taps download twice gets two copies rather than being told they already
     * have one.
     */
    fun existing(context: Context, name: String, folder: String = ""): Uri? =
        if (!AppSettings.exportDownloads.value) {
            (privateFile(context, name, folder).takeIf { it.exists() } ?: privateFile(context, name).takeIf { it.exists() })
                ?.let(Uri::fromFile)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mediaStoreEntry(context, name)
        } else {
            (legacyFile(name, folder).takeIf { it.exists() } ?: legacyFile(name).takeIf { it.exists() })
                ?.let(Uri::fromFile)
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun mediaStoreEntry(context: Context, name: String): Uri? = runCatching {
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf(name, "%$FOLDER%"),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI.buildUpon()
                .appendPath(cursor.getLong(0).toString())
                .build()
        }
    }.onFailure { Log.w(TAG, "media store lookup failed for $name: ${it.message}") }.getOrNull()

    /**
     * Whether [uri] still names a file that is there.
     *
     * The record of what has been downloaded is kept by this app, but the files
     * are not this app's to keep: they sit in a folder built for the user to
     * manage, and one deleted from a file manager leaves the record behind
     * claiming a download that no longer exists. Cheap to ask, and the answer
     * is what stops the menu offering to delete nothing.
     */
    fun exists(context: Context, uri: Uri): Boolean = runCatching {
        if (uri.scheme == "file") return uri.path?.let { File(it).exists() } == true
        context.contentResolver.openFileDescriptor(uri, "r")?.use { true } == true
    }.getOrDefault(false)

    fun delete(context: Context, uri: Uri): Boolean = runCatching {
        if (uri.scheme == "file") {
            uri.path?.let { path ->
                val file = File(path)
                if (file.name == "playlist.m3u8" && file.parentFile?.parentFile?.name == "offline-hls") {
                    file.parentFile?.deleteRecursively() == true
                } else file.delete()
            } == true
        } else {
            context.contentResolver.delete(uri, null, null) > 0
        }
    }.onFailure { Log.w(TAG, "could not delete $uri: ${it.message}") }.getOrDefault(false)

    // ---- Writing ------------------------------------------------------------

    /**
     * A destination that exists but is not yet a file anyone else can see.
     *
     * Every path out of here is either [commit] or [abort]; there is no third
     * option, because the thing being protected against is a partial file
     * surviving a failure and looking like a whole one.
     */
    class Pending internal constructor(
        private val context: Context,
        val uri: Uri,
        val name: String,
        /** Set on the legacy path only: the `.part` file being written. */
        private val part: File?,
        /** Set on the legacy path only: what [part] is renamed to. */
        private val target: File?,
    ) {
        /** The bytes being built, whether this is a MediaStore row or a legacy `.part` file. */
        val tagUri: Uri get() = part?.let(Uri::fromFile) ?: uri

        fun openStream(): OutputStream =
            part?.outputStream()
                ?: context.contentResolver.openOutputStream(uri)
                ?: error("Could not open $name for writing")

        /** @return the uri the finished file can be reached at. */
        fun commit(): Uri {
            if (part != null && target != null) {
                // fork: never over a file already there (another worker's track of the same name)
                val landed = synchronized(DownloadStore) {
                    val folder = target.parentFile ?: error("No download folder")
                    val free = File(folder, DownloadStore.forkFreeName(target.name) { File(folder, it).exists() })
                    if (!part.renameTo(free)) error("Could not finish writing $name")
                    free
                }
                // Nothing indexes a file that simply appeared; without this it
                // is on disk and invisible to every app that lists media.
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(landed.absolutePath), // fork: was target
                    null,
                    null,
                )
                return Uri.fromFile(landed) // fork: was target
            }
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            return uri
        }

        fun abort() {
            part?.delete()
            if (part == null) runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }

    /**
     * Reserve [name] and return somewhere to write it.
     *
     * @throws IllegalStateException if the folder or the store row can't be
     *   made — a failure worth surfacing, since every one of them means the
     *   download cannot start rather than that it might not finish.
     */
    fun begin(context: Context, name: String, mimeType: String, folder: String = ""): Pending {
        if (!AppSettings.exportDownloads.value) {
            val target = privateFile(context, name, folder)
            val folder = target.parentFile ?: error("No download folder")
            if (!folder.exists() && !folder.mkdirs()) error("Could not create ${folder.path}")
            val part = forkPartFile(folder, ".$name") // fork: was File(folder, ".$name.part") + delete()
            return Pending(context, Uri.fromFile(target), name, part = part, target = target)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, pathFor(folder))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            // A MIME type the audio collection doesn't recognise is not a null
            // return but an IllegalArgumentException thrown from inside the
            // resolver, several frames away from anything that names the
            // download it belongs to. Every type written here came from
            // [storable] or from the stream resolver, so landing in this branch
            // means one of those two is wrong about this device — worth saying
            // in those words the first time it happens again.
            val uri = runCatching {
                context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            }.getOrElse { cause ->
                Log.w(TAG, "the media store refused $mimeType for $name: ${cause.message}")
                error("Android won't store ${name.substringAfterLast('.', mimeType)} files in Music")
            } ?: error("Could not create $name in Music")
            return Pending(context, uri, name, part = null, target = null)
        }

        val target = legacyFile(name, folder)
        val dir = target.parentFile ?: error("No Music folder on this device")
        if (!dir.exists() && !dir.mkdirs()) error("Could not create ${dir.path}")
        val part = forkPartFile(dir, name) // fork (ayhamo): was File(dir, "$name.part") + delete()
        return Pending(context, Uri.fromFile(target), name, part = part, target = target)
    }

    @Suppress("DEPRECATION")
    private fun legacyFile(name: String, folder: String = "") = File(
        File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER), folder),
        name,
    )

    private fun privateFile(context: Context, name: String, folder: String = "") =
        File(File(File(context.filesDir, "downloads"), folder), name)

    /** BitChord Audio: `Music/BitChord/<folder>/` — the artist, and the album under it. */
    private fun pathFor(folder: String): String =
        if (folder.isBlank()) "$relativePath/" else "$relativePath/${folder.trim('/')}/"

    /**
     * BitChord Audio: moves a saved download to [folder] as [name]. The same
     * uri for a media-store row (renamed in place), a new one for a file.
     * Null when it can't be moved — a row another install of the app made,
     * say — and the file is left where it was.
     */
    fun move(context: Context, uri: Uri, folder: String, name: String): Uri? = runCatching {
        if (uri.scheme == "file") {
            val from = File(uri.path ?: return null)
            if (from.name == "playlist.m3u8") return null
            val base = if (from.absolutePath.startsWith(File(context.filesDir, "downloads").absolutePath)) {
                File(File(context.filesDir, "downloads"), folder)
            } else {
                @Suppress("DEPRECATION")
                File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER), folder)
            }
            val to = File(base, name)
            if (to.absolutePath == from.absolutePath) return uri
            base.mkdirs()
            if (to.exists() || !from.renameTo(to)) return null
            if (!to.absolutePath.startsWith(context.filesDir.absolutePath)) {
                MediaScannerConnection.scanFile(context, arrayOf(to.absolutePath, from.absolutePath), null, null)
            }
            // Tidy: an emptied artist or album folder goes.
            from.parentFile?.takeIf { it.listFiles()?.isEmpty() == true }?.delete()
            return Uri.fromFile(to)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.RELATIVE_PATH, pathFor(folder))
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        }
        if (context.contentResolver.update(uri, values, null, null) > 0) uri else null
    }.onFailure { Log.w(TAG, "could not move $uri: ${it.message}") }.getOrNull()

    /**
     * BitChord Audio: a download kept inside the app (export off) copied out to
     * `Music/BitChord/<folder>/`, where a file manager and other players see it,
     * and the private copy deleted. Null when it can't be — it stays where it was.
     */
    fun export(context: Context, uri: Uri): Uri? = runCatching {
        if (uri.scheme != "file") return null
        val from = File(uri.path ?: return null)
        val root = File(context.filesDir, "downloads")
        if (!from.absolutePath.startsWith(root.absolutePath) || !from.isFile || from.name == "playlist.m3u8") return null
        val folder = from.parentFile?.absolutePath?.removePrefix(root.absolutePath)?.trim('/').orEmpty()
        val mime = when (from.extension.lowercase(Locale.ROOT)) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "opus", "ogg" -> "audio/ogg"
            "wav" -> "audio/x-wav"
            "webm" -> "audio/webm"
            "aac" -> "audio/aac"
            else -> "audio/mp4"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, from.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, pathFor(folder))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val to = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                resolver.openOutputStream(to)?.use { out -> from.inputStream().use { it.copyTo(out) } } ?: error("no stream")
                resolver.update(to, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                runCatching { resolver.delete(to, null, null) }
                throw e
            }
            from.delete()
            from.parentFile?.takeIf { it.listFiles()?.isEmpty() == true && it != root }?.delete()
            return to
        }
        @Suppress("DEPRECATION")
        val dir = File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER), folder)
        dir.mkdirs()
        val to = File(dir, from.name)
        if (to.exists()) return null
        from.copyTo(to)
        from.delete()
        MediaScannerConnection.scanFile(context, arrayOf(to.absolutePath), null, null)
        Uri.fromFile(to)
    }.onFailure { Log.w(TAG, "could not export $uri: ${it.message}") }.getOrNull()

    /**
     * BitChord Audio: [from] (a finished file inside the app) saved as a download in
     * `Music/BitChord/<folder>/<name>` — or the app's own downloads folder when downloads are
     * kept inside the app — and checked: the copy must be as long as [from]. Null when it
     * can't be (nothing is left half-written); [from] is never touched.
     */
    fun publish(context: Context, from: File, folder: String, name: String): Uri? = runCatching {
        if (!from.isFile || from.length() <= 0) return null
        val mime = when (from.extension.lowercase(Locale.ROOT)) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "opus", "ogg" -> "audio/ogg"
            "wav" -> "audio/x-wav"
            "webm" -> "audio/webm"
            "aac" -> "audio/aac"
            else -> "audio/mp4"
        }
        if (!AppSettings.exportDownloads.value || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val to = if (!AppSettings.exportDownloads.value) privateFile(context, name, folder) else legacyFile(name, folder)
            to.parentFile?.mkdirs()
            if (to.exists()) return null
            from.copyTo(to)
            if (to.length() != from.length()) { to.delete(); return null }
            if (!to.absolutePath.startsWith(context.filesDir.absolutePath)) MediaScannerConnection.scanFile(context, arrayOf(to.absolutePath), null, null)
            return Uri.fromFile(to)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, pathFor(folder))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val to = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(to)?.use { out -> from.inputStream().use { it.copyTo(out) } } ?: error("no stream")
            val size = resolver.openFileDescriptor(to, "r")?.use { it.statSize } ?: -1L
            if (size != from.length()) error("copied $size of ${from.length()} bytes")
            resolver.update(to, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(to, null, null) }
            throw e
        }
        to
    }.onFailure { Log.w(TAG, "could not save ${from.name} into Music: ${it.message}") }.getOrNull()

    /** BitChord Audio: where a saved download is now — folder under BitChord and name. */
    fun placeOf(context: Context, uri: Uri): Pair<String, String>? = runCatching {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return null)
            val root = listOf(File(context.filesDir, "downloads"),
                @Suppress("DEPRECATION") File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER))
                .firstOrNull { f.absolutePath.startsWith(it.absolutePath) } ?: return null
            return (f.parentFile?.absolutePath?.removePrefix(root.absolutePath)?.trim('/') ?: "") to f.name
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            if (!c.moveToFirst()) return null
            val rel = c.getString(0).orEmpty().trim('/')
            rel.removePrefix(relativePath.trim('/')).trim('/') to c.getString(1).orEmpty()
        }
    }.getOrNull()
}
