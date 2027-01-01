package com.music.bitchord.download

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.JapaneseReading
import com.music.bitchord.data.sources.SourceMap
import com.music.bitchord.data.text.NameText
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: where a download goes and what it is called.
 *
 *     Music/BitChord/<Artist>/<Year - Album>/<NN - Title - Artist - Album - Year>.ext
 *
 * as Biblioteca names its files (a song of Biblioteca: its own folders and name). Saved
 * downloads stay where they are.
 *
 * A Japanese name is written in romaji with the Japanese after it in
 * brackets — "Hitomi no Juunin (瞳の住人)". The track number comes from the
 * song, your file's tags, or the album's track list; left out when none is
 * known. The cover is embedded in every file (Android doesn't let an app put
 * a picture file in the Music folder).
 */
object DownloadLayout {

    private const val TAG = "BitChord"
    private const val PREFS = "bitchord_download_layout"
    private const val LAYOUT_VERSION = 1

    /** An album gets its own folder once more than this many of its songs are downloaded. */
    const val ALBUM_FOLDER_AFTER = 3

    private var prefs: SharedPreferences? = null
    private val trackNumbers = ConcurrentHashMap<String, Int>()
    private val albumTracks = ConcurrentHashMap<String, List<Song>>()

    fun init(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        p.all.forEach { (k, v) -> if (k.startsWith("n:") && v is Int) trackNumbers[k.removePrefix("n:")] = v }
    }

    class Place(val folder: String, val name: String)

    /** The place for [song], from what is known now (no lookups). */
    fun place(song: Song, extension: String, albumFolder: Boolean = albumFolderFor(song.artist, song.albumName, adding = 1)): Place {
        // BitChord Audio: a song of the Mac's library is saved as the library has it — its
        // folders and its file name, untouched (song links, LIBRARY_LINK.md; or the path of the
        // pCloud file itself) — so Music/BitChord mirrors Biblioteca: one file under one name.
        libraryPathOf(song.videoId)?.let { path ->
            // One of OnlineOnly is saved by its artist's folder, as the rest.
            val parts = path.removePrefix(com.music.bitchord.data.library.ArtistFolders.ONLINE + "/").split('/').map { clean(it) }.filter { it.isNotEmpty() }
            if (parts.size >= 2) {
                val folder = parts.dropLast(1).joinToString("/") { fitBytes(it, MAX_NAME_BYTES) }
                val stem = parts.last().substringBeforeLast('.')
                return Place(folder, "${fitBytes(stem, MAX_NAME_BYTES - 1 - extension.toByteArray().size)}.$extension")
            }
        }
        // BitChord Audio: any other song named as Biblioteca names its files —
        //     <Artist>/<Year - Album>/<NN - Title - Artist - Album - Year>.ext
        // (the year when the album's release is known here, without asking anyone).
        // Nobody's name isn't written in the file's; its folder has to be called something.
        val known = song.artist.takeUnless(com.music.bitchord.data.model.UploadCredits::isNobody)?.let { clean(display(it)) }.orEmpty()
        val artist = known.ifEmpty { "Unknown Artist" }
        val album = song.albumName?.let { clean(display(it)) }?.takeIf { it.isNotEmpty() }
        val title = clean(display(song.title)).ifEmpty { song.videoId }
        val number = song.trackNumber ?: (song.albumId?.let { trackNumbers["$it:${song.videoId}"] } ?: trackNumbers[song.videoId])
        val year = runCatching { com.music.bitchord.data.library.Releases.cachedAlbumFor(listOf(song))?.year }.getOrNull()
            ?.takeIf { it in 1900..2100 }
        val stem = buildString {
            if (number != null && number > 0) append(number.toString().padStart(2, '0')).append(" - ")
            append(title)
            if (known.isNotEmpty()) append(" - ").append(known)
            if (album != null && norm(album) != norm(title)) append(" - ").append(album)
            if (year != null) append(" - ").append(year)
        }
        val albumDir = album?.let { (if (year != null) "$year - $it" else it).take(80) }
        // Measured as the Mac's drive writes them too, or it doesn't list them. Not the names above:
        // those are the library's own, and cut shorter here they would be another file's.
        fun fit(s: String, max: Int) = com.music.bitchord.data.text.FileNameBytes.fit(s, max)
        val artistDir = fit(fitBytes(artist, 80), MAX_NAME_BYTES)
        val folder = if (albumDir != null) "$artistDir/${fit(fitBytes(albumDir, 120), MAX_NAME_BYTES)}" else artistDir
        return Place(folder, "${fit(stem.take(MAX_STEM).trimEnd(), MAX_NAME_BYTES - 1 - extension.toByteArray().size)}.$extension")
    }

