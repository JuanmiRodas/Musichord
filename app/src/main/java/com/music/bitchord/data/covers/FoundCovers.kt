package com.music.bitchord.data.covers

import android.content.Context
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.catalog.SeriesV3
import com.music.bitchord.data.library.LibraryCovers
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteArtworkStore
import com.music.bitchord.data.webdav.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the cover of a release that was given none, by you ([ReleaseCovers]) or by
 * the Mac: its album's on YouTube Music, when it is linked to one (never looked for by name:
 * that finds other albums'), else the picture most of its files have.
 */
object FoundCovers {

    private const val PREFS = "bitchord_found_covers"
    private const val MOST_FILES = 40
    private const val AT_ONCE = 4

    private val found = ConcurrentHashMap<String, String>()

    /** The cover found for the release page [browseId] in this run, without looking for it. */
    fun known(browseId: String): String? = found[browseId]

    suspend fun of(context: Context, browseId: String, songs: List<Song>, ytmBrowseId: String? = null): String? {
        found[browseId]?.let { return it }
        return withContext(Dispatchers.IO) {
            val album = ReleaseCovers.seriesAlbum(browseId)?.let { (kind, page, id) -> runCatching { SeriesV3.album(kind, page, id) }.getOrNull() }
            val linked = ytmBrowseId ?: album?.first?.optString("ytmBrowseId")?.takeIf { it.startsWith("MPRE") }
            val cover = linked?.let { youTubeMusic(context, it) } ?: ofMostFiles(context, album?.second ?: songs)
            cover?.also { found[browseId] = it }
        }
    }

    /** The cover of YouTube Music's album [id], asked for once. */
    private suspend fun youTubeMusic(context: Context, id: String): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(id, null)?.let { return it }
        return YtMusicRepository.browseSongs(id).getOrNull()?.header?.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?.also { prefs.edit().putString(id, it).apply() }
    }

    private suspend fun ofMostFiles(context: Context, songs: List<Song>): String? {
        val files = songs.filter { WebDavConfig.isWebDavId(it.videoId) }.distinctBy { it.videoId }
        val pictures = files.take(MOST_FILES).chunked(AT_ONCE).flatMap { few ->
            coroutineScope {
                few.map { song -> async { song to RemoteArtworkStore.ownPicture(context, song)?.let(::contentOf) } }.awaitAll()
            }
        }
        // By its file, not the copy extracted from it, which is let go of when space runs out.
        mostCommon(pictures) { it.second }?.let { return RemoteArtworkStore.embeddedUrlFor(it.first.videoId) }
        mostCommon(files.map { LibraryCovers.coverFor(it.videoId) }) { it }?.let { return it }
        // No files of yours: its songs' covers, but not a video's frame.
        return mostCommon(songs.map { it.thumbnailUrl }) { url -> url?.takeIf { it.isNotBlank() && "ytimg.com/vi" !in it } }
    }

    private fun contentOf(uri: String): String? = runCatching {
        MessageDigest.getInstance("SHA-1").digest(File(URI(uri)).readBytes()).joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /** The first of the [items] that share the commonest [by]; those with none don't count. */
    internal fun <T> mostCommon(items: List<T>, by: (T) -> String?): T? =
        items.filter { by(it) != null }.groupBy { by(it) }.values.maxByOrNull { it.size }?.first()
}
