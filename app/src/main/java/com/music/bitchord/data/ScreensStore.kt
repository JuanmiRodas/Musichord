package com.music.bitchord.data

import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UserPlaylist
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * BitChord Audio: Home and the Library as last shown, on the phone, so the app opens with them
 * and reads them again behind. And your albums and artists as last worked out ([Mine]).
 *
 * Written value by value, packed: as one JSON text each would be read whole into memory.
 */
object ScreensStore {
    private const val FORMAT = 1

    class Screens(
        /** Whose they are: null with nobody signed in. */
        val identity: String?,
        val home: List<HomeShelf>,
        /** Null when nobody is signed in. */
        val library: LibraryPage?,
        val playlists: List<UserPlaylist>,
        val savedAt: Long = System.currentTimeMillis(),
    )

    class Mine(val key: String, val albums: List<LibraryAlbums.Own>, val artists: List<ShelfItem>, val savedAt: Long = System.currentTimeMillis())

    fun save(file: File, s: Screens) = write(file) {
        text(s.identity)
        writeLong(s.savedAt)
        list(s.home) { shelf(it) }
        writeBoolean(s.library != null)
        s.library?.let { l ->
            list(l.likedSongs) { song(it) }
            list(l.librarySongs) { song(it) }
            list(l.shelves) { shelf(it) }
        }
        list(s.playlists) { text(it.playlistId); text(it.title); text(it.subtitle); text(it.thumbnailUrl) }
    }

    fun load(file: File): Screens? = read(file) {
        val identity = text()
        val at = readLong()
        Screens(
            identity = identity,
            savedAt = at,
            home = list { shelf() },
            library = if (readBoolean()) LibraryPage(list { song() }, list { song() }, list { shelf() }) else null,
            playlists = list { UserPlaylist(text().orEmpty(), text().orEmpty(), text().orEmpty(), text()) },
        )
    }

    fun saveMine(file: File, m: Mine) = write(file) {
        text(m.key)
        writeLong(m.savedAt)
        list(m.albums) { o ->
            item(o.card)
            text(o.artist)
            writeInt(o.official ?: -1)
            writeBoolean(o.single)
            text(o.release)
            writeInt(o.files.size)
            o.files.forEach(::writeLong)
            o.titles.forEach(::writeInt)
        }
        list(m.artists) { item(it) }
    }

    /** Null when what is kept isn't [key]'s, or is older than [maxAgeMs]. */
    fun loadMine(file: File, key: String, maxAgeMs: Long, now: Long = System.currentTimeMillis()): Mine? = read(file) {
        if (text() != key) return@read null
        val at = readLong()
        if (now - at !in 0 until maxAgeMs) return@read null
        val albums = list {
            val card = item()
            val artist = text().orEmpty()
            val official = readInt().takeIf { it >= 0 }
            val single = readBoolean()
            val release = text()
            val n = readInt()
            LibraryAlbums.Own(card, artist, official, single, release, LongArray(n) { readLong() }, IntArray(n) { readInt() })
        }
        Mine(key, albums, list { item() }, at)
    }

    // ── The values ──

    private fun write(file: File, block: DataOutputStream.() -> Unit) {
        // Written aside and renamed: one stopped half-way leaves the last whole one.
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            DataOutputStream(GZIPOutputStream(tmp.outputStream().buffered())).use { it.writeInt(FORMAT); it.block() }
            if (!tmp.renameTo(file)) tmp.copyTo(file, overwrite = true)
        } finally {
            tmp.delete()
        }
    }

    private fun <T : Any> read(file: File, block: DataInputStream.() -> T?): T? = runCatching {
        if (!file.isFile) return null
        DataInputStream(GZIPInputStream(file.inputStream().buffered()).buffered()).use { if (it.readInt() == FORMAT) it.block() else null }
    }.getOrNull()

    private fun DataOutputStream.text(s: String?) {
        val b = s?.toByteArray()
        writeInt(b?.size ?: -1)
        b?.let { write(it) }
    }

    private fun DataInputStream.text(): String? = readInt().takeIf { it >= 0 }?.let { n -> String(ByteArray(n).also { readFully(it) }) }

    private inline fun <T> DataOutputStream.list(l: List<T>, each: (T) -> Unit) {
        writeInt(l.size)
        l.forEach(each)
    }

    private inline fun <T> DataInputStream.list(each: () -> T): List<T> = List(readInt()) { each() }

    private fun DataOutputStream.item(i: ShelfItem) {
        text(i.title); text(i.subtitle); text(i.thumbnailUrl); text(i.videoId); text(i.browseId)
        writeBoolean(i.isVideo)
    }

    private fun DataInputStream.item() = ShelfItem(text().orEmpty(), text().orEmpty(), text(), text(), text(), readBoolean())

    private fun DataOutputStream.shelf(s: HomeShelf) {
        text(s.title); text(s.subtitle); text(s.moreBrowseId); text(s.moreParams); text(s.layout.name)
        list(s.items) { item(it) }
    }

    private fun DataInputStream.shelf(): HomeShelf {
        val title = text().orEmpty()
        val subtitle = text().orEmpty()
        val more = text()
        val params = text()
        val layout = text()
        return HomeShelf(title, list { item() }, subtitle, more, params, ShelfLayout.entries.firstOrNull { it.name == layout } ?: ShelfLayout.CARDS)
    }

    private fun DataOutputStream.song(s: Song) = text(SongListStore.json(s).toString())
    private fun DataInputStream.song(): Song = SongListStore.songFrom(JSONObject(text().orEmpty()))
}
