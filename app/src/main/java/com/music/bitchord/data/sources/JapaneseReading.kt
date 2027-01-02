package com.music.bitchord.data.sources

import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BitChord Audio: how a Japanese title sounds, in romaji — "暁の車" →
 * "akatsukinokuruma" — so it meets the same song filed as "Akatsuki no
 * Kuruma".
 *
 * Kanji have no reading by rule, so a dictionary gives it (Kuromoji, the
 * IPADIC readings); the kana that come out go through the app's own Hepburn
 * ([TrackMatcher.romajiOf]). The dictionary takes a moment and some memory to
 * load, so what it reads is kept on the phone ([ReadingStore]) and it is only
 * loaded for a name never read before, and let go of when it has been idle.
 * The very first time it loads in the background; until then nothing is read
 * and the other ways of matching carry on.
 *
 * [soundKey] then folds the spellings romaji goes by — long vowels written or
 * not (Shinkokyu / Shinkokyuu, Toukyou / Tokyo), "wo"/"o", "he"/"e",
 * "ha"/"wa" particles, Hepburn and Kunrei (shi/si, tsu/tu, ji/zi) — so either
 * side's way of writing lands on the same key.
 */
object JapaneseReading {

    @Volatile
    private var tokenizer: com.atilika.kuromoji.ipadic.Tokenizer? = null
    private val starting = AtomicBoolean(false)
    private val cache = ConcurrentHashMap<String, String>()

    /** The rest are a moment away, in [store]. */
    private const val KEPT_IN_MEMORY = 2_000

    private val JAPANESE = Regex("[\\u3040-\\u30ff\\u4e00-\\u9fff]")

    fun isJapanese(text: String): Boolean = JAPANESE.containsMatchIn(text)

    @Volatile private var store: ReadingStore? = null

    /** The dictionary was loaded some time: what it read is kept, and it comes back when a new name needs it. */
    @Volatile private var known = false

    fun init(context: android.content.Context) {
        if (store != null) return
        store = ReadingStore(context).also { if (it.filled) known = true }
    }

    /** Whether names can be read: the dictionary is in, or what it read is and it comes when needed. */
    val ready: Boolean get() = known

    /** Raised each time a name went unread for want of the dictionary: what was worked out meanwhile isn't to be kept. */
    private val unread = java.util.concurrent.atomic.AtomicInteger()

    /** [work]'s answer, and whether every name it asked for could be read (so it can be kept). */
    fun <T> reading(work: () -> T): Pair<T, Boolean> {
        val before = unread.get()
        val answer = work()
        return answer to (ready && unread.get() == before)
    }

    /** Has names readable from here on: loads the dictionary if it never was. Not on the main thread. */
    fun prepare(): Boolean = ready || tokenizerNow() != null

    /** The dictionary for a name that isn't kept: waited for, but not on the main thread nor the first time. */
    private fun dictionary(): com.atilika.kuromoji.ipadic.Tokenizer? {
        if (tokenizer != null || known && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) return tokenizerNow()
        warmUp()
        unread.incrementAndGet()
        return null
    }

    private val idle = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    @Volatile private var usedAt = 0L
    @Volatile private var idleJob: kotlinx.coroutines.Job? = null
    // BitChord Audio: ReadingStore persists every reading ever seen, so Kuromoji can drop sooner (~32 MB).
    private const val IDLE_MS = 3 * 60_000L

    /** Lets go of the dictionary once nothing has been read in it for a while. */
    private fun letGoWhenIdle() {
        // Without the store (nothing kept) it stays.
        if (store == null) return
        idleJob?.cancel()
        idleJob = idle.launch {
            while (true) {
                kotlinx.coroutines.delay(IDLE_MS / 2)
                if (tokenizer == null) return@launch
                if (System.currentTimeMillis() - usedAt < IDLE_MS) continue
                synchronized(this@JapaneseReading) {
                    if (tokenizer == null || System.currentTimeMillis() - usedAt < IDLE_MS) return@synchronized
                    tokenizer = null
                    starting.set(false)
                    com.music.bitchord.data.TrackLog.d("BitChord", "Japanese dictionary let go of: no new name to read in ${IDLE_MS / 60_000} min")
                }
                if (tokenizer == null) return@launch
            }
        }
    }

    /** BitChord Audio: drops in-memory reading caches and (when persisted on disk) the ~32 MB Kuromoji dictionary. */
    fun releaseMemory() {
        cache.clear()
        wordsCache.clear()
        soundMemo.clear()
        if (store == null) return
        synchronized(this) {
            idleJob?.cancel()
            idleJob = null
            if (tokenizer != null) {
                tokenizer = null
                starting.set(false)
                com.music.bitchord.data.TrackLog.d("BitChord", "Japanese dictionary released under memory pressure")
            }
        }
    }

