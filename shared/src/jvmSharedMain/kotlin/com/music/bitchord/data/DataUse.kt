package com.music.bitchord.data

import okhttp3.Interceptor
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder

/** BitChord Audio: the data received from each service, for the log. By service only, never the address. */
object DataUse {

    class Used(val service: String, val bytes: Long, val requests: Long)

    private class Tally {
        val bytes = LongAdder()
        val requests = LongAdder()
    }

    private val tallies = ConcurrentHashMap<String, Tally>()
    private val all = LongAdder()

    /** Bytes received since the app started, over the connections counted here. */
    fun total(): Long = all.sum()

    /** What each service sent since the last call, the most first. */
    fun take(): List<Used> = tallies.mapNotNull { (service, t) ->
        val bytes = t.bytes.sumThenReset()
        val requests = t.requests.sumThenReset()
        if (requests > 0 || bytes > 0) Used(service, bytes, requests) else null
    }.sortedByDescending { it.bytes }

    /** A network interceptor: it sees what comes down the line, not what a cache answers. */
    val interceptor = Interceptor { chain ->
        val response = chain.proceed(chain.request())
        val tally = tallies.getOrPut(serviceOf(chain.request().url.host)) { Tally() }
        tally.requests.increment()
        // A connection handed over (a web socket) has no body to count.
        if (response.code == 101) return@Interceptor response
        val body = response.body
        val counted = object : ForwardingSource(body.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                if (read > 0) {
                    tally.bytes.add(read)
                    all.add(read)
                }
                return read
            }
        }.buffer()
        response.newBuilder().body(object : ResponseBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun source() = counted
        }).build()
    }

    private val SERVICES = listOf(
        "googlevideo.com" to "YouTube audio and video",
        "ytimg.com" to "YouTube pictures",
        "ggpht.com" to "YouTube pictures",
        "googleusercontent.com" to "YouTube pictures",
        "youtube.com" to "YouTube",
        "youtubei.googleapis.com" to "YouTube",
        "pcloud.com" to "pCloud",
        "pcloud.link" to "pCloud",
        "saavn.com" to "JioSaavn",
        "saavncdn.com" to "JioSaavn",
        "scdn.co" to "Spotify",
        "spotifycdn.com" to "Spotify",
        "spotify.com" to "Spotify",
        "mzstatic.com" to "Apple",
        "apple.com" to "Apple",
        "github.com" to "GitHub",
        "githubusercontent.com" to "GitHub",
    )

    fun serviceOf(host: String): String {
        val h = host.lowercase()
        SERVICES.firstOrNull { (end, _) -> h == end || h.endsWith(".$end") }?.let { return it.second }
        if (h.none { it in 'a'..'z' } || ':' in h || '.' !in h) return "an own server"
        val parts = h.split('.')
        // "co.uk", "com.br": the name is the part before.
        val keep = if (parts.size > 2 && parts.last().length == 2 && parts[parts.size - 2].length <= 3) 3 else 2
        return parts.takeLast(keep).joinToString(".")
    }
}
