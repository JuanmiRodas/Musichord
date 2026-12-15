package com.music.bitchord.data.lyrics

import com.music.bitchord.data.Http
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Shared plumbing for the lyric providers.
 *
 * They are all raced against each other by [LyricsRepository], so a provider
 * that hangs holds up the whole lookup. [LYRICS_TIMEOUT_SECONDS] is deliberately
 * far shorter than [Http]'s stream-oriented timeouts: a lyric that arrives
 * after the second chorus is of no use to anyone, and the fallbacks behind it
 * are the better answer.
 */
private const val LYRICS_TIMEOUT_SECONDS = 6L

internal const val LYRICS_AGENT = "BitChord (https://github.com/bitchord)"

val lyricsJson = Json { ignoreUnknownKeys = true; isLenient = true }

private val client by lazy {
    // Derived from the shared client, so the connection pool and DNS stay
    // common — only the deadline differs.
    Http.client.newBuilder()
        .callTimeout(LYRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(3, TimeUnit.SECONDS)
        .build()
}

// PaxSenix's authenticated routes often have to query an upstream catalogue
// before answering. Keep the fast deadline for the ordinary providers, but
// match PaxSenix's own client timeout here so valid requests are not discarded
// while its backend is still resolving a track.
private val authenticatedClient by lazy {
    client.newBuilder()
        .callTimeout(15, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()
}

/**
 * BitChord Audio: how each lyrics host last answered — an HTTP error or a
 * failure to connect — so a lookup's log line can say which sources are
 * broken rather than just "not found". Kept per host, newest wins.
 */
object LyricsHealth {
    private val last = java.util.concurrent.ConcurrentHashMap<String, String>()

    // BitChord Audio: a host that keeps failing (gone, refusing, paid, timing out) is left out
    // of lookups for a few days, then tried again once — not asked at every song.
    private const val FAILS_TO_REST = 6
    private const val REST_MS = 3L * 24 * 60 * 60 * 1000
    private val streak = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val restUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Where the resting hosts are kept across runs (the app's files). */
    @Volatile var dir: java.io.File? = null
        set(value) {
            field = value
            runCatching {
                java.io.File(value ?: return, FILE).takeIf { it.isFile }?.readLines()?.forEach { line ->
                    val (h, t) = line.split('\t').takeIf { it.size == 2 } ?: return@forEach
                    t.toLongOrNull()?.let { restUntil[h] = it }
                }
            }
        }
    private const val FILE = "lyrics_hosts_resting.txt"

    private fun hostOf(url: String): String? = runCatching { java.net.URI(url).host }.getOrNull()

    /** Whether [url]'s host is resting: not asked now. */
    fun resting(url: String): Boolean {
        val host = hostOf(url) ?: return false
        val until = restUntil[host] ?: return false
        if (System.currentTimeMillis() < until) return true
        restUntil.remove(host)
        save()
        return false
    }

    private fun save() {
        val d = dir ?: return
        runCatching { java.io.File(d, FILE).writeText(restUntil.entries.joinToString("\n") { "${it.key}\t${it.value}" }) }
    }

    /** Hosts left out for now. */
    fun restingHosts(): List<String> = restUntil.filterValues { it > System.currentTimeMillis() }.keys.sorted()

    fun note(url: String, outcome: String) {
        val host = hostOf(url) ?: return
        last[host] = outcome
        // A 404 is "no lyrics for this song" at most of these: not a broken host.
        if (outcome == "ok" || outcome == "HTTP 404") {
            streak.remove(host)
            return
        }
        val n = (streak[host] ?: 0) + 1
        if (n >= FAILS_TO_REST) {
            streak.remove(host)
            restUntil[host] = System.currentTimeMillis() + REST_MS
            save()
        } else {
            streak[host] = n
        }
    }

    /** Hosts whose last answer was a failure, as "host: outcome". */
    fun failures(): List<String> = last.entries.filter { it.value != "ok" }.map { "${it.key}: ${it.value}" }.sorted()
}

private inline fun <T> noting(url: String, block: () -> T?): T? = try {
    if (LyricsHealth.resting(url)) null else block()
} catch (e: Exception) {
    LyricsHealth.note(url, e.javaClass.simpleName)
    null
}

private fun okhttp3.Response.bodyNoting(url: String): String? {
    LyricsHealth.note(url, if (isSuccessful) "ok" else "HTTP $code")
    return if (isSuccessful) body?.string() else null
}

/** Body of a successful GET, or null for any failure at all. */
internal fun lyricsGet(url: String): String? = noting(url) {
    val request = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json")
        .build()
    client.newCall(request).execute().use { response -> response.bodyNoting(url) }
}

/** Body of an authenticated provider GET without service-specific browser headers. */
internal fun lyricsGetBearer(url: String, bearer: String): String? = noting(url) {
    if (bearer.isBlank()) return null
    val request = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json, text/plain, */*")
        .header("Authorization", "Bearer $bearer")
        .build()
    authenticatedClient.newCall(request).execute().use { response ->
        response.bodyNoting(url)
    }
}

/**
 * [lyricsGet], with a bearer token and the headers Apple's own web player
 * sends alongside one — `amp-api.music.apple.com` answers a token with no
 * `Origin` at all the same way it answers a wrong one, with a 403.
 */
internal fun lyricsGetAuthorized(url: String, bearer: String): String? = noting(url) {
    val request = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $bearer")
        .header("Origin", "https://music.apple.com")
        .header("Referer", "https://music.apple.com/")
        .build()
    client.newCall(request).execute().use { response ->
        response.bodyNoting(url)
    }
}


/** A browser's agent, for the Japanese lyrics sites that serve one their pages. */
internal const val BROWSER_AGENT =
    "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

/** BitChord Audio: [lyricsGet] with headers of the caller's (a Referer, an agent). */
internal fun lyricsGetWith(url: String, headers: Map<String, String>): String? = noting(url) {
    val builder = Request.Builder().url(url).header("User-Agent", LYRICS_AGENT)
    headers.forEach { (k, v) -> builder.header(k, v) }
    client.newCall(builder.build()).execute().use { response ->
        response.bodyNoting(url)
    }
}