    /**
     * BitChord Audio: where [videoId]'s file is in Biblioteca (relative to it, NFC): the song
     * links' file for its recording, or — a pCloud file of the library played as itself — its
     * own path. Null for a song that isn't in the library.
     */
    fun libraryPathOf(videoId: String): String? {
        com.music.bitchord.data.library.LibraryLinks.recFor(videoId)?.let { rec ->
            if (!com.music.bitchord.data.sources.NotSame.blocked(videoId, com.music.bitchord.data.library.LibraryLinks.fileIdOf(rec.file) ?: "")) {
                return Normalizer.normalize(rec.file.trimStart('/'), Normalizer.Form.NFC)
            }
        }
        val url = com.music.bitchord.data.webdav.WebDavConfig.fileUrlOf(videoId) ?: return null
        val root = com.music.bitchord.data.catalog.SeriesCatalog.libraryUrl() ?: return null
        fun decode(u: String) = runCatching { java.net.URLDecoder.decode(u.replace("+", "%2B"), "UTF-8") }.getOrDefault(u)
        val file = decode(url.substringAfter("://").substringAfter('/'))
        val base = decode(root.substringAfter("://").substringAfter('/')).trimEnd('/') + "/"
        if (!file.startsWith(base)) return null
        return Normalizer.normalize(file.removePrefix(base), Normalizer.Form.NFC).takeIf { it.isNotBlank() }
    }