    /** Loads the dictionary in the background, once. */
    fun warmUp() {
        if (tokenizer != null || !starting.compareAndSet(false, true)) return
        Thread {
            // Through the one that waits: asked for from two places at once, it was loaded twice (40 MB each).
            if (tokenizerNow() == null) starting.set(false)
        }.apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            name = "kanji-readings"
        }.start()
    }

    /** The tokenizer, loading it here and now if the background load hasn't finished. Not on the main thread. */
    @Synchronized
    fun tokenizerNow(): com.atilika.kuromoji.ipadic.Tokenizer? {
        usedAt = System.currentTimeMillis()
        tokenizer?.let { return it }
        return runCatching { com.atilika.kuromoji.ipadic.Tokenizer() }.getOrNull()?.also {
            tokenizer = it
            known = true
            letGoWhenIdle()
            com.music.bitchord.data.TrackLog.d("BitChord", "Japanese dictionary loaded in ${System.currentTimeMillis() - usedAt} ms")
        }
    }

    /** A Japanese name as romaji words — 森川美穂 → {morikawa, miho} — or null. */
    fun romajiWords(text: String): Set<String>? {
        if (!isJapanese(text)) return null
        wordsCache[text]?.let { return it.ifEmpty { null } }
        if (wordsCache.size > KEPT_IN_MEMORY) wordsCache.clear()
        store?.get(text, ReadingStore.Kind.WORDS)?.let { kept ->
            return kept.split(' ').filterTo(LinkedHashSet()) { it.isNotEmpty() }.also { wordsCache[text] = it }.ifEmpty { null }
        }
        val t = dictionary() ?: return null
        return wordsOf(t, text).also {
            wordsCache[text] = it.orEmpty()
            store?.put(text, ReadingStore.Kind.WORDS, it.orEmpty().joinToString(" "))
        }
    }

    /** Names read once: an artist page weighs every liked song's credit against it. */
    private val wordsCache = ConcurrentHashMap<String, Set<String>>()

    private fun wordsOf(t: com.atilika.kuromoji.ipadic.Tokenizer, text: String): Set<String>? {
        return runCatching {
            t.tokenize(text).mapNotNull { tok ->
                val r = tok.reading?.takeIf { it.isNotBlank() && it != "*" } ?: tok.surface
                TrackMatcher.romajiOf(r).lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }.takeIf { it.isNotEmpty() }
            }.toSet()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** [text] in romaji, or null while the dictionary isn't loaded. */
    fun romaji(text: String): String? {
        if (!isJapanese(text)) return text
        cache[text]?.let { return it }
        if (cache.size > KEPT_IN_MEMORY) cache.clear()
        store?.get(text, ReadingStore.Kind.ROMAJI)?.let { cache[text] = it; return it }
        val t = dictionary() ?: return null
        val kana = runCatching {
            t.tokenize(text).joinToString("") { tok ->
                tok.reading?.takeIf { it.isNotBlank() && it != "*" } ?: tok.surface
            }
        }.getOrNull() ?: return TrackMatcher.romajiOf(text)
        return TrackMatcher.romajiOf(kana).also {
            cache[text] = it
            store?.put(text, ReadingStore.Kind.ROMAJI, it)
        }
    }

    /**
     * The words of [text] that sound like [key] (a [soundKey]) — "僕が死のうと思ったのは"
     * out of a lyric line "僕が死のうと思ったのは まだ僕が十三だった頃" for the
     * key of "Boku ga Shinou to Omotta no Wa" — so a title can be read off the
     * song's own words, in the characters they are written with. Null when no
     * run of whole words sounds like it, or the dictionary isn't loaded.
     */
    fun spanSounding(text: String, key: String): String? {
        if (key.length < 4 || !isJapanese(text)) return null
        val t = dictionary() ?: return null
        val tokens = runCatching { t.tokenize(text) }.getOrNull() ?: return null
        val readings = tokens.map { tok ->
            TrackMatcher.romajiOf(tok.reading?.takeIf { it.isNotBlank() && it != "*" } ?: tok.surface)
        }
        for (i in tokens.indices) {
            if (tokens[i].surface.isBlank()) continue
            val sound = StringBuilder()
            val surface = StringBuilder()
            for (j in i until tokens.size) {
                sound.append(readings[j])
                surface.append(tokens[j].surface)
                val k = soundKey(sound.toString())
                if (k == key) {
                    return surface.toString().trim().takeIf { it.length >= 2 && isJapanese(it) }
                }
                if (k.length > key.length + 2 || !key.startsWith(k.take(maxOf(0, k.length - 2)))) break
            }
        }
        return null
    }

    // Consonant spellings first (Hepburn → Kunrei), then vowels and particles:
    // folded the other way round, "sha" lost its h to the "ha" rule before it
    // could become "sya", and Jitensha no longer met Jitensya.
    private val FOLDS = listOf(
        "tsu" to "tu", "shi" to "si", "chi" to "ti", "sha" to "sya", "shu" to "syu", "sho" to "syo",
        "sh" to "sy", "ja" to "zya", "ju" to "zyu", "jo" to "zyo", "ji" to "zi", "fu" to "hu",
        "ou" to "o", "oo" to "o", "uu" to "u", "ii" to "i", "aa" to "a", "ee" to "e",
        "wo" to "o", "he" to "e", "ha" to "a", "wa" to "a",
    )

    /** Letters and digits of the romaji, with its spelling variants folded together. */
    fun soundKey(romaji: String): String {
        soundMemo[romaji]?.let { return it }
        if (soundMemo.size > 3_000) soundMemo.clear()
        return soundKeyOf(romaji).also { soundMemo[romaji] = it }
    }

    private val soundMemo = ConcurrentHashMap<String, String>()
    private val MARKS = Regex("\\p{M}+")

    private fun soundKeyOf(romaji: String): String {
        var s = java.text.Normalizer.normalize(romaji, java.text.Normalizer.Form.NFKD)
            .replace(MARKS, "")
            .lowercase(Locale.ROOT)
            .filter { it in 'a'..'z' || it in '0'..'9' }
        for ((a, b) in FOLDS) s = s.replace(a, b)
        return s
    }
}
