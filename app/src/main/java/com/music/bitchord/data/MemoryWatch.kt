package com.music.bitchord.data

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * BitChord Audio: how much memory the app holds, in the running log — the
 * crashes so far were the app running out of it, and this says how it got
 * there (steadily, or all at once, and with what loaded). When Android says
 * memory is short, the picture caches are let go of.
 */
object MemoryWatch {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + JobCost("MemoryWatch"))
    private var started = false

    fun usedMb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
    }

    fun maxMb(): Long = Runtime.getRuntime().maxMemory() / (1024 * 1024)

    fun line(): String {
        val native = android.os.Debug.getNativeHeapAllocatedSize() / (1024 * 1024)
        val library = runCatching { com.music.bitchord.data.webdav.WebDavRepository.count() }.getOrDefault(-1)
        return "memory: ${usedMb()} of ${maxMb()} MB used (native $native MB) · library $library songs · " +
            "liked ${LikedMusicCache.likedSongs.value.size}"
    }

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        lastApp = app
        TrackLog.d("BitChord", line() + " · large heap: " + ((app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).largeMemoryClass) + " MB")
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                scope.launch {
                    TrackLog.w("BitChord", "Android asks to free memory (level $level); ${line()}")
                    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) freeCaches(app)
                }
            }
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                scope.launch {
                    TrackLog.w("BitChord", "low memory; ${line()}")
                    freeCaches(app)
                }
            }
        })
        scope.launch {
            delay(5 * 60_000L)
            while (true) {
                runCatching { census(app) }
                delay(60 * 60_000L)
            }
        }
        scope.launch { runCatching { HeapCount.nightly(app) } }
        // BitChord Audio: when the night hours end (07:00 by default), what the night's work left
        // in memory is let go of, so the day starts light (a morning began at 400 MB of 512).
        scope.launch {
            var wasNight = BackgroundHours.hours()
            while (true) {
                delay(60_000)
                val night = BackgroundHours.hours()
                if (wasNight && !night) runCatching { afterNight(app) }
                wasNight = night
            }
        }
        scope.launch {
            var last = 0L
            // From the start, so the first minute (opening the app) is measured too.
            runCatching { lastTicks = HashMap(ticks()); lastAt = System.currentTimeMillis() }
            var allocated = allocatedMb()
            while (true) {
                delay(60_000)
                val used = usedMb()
                val nowAllocated = allocatedMb()
                val made = nowAllocated - allocated
                allocated = nowAllocated
                // Every minute while it grows fast or is high; else every ten.
                val high = used > maxMb() * 6 / 10
                if (high || used - last > 40 || System.currentTimeMillis() / 60_000 % 10 == 0L) {
                    TrackLog.d("BitChord", line() + " · $made MB allocated in the last minute")
                    last = used
                }
                if (used > maxMb() * 80 / 100) {
                    freeCaches(app)
                    // BitChord Audio: with a large heap Android lets the garbage grow up to the very
                    // limit (485–502 of 512 MB for four minutes). Collected now, in the background,
                    // and what is really in use said.
                    Runtime.getRuntime().gc()
                    delay(3_000)
                    TrackLog.d("BitChord", "after a collection: ${line()}")
                    // Still that much, so it is really held: by whom, at once.
                    if (usedMb() > maxMb() * 75 / 100 && System.currentTimeMillis() - censusAt > 10 * 60_000L) runCatching { census(app) }
                }
                runCatching { cpu() }
                runCatching { HeapCount.byDay(app) }
            }
        }
    }

    /** MB of objects made since the app started, as the runtime counts them. */
    private fun allocatedMb(): Long =
        (android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L) / (1024 * 1024)

    // ── CPU: which threads keep the phone busy (and hot) ──

    private var lastTicks = HashMap<String, Long>()
    private var lastAt = 0L
    private var lastStackSampleAt = 0L

    /** Ticks (1/100 s) each thread has run, by "tid name". */
    private fun ticks(): Map<String, Long> {
        val out = HashMap<String, Long>()
        java.io.File("/proc/self/task").listFiles()?.forEach { t ->
            val stat = runCatching { java.io.File(t, "stat").readText() }.getOrNull() ?: return@forEach
            val open = stat.indexOf('('); val close = stat.lastIndexOf(')')
            if (open < 0 || close < 0) return@forEach
            val name = stat.substring(open + 1, close)
            val f = stat.substring(close + 2).split(' ')
            // After ")": state(0) … utime(11) stime(12)
            val n = (f.getOrNull(11)?.toLongOrNull() ?: 0) + (f.getOrNull(12)?.toLongOrNull() ?: 0)
            out["${t.name} $name"] = n
        }
        return out
    }

    /**
     * Once a minute: if the app used more than a quarter of a core, log the busiest threads
     * from `/proc/self/task` (zero thread pauses). Only take a single stack snapshot when CPU
     * stays above 50% and at most once every 5 minutes — repeated `Thread.getAllStackTraces()`
     * suspends every ART thread (UI + audio) and caused periodic playback hiccups.
     */
    private fun cpu() {
        val now = System.currentTimeMillis()
        val cur = ticks()
        val prev = lastTicks; val since = now - lastAt
        lastTicks = HashMap(cur); lastAt = now
        if (prev.isEmpty() || since <= 0) return
        val delta = cur.mapNotNull { (k, v) -> prev[k]?.let { k to (v - it) } ?: (k to v) }.filter { it.second > 0 }
        val main = "${android.os.Process.myPid()} "
        runCatching { UseWatch.minute(delta.map { (k, v) -> (if (k.startsWith(main)) UseWatch.MAIN else k.substringAfter(' ')) to v * 10 }) }
        val total = delta.sumOf { it.second } * 10 // ms
        val pct = total * 100 / since
        if (pct < 25) return
        val top = delta.sortedByDescending { it.second }.take(5)
        val takeStacks = pct >= 50 && now - lastStackSampleAt >= 5 * 60_000L
        val stacks = if (takeStacks) {
            lastStackSampleAt = now
            runCatching { Thread.getAllStackTraces() }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }
        val lines = top.joinToString(" · ") { (k, v) ->
            val name = k.substringAfter(' ')
            val st = stacks.entries.firstOrNull { it.key.name.take(15) == name }?.value
            val where = st?.firstOrNull { it.className.startsWith("com.music.") }?.let { " @${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }.orEmpty()
            "$name ${v * 10 * 100 / since}%$where"
        }
        val screen = runCatching {
            (lastApp?.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive
        }.getOrNull()
        TrackLog.w("BitChord", "cpu: $pct% of a core in the last ${since / 1000}s (screen ${if (screen == true) "on" else "off"}${FrameWatch.name()?.let { ", $it" }.orEmpty()}) — $lines")
        if (takeStacks && stacks.isNotEmpty()) {
            stacks.forEach { (t, st) ->
                if (t == Thread.currentThread() || t.state != Thread.State.RUNNABLE) return@forEach
                val app = st.filter { it.className.startsWith("com.music.") }.take(6)
                if (app.isEmpty()) return@forEach
                val k = app.joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                TrackLog.w("BitChord", "cpu busy (${t.name}): $k")
            }
        }
    }

    @Volatile private var lastApp: Context? = null

    /**
     * BitChord Audio: where the memory goes — Android's own split (Java, native, pictures, code),
     * and the big lists the app keeps, each with a size estimated from a sample of its songs.
     * Five minutes after start, then every hour.
     */
    private fun census(context: Context) {
        censusAt = System.currentTimeMillis()
        val used = usedMb()
        val mi = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        fun stat(k: String) = (mi.getMemoryStat(k)?.toLongOrNull() ?: 0L) / 1024
        val pictures = runCatching { coil3.SingletonImageLoader.get(context).memoryCache?.size ?: 0L }.getOrDefault(0L) / (1024 * 1024)
        fun est(name: String, songs: Collection<com.music.bitchord.data.model.Song>): String {
            if (songs.isEmpty()) return "$name 0"
            val sample = songs.asSequence().take(300).toList()
            // A data class's text is about its strings; two bytes a character, plus objects.
            val per = sample.sumOf { it.toString().length * 2L + 400 } / sample.size
            return "$name ${songs.size} ≈ ${per * songs.size / (1024 * 1024)} MB"
        }
        val parts = listOf(
            runCatching { com.music.bitchord.data.webdav.WebDavRepository.held()?.let { est("library held", it) } ?: "library not held (${com.music.bitchord.data.webdav.WebDavRepository.count()} in the database)" }.getOrDefault("library ?"),
            runCatching { est("liked", LikedMusicCache.likedSongs.value) }.getOrDefault("liked ?"),
            runCatching {
                com.music.bitchord.data.sources.OwnFileMatcher.indexSize()?.let { (names, entries) ->
                    // A key string (~60 bytes) and a list slot per name, a reference per entry.
                    "matcher names $names ≈ ${(names * 120L + entries * 8L) / (1024 * 1024)} MB"
                } ?: "matcher names not held"
            }.getOrDefault("matcher ?"),
            runCatching { "catalog pages ${com.music.bitchord.data.catalog.CatalogStore.parsedKb()} KB of text" }.getOrDefault("catalog ?"),
            runCatching { est("local likes", LocalLikes.liked.value.values) }.getOrDefault("local likes ?"),
            runCatching { est("offline lists", OfflinePlaylists.playlists.value.flatMap { it.songs }) }.getOrDefault("offline lists ?"),
            runCatching { est("downloads", com.music.bitchord.download.Downloads.savedMetadataSongs()) }.getOrDefault("downloads ?"),
            runCatching { "key cache ${com.music.bitchord.data.sources.OwnFileMatcher.keyCacheSize()}" }.getOrDefault("key cache ?"),
            runCatching { "person memo ${com.music.bitchord.data.OwnLibrary.personMemoSize()}" }.getOrDefault("person memo ?"),
            runCatching { "link cache ${com.music.bitchord.data.library.LibraryLinks.cacheSize()}" }.getOrDefault("link cache ?"),
            runCatching {
                val (s, f, _) = LocalLikes.cacheCounts()
                "local seen/found $s/$f"
            }.getOrDefault("local seen/found ?"),
            runCatching { "audio checks ${com.music.bitchord.playback.smart.AudioCheck.verdictCount()}" }.getOrDefault("audio checks ?"),
            runCatching { "video syncs ${com.music.bitchord.playback.smart.VideoAligner.syncCount()}" }.getOrDefault("video syncs ?"),
            runCatching { "pCloud lists ${com.music.bitchord.data.webdav.PcloudApiBridge.listingCacheSize()}" }.getOrDefault("pCloud lists ?"),
        )
        TrackLog.d(
            "BitChord",
            "memory census: heap $used MB · Android: java ${stat("summary.java-heap")} MB, " +
                "native ${stat("summary.native-heap")} MB, pictures ${stat("summary.graphics")} MB, code ${stat("summary.code")} MB, " +
                "other ${stat("summary.private-other")} MB, total ${stat("summary.total-pss")} MB · picture cache $pictures MB · " +
                parts.joinToString(" · "),
        )
        runCatching { TrackLog.d("BitChord", "memory by region: " + outside()) }
    }

    @Volatile private var censusAt = 0L

    /** What the app holds outside Java's memory (sound, video, pictures, the link decoder), by what Android calls it. */
    private fun outside(): String {
        val sums = HashMap<String, Long>()
        var name = ""
        java.io.File("/proc/self/smaps").bufferedReader().use { r ->
            r.forEachLine { l ->
                if (l.startsWith("Pss:")) {
                    val kb = l.filter { it.isDigit() }.toLongOrNull() ?: 0L
                    if (kb > 0) sums.merge(name, kb, Long::plus)
                } else if (l.isNotEmpty() && (l[0].isDigit() || l[0] in 'a'..'f')) {
                    name = regionOf(l.split(' ', limit = 6).getOrNull(5)?.trim().orEmpty())
                }
            }
        }
        val all = sums.entries.sortedByDescending { it.value }
        return all.take(14).joinToString(" · ") { "${it.key} ${it.value / 1024} MB" } + " · the rest ${all.drop(14).sumOf { it.value } / 1024} MB"
    }

    /** A region of memory by its name in the system's list, those of a kind together. */
    internal fun regionOf(path: String): String = when {
        path.isEmpty() -> "without a name"
        "dalvik" in path -> "Java (" + path.substringAfter("dalvik-").trimEnd(']').substringBefore(" (").trim { it.isDigit() || it == ' ' } + ")"
        "scudo" in path || "malloc" in path || path == "[heap]" -> "native memory"
        "stack" in path -> "threads' stacks"
        "kgsl" in path || "mali" in path || "dmabuf" in path || "dma_heap" in path -> "graphics"
        "webview" in path.lowercase() || "chrom" in path.lowercase() || "TrichromeLib" in path -> "web pages"
        path.startsWith("[anon:") -> path.removePrefix("[anon:").removeSuffix("]").trimEnd { it.isDigit() || it == '-' || it == '_' }
        path.startsWith("/data/") && path.endsWith(".so") -> path.substringAfterLast('/')
        path.startsWith("/data/") -> "the app's files"
        path.endsWith(".so") -> "Android's libraries"
        else -> "Android's files"
    }

    private fun releaseSoftCaches() {
        runCatching { com.music.bitchord.data.sources.OwnFileMatcher.clearKeyCache() }
        runCatching { com.music.bitchord.data.sources.JapaneseReading.releaseMemory() }
        runCatching { com.music.bitchord.data.sources.AlbumVersionContext.releaseCache() }
        runCatching { com.music.bitchord.download.DownloadedCopies.releaseCaches() }
        runCatching { com.music.bitchord.data.OwnLibrary.clearPersonMemo() }
        runCatching { com.music.bitchord.data.library.LibraryLinks.clearCache() }
        runCatching { com.music.bitchord.data.webdav.PcloudApiBridge.clearListingCache() }
        runCatching { com.music.bitchord.data.webdav.PcloudAlbums.clearSearchCache() }
    }

    /** BitChord Audio: rebuildable heavy indexes released on pressure, room-making, and night end. */
    private fun releaseHeavyIndexes() {
        runCatching { com.music.bitchord.data.sources.OwnFileMatcher.releaseIndex() }
        runCatching { com.music.bitchord.data.OwnLibrary.releaseArtistIndex() }
        runCatching { com.music.bitchord.data.AlbumAppearances.releaseCache() }
        runCatching { com.music.bitchord.data.catalog.CatalogStore.releaseParsed() }
    }

    /** BitChord Audio: the night is over — caches emptied, heavy indexes dropped, a collection asked for. */
    private fun afterNight(context: Context) {
        val before = usedMb()
        runCatching { coil3.SingletonImageLoader.get(context).memoryCache?.clear() }
        releaseHeavyIndexes()
        releaseSoftCaches()
        Runtime.getRuntime().gc()
        HeapCount.sayLast(context)
        TrackLog.d("BitChord", "night over: caches emptied ($before → ${usedMb()} MB); ${line()}")
    }

    /** BitChord Audio: before a night job starts, room for it when the memory is already well used. */
    fun makeRoom() {
        val before = usedMb()
        if (before < maxMb() * 65 / 100) return
        lastApp?.let { runCatching { coil3.SingletonImageLoader.get(it).memoryCache?.clear() } }
        releaseHeavyIndexes()
        releaseSoftCaches()
        Runtime.getRuntime().gc()
        TrackLog.d("BitChord", "room made for the night's next job ($before → ${usedMb()} MB)")
    }

    private fun freeCaches(context: Context) {
        runCatching { coil3.SingletonImageLoader.get(context).memoryCache?.clear() }
        releaseHeavyIndexes()
        releaseSoftCaches()
        TrackLog.d("BitChord", "picture caches let go of; ${line()}")
    }
}