    /** [s] cut, at a whole character, to at most [max] bytes of UTF-8 — what Android's file names allow. */
    private fun fitBytes(s: String, max: Int): String {
        if (s.toByteArray().size <= max) return s
        val out = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = String(Character.toChars(cp)).toByteArray().size
            if (bytes + n > max) break
            out.appendCodePoint(cp)
            bytes += n
            i += Character.charCount(cp)
        }
        return out.toString().trimEnd()
    }

    /** Android (ext4, f2fs) allows 255 bytes in a file or folder name; a little is kept spare. */
    private const val MAX_NAME_BYTES = 250

    /** Whether [artist]'s [album] has more than [ALBUM_FOLDER_AFTER] songs downloaded, counting [adding] more. */
    fun albumFolderFor(artist: String, album: String?, adding: Int = 0): Boolean {
        if (album.isNullOrBlank()) return false
        val key = groupKey(artist, album)
        val count = Downloads.savedMetadataSnapshot().values
            .filter { groupKey(it.artist, it.albumName) == key }
            .distinctBy { it.uri }.size
        return count + adding > ALBUM_FOLDER_AFTER
    }

    private fun groupKey(artist: String, album: String?): String =
        norm(artist) + "\u0000" + norm(album.orEmpty())

    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun trackKey(song: Song): String = song.albumId?.let { "$it:${song.videoId}" } ?: song.videoId

    /**
     * BitChord Audio: picks the track number of [song], preferring [albumTracks] (when the song
     * names an album) over [sourceMapSong] so a recording that also lives on an older album never
     * borrows the older album's track number.
     */
    internal fun pickTrackNumber(song: Song, albumTracks: List<Song>, sourceMapSong: Song?): Int? {
        song.trackNumber?.let { return it }
        if (albumTracks.isNotEmpty()) {
            val i = albumTracks.indexOfFirst { it.videoId == song.videoId }
                .takeIf { it >= 0 }
                ?: albumTracks.indexOfFirst { norm(it.title) == norm(song.title) }.takeIf { it >= 0 }
            if (i != null) return albumTracks[i].trackNumber ?: (i + 1)
        }
        if (sourceMapSong != null && (song.albumName.isNullOrBlank() || norm(sourceMapSong.albumName.orEmpty()) == norm(song.albumName.orEmpty()))) {
            return sourceMapSong.trackNumber
        }
        return null
    }

    /**
     * The track number of [song] on its album: its own, its place in the album's track list on
     * YouTube Music (when [song.albumId] is known), or your file's tag when it belongs to the
     * same album. Remembered per album+video.
     */
    suspend fun lookUpTrackNumber(song: Song): Int? {
        song.trackNumber?.let { return it }
        val cacheKey = trackKey(song)
        trackNumbers[cacheKey]?.let { return it }
        if (song.albumId == null) trackNumbers[song.videoId]?.let { return it }
        val found = runCatching {
            val tracks = song.albumId?.let { albumId ->
                albumTracks[albumId]
                    ?: YtMusicRepository.browseSongs(albumId).getOrNull()?.songs.orEmpty().also { albumTracks[albumId] = it }
            }.orEmpty()
            val smSong = SourceMap.lookup(song.videoId)?.file?.let { SourceMap.fileSong(it) }
            pickTrackNumber(song, tracks, smSong)
        }.getOrNull()
        if (found != null) {
            trackNumbers[cacheKey] = found
            prefs?.edit()?.putInt("n:$cacheKey", found)?.apply()
        }
        return found
    }

    /** Romaji with the Japanese in brackets, for a name with Japanese in it. */
    fun display(text: String): String {
        val t = text.trim()
        if (!JapaneseReading.isJapanese(t)) return t
        // "瞳の住人 - Hitomi No Jyunin": the release already gives both.
        val parts = t.split(Regex("""\s+[-–—/]\s+"""))
        if (parts.size == 2) {
            val (a, b) = parts
            if (JapaneseReading.isJapanese(a) && !JapaneseReading.isJapanese(b)) return "$b ($a)"
            if (!JapaneseReading.isJapanese(a) && JapaneseReading.isJapanese(b)) return "$a ($b)"
        }
        val romaji = runCatching {
            JapaneseReading.prepare()
            JapaneseReading.romaji(t)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return t
        return "${titleCase(romaji)} ($t)"
    }

    private fun titleCase(s: String) = s.split(' ').joinToString(" ") { w ->
        w.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
    }

    private val NOT_IN_A_NAME = Regex("""[\\/:*?"<>|\x00-\x1F]""")

    private fun clean(raw: String): String = raw
        .replace(NOT_IN_A_NAME, " ")
        .replace(NameText.SPACES, " ")
        .trim()
        .trim('.')

    private const val MAX_STEM = 150

    /**
     * Moves saved downloads to where [place] says they go now — all of them
     * once (the first run of this layout), then the songs of one album as it
     * passes [ALBUM_FOLDER_AFTER]. [only]: the artist and album to tidy.
     */
    suspend fun reorganise(context: Context, only: Pair<String, String?>? = null) {
        val firstRun = prefs?.getInt("version", 0) != LAYOUT_VERSION
        if (only == null && !firstRun) return
        val metas = Downloads.savedMetadataSnapshot().values
            .filter { only == null || groupKey(it.artist, it.albumName) == groupKey(only.first, only.second) }
            .distinctBy { it.uri }
        var moved = 0
        for (meta in metas) {
            val uri = Uri.parse(meta.uri)
            if (uri.lastPathSegment == "playlist.m3u8") continue
            val now = DownloadStore.placeOf(context, uri) ?: continue
            val ext = now.second.substringAfterLast('.', "m4a")
            val song = Song(videoId = meta.videoId, title = meta.title, artist = meta.artist, thumbnailUrl = meta.thumbnailUrl, durationText = meta.durationText, albumName = meta.albumName)
            val target = place(song, ext, albumFolderFor(meta.artist, meta.albumName))
            if (now.first == target.folder && now.second == target.name) continue
            val to = DownloadStore.move(context, uri, target.folder, target.name) ?: continue
            if (to != uri) Downloads.relocate(meta.uri, to.toString())
            moved++
        }
        if (only == null) prefs?.edit()?.putInt("version", LAYOUT_VERSION)?.apply()
        if (moved > 0) Log.d(TAG, "download layout: moved $moved files")
    }

    /**
     * BitChord Audio: keeps the downloads of Biblioteca's songs where Biblioteca has them now.
     * Run each time the song links are read anew: a file the Mac renamed or moved is renamed
     * or moved on the phone too (no download — the same bytes, a new place). Nothing else is
     * touched.
     */
    suspend fun followLibrary(context: Context) {
        val metas = Downloads.savedMetadataSnapshot().values.distinctBy { it.uri }
        var moved = 0
        var failed = 0
        for (meta in metas) {
            if (libraryPathOf(meta.videoId) == null) continue
            val uri = Uri.parse(meta.uri)
            if (uri.lastPathSegment == "playlist.m3u8") continue
            val now = DownloadStore.placeOf(context, uri) ?: continue
            val ext = now.second.substringAfterLast('.', "m4a")
            val song = Song(videoId = meta.videoId, title = meta.title, artist = meta.artist, thumbnailUrl = meta.thumbnailUrl, durationText = meta.durationText, albumName = meta.albumName)
            val target = place(song, ext)
            fun nfc(x: String) = Normalizer.normalize(x.trim('/'), Normalizer.Form.NFC)
            if (nfc(now.first) == nfc(target.folder) && nfc(now.second) == nfc(target.name)) continue
            val to = DownloadStore.move(context, uri, target.folder, target.name)
            if (to == null) { failed++; continue }
            if (to != uri) Downloads.relocate(meta.uri, to.toString())
            moved++
        }
        if (moved > 0 || failed > 0) com.music.bitchord.data.TrackLog.d(TAG, "download mirror: $moved file(s) moved to where Biblioteca has them${if (failed > 0) ", $failed couldn't be moved" else ""}")
    }
}
