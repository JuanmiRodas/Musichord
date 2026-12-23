package com.music.bitchord.data.remote

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * BitChord Audio: the tags already read from remote files, kept on the device.
 *
 * Keyed by the file's URL and checked against its size and modification date,
 * so an edited file is read again and an unchanged one never is. A file whose
 * head held no readable tags is stored as such ([RemoteTags.Tags] with nothing
 * set) so it is not fetched again on every visit either.
 */
object RemoteTagStore {

    data class Stamp(val size: Long?, val modified: String?)

    private data class Entry(val stamp: Stamp, val tags: RemoteTags.Tags)

    /** BitChord Audio: what get() checks before opening an entry. */
    private data class Slim(val stamp: Stamp, val bitchordId: String?, val lossyWithoutRate: Boolean)

    // BitChord Audio: kept compressed in SQLite (see PackedMap): tens of thousands of files' tags
    // live on disk instead of holding ~20 MB of blobs in Java heap.
    private val entries = com.music.bitchord.data.dna.PackedMap<Entry, Slim>(
        encode = { e ->
            JSONObject().apply {
                e.stamp.size?.let { put("size", it) }
                e.stamp.modified?.let { put("mod", it) }
                put("t", json(e.tags))
            }
        },
        decode = { o ->
            Entry(Stamp(o.optLong("size", -1).takeIf { it >= 0 }, o.optString("mod").ifBlank { null }), tagsFrom(o.getJSONObject("t")))
        },
        slim = { e -> Slim(e.stamp, e.tags.bitchordId, !e.tags.lossless && e.tags.codec != null && e.tags.kbps == null) },
        freshUntil = { 0L },
        recent = 256,
        slimEncode = { s ->
            JSONObject().apply {
                s.stamp.size?.let { put("s", it) }
                s.stamp.modified?.let { put("m", it) }
                s.bitchordId?.let { put("b", it) }
                if (s.lossyWithoutRate) put("l", 1)
            }.toString()
        },
        slimDecode = { raw ->
            val o = JSONObject(raw)
            Slim(
                stamp = Stamp(o.optLong("s", -1).takeIf { it >= 0 }, o.optString("m").ifBlank { null }),
                bitchordId = o.optString("b").ifBlank { null },
                lossyWithoutRate = o.optInt("l", 0) != 0,
            )
        },
    )

    @Volatile
    private var file: File? = null

    @Volatile
    private var loaded = false

    fun init(context: Context) {
        file = File(context.filesDir, "remote_tags.json")
        entries.attachDisk(context, "remote_tags.db")
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching {
                val f = file
                entries.importIfNeeded(f) { onEntry ->
                    val src = f?.takeIf { it.isFile } ?: return@importIfNeeded false
                    com.music.bitchord.data.StreamJson.readRootEntries(src, onEntry)
                }
                entries.dropFile(f)
            }
            loaded = true
        }
    }

    /** The tags for [url] if they were read from this same version of the file. */
    fun get(url: String, stamp: Stamp): RemoteTags.Tags? {
        ensureLoaded()
        val slim = entries.slimOf(url) ?: return null
        // Read before bitrates were: a lossy file without one is read again,
        // since its bitrate decides whether it plays over YouTube.
        if (slim.lossyWithoutRate && stamp.size != null) return null
        if (!(slim.stamp == stamp || (stamp.size == null && stamp.modified == null))) return null
        return entries[url]?.tags
    }

    /** The file's size as last listed, for a bitrate before its tags are read. */
    fun sizeOf(url: String): Long? {
        ensureLoaded()
        return entries.slimOf(url)?.stamp?.size
    }

    /** BitChord Audio: the version of the file at [url] whose tags were last read. */
    fun stampOf(url: String): Stamp? {
        ensureLoaded()
        return entries.slimOf(url)?.stamp
    }

    /** BitChord Audio: the tags last read from [url], whatever version of the file they are of. */
    fun lastOf(url: String): RemoteTags.Tags? {
        ensureLoaded()
        return entries[url]?.tags
    }

    fun put(url: String, stamp: Stamp, tags: RemoteTags.Tags) {
        ensureLoaded()
        entries[url] = Entry(stamp, tags)
        tags.bitchordId?.let { byBitchordId?.put(it, url) }
    }

    /** BitChord Audio: the BITCHORD_ID read from the file at [url], if its tags have been read. */
    fun bitchordIdOf(url: String): String? {
        ensureLoaded()
        return entries.slimOf(url)?.bitchordId
    }

    /** BitChord Audio: BITCHORD_ID → the file's address, from the tags read; built on first use. */
    @Volatile private var byBitchordId: ConcurrentHashMap<String, String>? = null

    /** BitChord Audio: the address of the file tagged [id] (BITCHORD_ID), when its tags have been read. */
    fun urlOfBitchordId(id: String): String? {
        ensureLoaded()
        val map = byBitchordId ?: ConcurrentHashMap<String, String>().also { m ->
            entries.slimEntries().forEach { (url, sl) -> sl.bitchordId?.let { m[it] = url } }
            byBitchordId = m
        }
        return map[id]
    }

    /** Writes the store out; called once a batch of reads is done, not per file. */
    @Synchronized
    fun flush() {
        // In the database already, one by one.
        if (entries.onDisk) return
        val f = file ?: return
        runCatching { com.music.bitchord.data.StreamJson.writeRootEntries(f, entries.jsonEntries()) }
    }

    private fun json(t: RemoteTags.Tags) = JSONObject().apply {
        t.title?.let { put("title", it) }
        t.artist?.let { put("artist", it) }
        t.album?.let { put("album", it) }
        t.albumArtist?.let { put("albumArtist", it) }
        t.trackNumber?.let { put("track", it) }
        t.durationMs?.let { put("dur", it) }
        t.sampleRate?.let { put("rate", it) }
        t.bitDepth?.let { put("depth", it) }
        if (t.lossless) put("lossless", true)
        t.codec?.let { put("codec", it) }
        t.kbps?.let { put("kbps", it) }
        if (t.altTitles.isNotEmpty()) put("altTitles", JSONArray(t.altTitles))
        if (t.altArtists.isNotEmpty()) put("altArtists", JSONArray(t.altArtists))
        t.bitchordId?.let { put("bc", it) }
    }

    private fun JSONObject.str(k: String) = if (has(k) && !isNull(k)) getString(k) else null
    private fun JSONObject.int(k: String) = if (has(k)) getInt(k) else null
    private fun JSONObject.strings(k: String) =
        optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()

    private fun tagsFrom(o: JSONObject) = RemoteTags.Tags(
        title = o.str("title"),
        artist = o.str("artist"),
        album = o.str("album"),
        albumArtist = o.str("albumArtist"),
        trackNumber = o.int("track"),
        durationMs = if (o.has("dur")) o.getLong("dur") else null,
        sampleRate = o.int("rate"),
        bitDepth = o.int("depth"),
        lossless = o.optBoolean("lossless", false),
        kbps = o.int("kbps"),
        codec = o.str("codec"),
        altTitles = o.strings("altTitles"),
        altArtists = o.strings("altArtists"),
        bitchordId = o.str("bc"),
    )
}
