package com.music.bitchord.data.lyrics

import com.music.bitchord.data.Http
import com.music.bitchord.data.text.NameText
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * Lightweight, on-demand lyric translation.
 *
 * Translation models are deliberately not installed on the device. A model for
 * every app language would cost tens of megabytes each; translated lyric text
 * is normally only a few kilobytes. Requests are batched and the compact result
 * is kept in a bounded cache under [Context.getCacheDir], so Android may reclaim
 * it and the feature can never grow without limit.
 */
object LyricsTranslation {
    sealed interface Result {
        data class Translated(
            val lines: List<LyricLine>,
            val sourceLanguage: String,
            val fromCache: Boolean,
        ) : Result

        data class SameLanguage(val language: String) : Result
        data object Unavailable : Result
    }

    sealed interface RomanizationResult {
        data class Romanized(
            val lines: List<LyricLine>,
            val sourceLanguage: String,
            val fromCache: Boolean,
        ) : RomanizationResult

        data object AlreadyRomanized : RomanizationResult
        data object Unavailable : RomanizationResult
    }

    private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"
    private const val INPUT_TOOLS_ENDPOINT = "https://inputtools.google.com/request"
    // Version 3 invalidates answers cached before the Latin-script retry existed;
    // otherwise a song that once came back untranslated would never take the
    // repaired path after the app is updated.
    private const val CACHE_VERSION = 4
    private const val CACHE_DIRECTORY = "lyrics_translation_v3"
    // BitChord Audio: translations are kept, not cached — on the phone (its files, which Android
    // doesn't clear) and in pCloud ([mirror]), so a song is never translated twice. 2 MB used to
    // be the limit, which let go of the oldest after a few dozen songs; this is only a safety net
    // (a translated song is a few KB).
    private const val MAX_CACHE_BYTES = 256L * 1024L * 1024L
    private const val MAX_BATCH_CHARS = 3_500
    private const val MAX_PARALLEL_REQUESTS = 2
    private val NON_LATIN_TEXT = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{IsCyrillic}\\p{IsArabic}\\p{IsThai}]")
    // Input Tools changes ASCII digits to the destination script, so match the
    // private-use wrapper rather than assuming the counter remains ASCII.
    // Either private-use character closes it: a Chinese answer (zh-CN, zh-TW)
    // comes back with the closing U+E001 turned into a second U+E000, and a
    // marker that never closed left the whole song as one part, so every
    // translation into Chinese came back Unavailable.
    private val markerRegex = Regex("\\uE000[^\\uE000\\uE001]*[\\uE000\\uE001]")

    /** A batch's answer, cut back into one string per line it was sent. */
    internal fun splitMarked(body: String): List<String> = body.split(markerRegex).map(String::trim)
    private val json = Json { ignoreUnknownKeys = true }
    private val diskMutex = Mutex()
    private val memory = object {
        private val entries = object : LinkedHashMap<String, CachedTranslation>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, CachedTranslation>) = size > 12
        }

        @Synchronized fun get(key: String): CachedTranslation? = entries[key]

        @Synchronized fun put(key: String, value: CachedTranslation) {
            entries[key] = value
        }
    }

    /**
     * Where translated lyrics are kept between runs — the phone's cache
     * directory, the desktop's media cache. Null keeps them in memory only.
     */
    @Volatile
    var cacheDir: File? = null

    /**
     * BitChord Audio: a second home for the kept translations (pCloud on the phone): asked
     * when this device hasn't one, and given each new one. Null: this device's copy only.
     */
    interface Mirror {
        /** Fetches [name] into [into]; false if it isn't there (or can't be reached). */
        suspend fun fetch(name: String, into: File): Boolean
        /** Keeps [file] there as [name]. */
        suspend fun send(name: String, file: File)
    }

    @Volatile
    var mirror: Mirror? = null

    private val mirrorScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO + com.music.bitchord.data.JobCost("LyricsTranslation"))

    /** Where the kept translations are, for the mirror's catch-up. */
    fun keptDirectory(): File? = cacheDir?.let { File(it, CACHE_DIRECTORY) }
    private val client by lazy {
        Http.client.newBuilder()
            .callTimeout(12, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @Serializable
    private data class CachedTranslation(
        val version: Int = CACHE_VERSION,
        val sourceLanguage: String,
        val targetLanguage: String,
        val texts: List<String>,
    )

    private data class TextSlot(
        val lineIndex: Int,
        val background: Boolean,
        val text: String,
        val sectionHeader: Boolean,
    )

    private data class Batch(
        val slots: List<TextSlot>,
        val payload: String,
    )

    private data class BatchAnswer(
        val translations: List<String>,
        val sourceLanguage: String,
        val sourceWeight: Int,
    )

    suspend fun translate(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
    ): Result {
        // Sent as given rather than reduced to a base language: zh-CN and
        // zh-TW are the same language in two scripts, and canonicalising either
        // to "zh" hands back Simplified whichever one was asked for. The
        // narrowing is still done, but only where it belongs — in
        // [sameLanguage], which is asking a different question.
        val target = targetLanguageTag.trim()
        if (target.isBlank() || lines.isEmpty()) return Result.Unavailable

        val slots = flatten(lines)
        if (slots.isEmpty()) return Result.Unavailable
        val cacheKey = cacheKey(trackId, target, slots)
        // BitChord Audio: kept by the lines alone too, so the same lyrics on another copy of
        // the song (its download, your file, the YouTube row) are not translated again.
        val linesKey = cacheKey("", target, slots)
        val cached = memory.get(cacheKey) ?: memory.get(linesKey)
            ?: readCache(cacheKey)?.also { memory.put(cacheKey, it) }
            ?: readCache(linesKey)?.also { memory.put(linesKey, it) }
        if (cached != null && cached.version == CACHE_VERSION && cached.texts.size == slots.size) {
            return if (sameLanguage(cached.sourceLanguage, target)) {
                Result.SameLanguage(cached.sourceLanguage)
            } else {
                Result.Translated(
                    lines = lineTimed(rebuild(lines, slots, cached.texts)),
                    sourceLanguage = cached.sourceLanguage,
                    fromCache = true,
                )
            }
        }

        val batches = batches(slots)
        val answers = coroutineScope {
            // Two short requests at a time keeps a long lyric fast without
            // competing with playback for every connection in the pool.
            batches.chunked(MAX_PARALLEL_REQUESTS).flatMap { group ->
                group.map { batch -> async { requestBatch(batch, target) } }.awaitAll()
            }
        }
        if (answers.any { it == null }) return Result.Unavailable
        val complete = answers.filterNotNull()
        val source = complete
            .groupBy { canonicalLanguage(it.sourceLanguage) }
            .maxByOrNull { (_, values) -> values.sumOf { it.sourceWeight } }
            ?.key
            .orEmpty()
        if (source.isBlank()) return Result.Unavailable

        var translated = complete.flatMap { it.translations }
        if (translated.size != slots.size) return Result.Unavailable

        // Google's ordinary auto-detection understands many Latin-script
        // Hindi/Urdu/Punjabi lyrics, but its NMT occasionally returns whole
        // phrases unchanged ("tera hone laga hoon" is a common example). If a
        // sizeable part of a Latin-script source survived untouched, use
        // Google's Input Tools to restore the detected language's native script
        // and translate that. Keep the first answer unless the retry actually
        // transforms more of the song, so names and genuinely bilingual lyrics
        // do not get worse merely because they contain Latin text.
        if (
            !sameLanguage(source, target) &&
            predominantlyLatin(slots) &&
            unchangedWeight(slots, translated) * 3 >= slots.sumOf { it.text.length }
        ) {
            val retried = retryRomanizedTranslation(batches, source, target)
            if (
                retried != null &&
                retried.size == slots.size &&
                unchangedWeight(slots, retried) < unchangedWeight(slots, translated)
            ) {
                translated = retried
            }
        }
        // BitChord Audio: lines that came back as they went (Japanese left in Japanese — a
        // batch Google read as mixed, a marker it skipped) are asked again on their own,
        // through the translators that take a list of lines.
        if (!sameLanguage(source, target)) {
            val left = slots.indices.filter { i ->
                translated[i].trim() == slots[i].text.trim() && NON_LATIN_TEXT.containsMatchIn(slots[i].text)
            }
            if (left.isNotEmpty()) {
                val texts = left.map { slots[it].text }
                val again = MicrosoftTranslator.translate(texts, target, source)?.first
                    ?: FallbackTranslators.translate(texts, target)?.first
                if (again != null && again.size == left.size) {
                    val fixed = translated.toMutableList()
                    left.forEachIndexed { k, i -> if (again[k].isNotBlank()) fixed[i] = again[k] }
                    translated = fixed
                }
                com.music.bitchord.data.TrackLog.d("LyricsTranslation", "translation: ${left.size} line(s) came back untranslated; asked again (${if (again != null) "done" else "failed"})")
            }
        }
        val entry = CachedTranslation(
            sourceLanguage = source,
            targetLanguage = target,
            texts = translated,
        )
        memory.put(cacheKey, entry)
        memory.put(linesKey, entry)
        writeCache(linesKey, entry)

        return if (sameLanguage(source, target)) {
            Result.SameLanguage(source)
        } else {
            Result.Translated(
                lines = lineTimed(rebuild(lines, slots, translated)),
                sourceLanguage = source,
                fromCache = false,
            )
        }
    }

    /**
     * BitChord Audio: a romanizer on the device, asked first — the app sets
     * one for Japanese (read as words from a dictionary). It gets every text
     * of the lyrics and answers with each in romaji, or null to leave them to
     * the web romanizer below.
     */
    @Volatile
    var localRomanizer: ((List<String>) -> List<String>?)? = null

    /** BitChord Audio: a word-timed line's romaji as timed words (set by the app). */
    @Volatile var localTimedRomanizer: ((LyricLine) -> List<LyricWord>?)? = null

    suspend fun romanize(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
    ): RomanizationResult {
        if (lines.isEmpty()) return RomanizationResult.Unavailable
        val slots = flatten(lines)
        if (slots.isEmpty()) return RomanizationResult.Unavailable
        if (!hasNonLatinLetters(slots)) return RomanizationResult.AlreadyRomanized
        // BitChord Audio: the source's own romaji (NetEase, UtaTen) beats any made here.
        ProvidedRomaji.forLines(slots.map { it.text })?.let { texts ->
            return RomanizationResult.Romanized(lines = rebuild(lines, slots, texts), sourceLanguage = "ja", fromCache = false)
        }
        // BitChord Audio: most of it from the source, the few lines it lacks read here.
        ProvidedRomaji.partial(slots.map { it.text })?.let { some ->
            val local = localRomanizer
            val missingAt = some.indices.filter { some[it] == null }
            // Read with the whole song, so lines of kanji alone are still taken for Japanese.
            val filled = if (missingAt.isEmpty()) emptyList() else local?.let { f ->
                withContext(Dispatchers.Default) { runCatching { f(slots.map { it.text }) }.getOrNull() }
                    ?.takeIf { it.size == slots.size }?.let { all -> missingAt.map { all[it] } }
            }
            if (missingAt.isEmpty() || (filled != null && filled.size == missingAt.size)) {
                val texts = some.toMutableList()
                missingAt.forEachIndexed { k, i -> texts[i] = filled!![k] }
                return RomanizationResult.Romanized(lines = rebuild(lines, slots, texts.map { it!! }), sourceLanguage = "ja", fromCache = false)
            }
        }
        localRomanizer?.let { local ->
            val texts = withContext(Dispatchers.Default) { runCatching { local(slots.map { it.text }) }.getOrNull() }
            if (texts != null && texts.size == slots.size) {
                val timed = localTimedRomanizer
                return RomanizationResult.Romanized(
                    // BitChord Audio: word-timed lines get romaji words timed by
                    // the Japanese they read, rather than a projected sweep.
                    lines = rebuild(lines, slots, texts).mapIndexed { i, r ->
                        val words = timed?.let { f -> runCatching { f(lines[i]) }.getOrNull() }
                        val fits = words != null && lines[i].isWordSynced &&
                            words.joinToString("") { it.text }.replace(" ", "") == r.text.replace(" ", "")
                        if (fits) r.copy(words = words!!, timingSource = null) else r
                    },
                    sourceLanguage = "ja",
                    fromCache = false,
                )
            }
        }

        // Romanization always ends in Latin script. The translation destination
        // is still sent as `tl` because the web endpoint requires it, but it is
        // deliberately excluded from this cache key: changing "translate to"
        // cannot change how the source language is pronounced.
        val cacheKey = cacheKey(trackId, "romanize-jp3", slots) // BitChord Audio: -jp2: romaji made before Chinese forms were read as Japanese are made again.
        val linesKey = cacheKey("", "romanize-jp3", slots)
        val cached = memory.get(cacheKey) ?: memory.get(linesKey)
            ?: readCache(cacheKey)?.also { memory.put(cacheKey, it) }
            ?: readCache(linesKey)?.also { memory.put(linesKey, it) }
        if (cached != null && cached.version == CACHE_VERSION && cached.texts.size == slots.size) {
            return RomanizationResult.Romanized(
                lines = rebuild(lines, slots, cached.texts),
                sourceLanguage = cached.sourceLanguage,
                fromCache = true,
            )
        }

        val target = targetLanguageTag.trim().ifBlank { "en" }
        val batches = batches(slots)
        val answers = coroutineScope {
            batches.chunked(MAX_PARALLEL_REQUESTS).flatMap { group ->
                group.map { batch -> async { requestRomanizationBatch(batch, target) } }.awaitAll()
            }
        }
        if (answers.any { it == null }) return RomanizationResult.Unavailable
        val complete = answers.filterNotNull()
        val source = complete
            .groupBy { canonicalLanguage(it.sourceLanguage) }
            .maxByOrNull { (_, values) -> values.sumOf { it.sourceWeight } }
            ?.key
            .orEmpty()
        val romanized = complete.flatMap { it.translations }
        if (source.isBlank() || romanized.size != slots.size) return RomanizationResult.Unavailable
        if (unchangedWeight(slots, romanized) == slots.sumOf { it.text.length }) {
            // Non-Latin input reached this point, so an unchanged response is
            // an unsupported/failed romanization rather than an already-Latin
            // lyric. The fast all-Latin check above handles the real no-op case.
            return RomanizationResult.Unavailable
        }

        val entry = CachedTranslation(
            sourceLanguage = source,
            targetLanguage = "Latn",
            texts = romanized,
        )
        memory.put(cacheKey, entry)
        memory.put(linesKey, entry)
        writeCache(linesKey, entry)
        return RomanizationResult.Romanized(
            lines = rebuild(lines, slots, romanized),
            sourceLanguage = source,
            fromCache = false,
        )
    }

    private val INNER_SPACE = Regex("""(?<=[\p{IsHan}\p{IsHiragana}\p{IsKatakana}ー々])[\s\u00A0\u2000-\u200B\u3000\uFEFF]+(?=[\p{IsHan}\p{IsHiragana}\p{IsKatakana}ー々])""")

    /** BitChord Audio: spaces between two Japanese (or Chinese) characters taken out. */
    private fun closeUp(text: String): String = text.replace(INNER_SPACE, "")

    private fun flatten(lines: List<LyricLine>): List<TextSlot> = buildList {
        lines.forEachIndexed { index, line ->
            if (line.text.isNotBlank()) {
                val header = Genius.isSectionHeader(line.text)
                add(
                    TextSlot(
                        lineIndex = index,
                        background = false,
                        // BitChord Audio: a syllable-timed line spaced character by
                        // character ("現 在 か ら 続 く") came back untranslated, and
                        // showed as Japanese in the translation: closed up first.
                        text = closeUp(if (header) line.text.removePrefix("[").removeSuffix("]").trim() else line.text),
                        sectionHeader = header,
                    ),
                )
            }
            line.background?.takeIf { it.text.isNotBlank() }?.let { background ->
                add(TextSlot(index, background = true, closeUp(background.text), sectionHeader = false))
            }
        }
    }

    private fun batches(slots: List<TextSlot>): List<Batch> {
        val result = mutableListOf<Batch>()
        var current = mutableListOf<TextSlot>()
        var length = 0

        fun flush() {
            if (current.isEmpty()) return
            result += Batch(current.toList(), payload(current))
            current = mutableListOf()
            length = 0
        }

        slots.forEach { slot ->
            val added = slot.text.length + if (current.isEmpty()) 0 else 8
            if (current.isNotEmpty() && length + added > MAX_BATCH_CHARS) flush()
            current += slot
            length += added
        }
        flush()
        return result
    }

    private fun payload(slots: List<TextSlot>): String = buildString {
        slots.forEachIndexed { index, slot ->
            if (index > 0) append('\n').append(marker(index)).append('\n')
            append(slot.text)
        }
    }

    private fun marker(index: Int): String = "\uE000${index.toString().padStart(4, '0')}\uE001"

    private suspend fun requestBatch(
        batch: Batch,
        target: String,
        sourceLanguage: String = "auto",
    ): BatchAnswer? {
        // BitChord Audio: Google first (two web clients); when it says "too many requests"
        // (429, seen for a whole evening in the log) it is left alone for a while and
        // Microsoft's translator (Edge's, line by line in one request) answers instead.
        if (System.currentTimeMillis() >= googleRestUntil) {
            for (clientName in listOf("dict-chrome-ex", "gtx")) {
                val answer = askTranslation(clientName, batch.payload, target, sourceLanguage) ?: if (System.currentTimeMillis() < googleRestUntil) break else continue
                val parts = splitMarked(answer.first)
                if (parts.size == batch.slots.size && parts.none { it.isBlank() }) {
                    return BatchAnswer(parts, answer.second, batch.payload.length)
                }
                com.music.bitchord.data.TrackLog.w("LyricsTranslation", "translation ($clientName): ${parts.size} parts for ${batch.slots.size} lines")
            }
        }
        val ms = MicrosoftTranslator.translate(batch.slots.map { it.text }, target, sourceLanguage.takeUnless { it == "auto" })
        if (ms != null && ms.first.size == batch.slots.size && ms.first.none { it.isBlank() }) {
            return BatchAnswer(ms.first, ms.second, batch.payload.length)
        }
        val other = FallbackTranslators.translate(batch.slots.map { it.text }, target)
        if (other != null && other.first.size == batch.slots.size) {
            // No language named (MyMemory): the source is taken to differ from the target.
            return BatchAnswer(other.first, other.second.ifBlank { "und" }, batch.payload.length)
        }
        com.music.bitchord.data.TrackLog.w("LyricsTranslation", "translation unavailable for ${batch.slots.size} lines (every translator failed)")
        return null
    }

    /** Until when Google's translator is left alone after a 429. */
    @Volatile private var googleRestUntil = 0L

    /** Google's answer to [text]: the translation and the language it found, or null. */
    private suspend fun askTranslation(clientName: String, text: String, target: String, sourceLanguage: String): Pair<String, String>? {
        val body = FormBody.Builder()
            .add("client", clientName)
            .add("sl", sourceLanguage)
            .add("tl", target)
            .add("dt", "t")
            .add("q", text)
            .build()
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36")
            .header("Accept", "application/json")
            .post(body)
            .build()
        val response = try {
            client.newCall(request).awaitBody()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: IOException) {
            com.music.bitchord.data.TrackLog.w("LyricsTranslation", "translation ($clientName) failed: ${e.message}")
            if (e.message?.contains("429") == true) {
                googleRestUntil = System.currentTimeMillis() + 15 * 60_000L
                com.music.bitchord.data.TrackLog.w("LyricsTranslation", "Google translate rate-limited: Microsoft's translator for 15 min")
            }
            return null
        }
        return runCatching {
            val root = json.parseToJsonElement(response).jsonArray
            val translated = root[0].jsonArray.joinToString(separator = "") { segment ->
                segment.jsonArray.getOrNull(0)?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            translated to root.getOrNull(2)?.jsonPrimitive?.contentOrNull.orEmpty()
        }.onFailure {
            com.music.bitchord.data.TrackLog.w("LyricsTranslation", "translation ($clientName): unreadable answer: ${response.take(120)}")
        }.getOrNull()
    }

    private suspend fun requestRomanizationBatch(batch: Batch, target: String): BatchAnswer? {
        val body = FormBody.Builder()
            .add("client", "dict-chrome-ex")
            .add("sl", "auto")
            .add("tl", target)
            .add("dt", "rm")
            .add("q", batch.payload)
            .build()
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("User-Agent", "BitChord/1.7.1")
            .header("Accept", "application/json")
            .post(body)
            .build()
        val response = try {
            client.newCall(request).awaitBody()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            return null
        }
        return runCatching {
            val root = json.parseToJsonElement(response).jsonArray
            val romanizedBody = root[0].jsonArray.joinToString(separator = "") { segment ->
                segment.jsonArray.getOrNull(3)?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            val source = root.getOrNull(2)?.jsonPrimitive?.contentOrNull.orEmpty()
            val parts = splitMarked(romanizedBody)
            if (source.isBlank() || parts.size != batch.slots.size || parts.any { it.isBlank() }) {
                return@runCatching null
            }
            BatchAnswer(parts, source, batch.payload.length)
        }.getOrNull()
    }

    private suspend fun retryRomanizedTranslation(
        batches: List<Batch>,
        sourceLanguage: String,
        target: String,
    ): List<String>? = coroutineScope {
        val source = canonicalLanguage(sourceLanguage)
        if (source.isBlank() || source == "en") return@coroutineScope null
        val answers = batches.chunked(MAX_PARALLEL_REQUESTS).flatMap { group ->
            group.map { batch ->
                async {
                    val nativePayload = requestNativeScript(batch.payload, source) ?: return@async null
                    requestBatch(batch.copy(payload = nativePayload), target, source)
                }
            }.awaitAll()
        }
        if (answers.any { it == null }) null else answers.filterNotNull().flatMap { it.translations }
    }

    private suspend fun requestNativeScript(text: String, sourceLanguage: String): String? {
        val body = FormBody.Builder()
            .add("text", text)
            .add("itc", "$sourceLanguage-t-i0-und")
            .add("num", "1")
            .add("cp", "0")
            .add("cs", "1")
            .add("ie", "utf-8")
            .add("oe", "utf-8")
            .build()
        val request = Request.Builder()
            .url(INPUT_TOOLS_ENDPOINT)
            .header("User-Agent", "BitChord/1.7.1")
            .header("Accept", "application/json")
            .post(body)
            .build()
        val response = try {
            client.newCall(request).awaitBody()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            return null
        }
        return runCatching {
            val root = json.parseToJsonElement(response).jsonArray
            if (root.getOrNull(0)?.jsonPrimitive?.contentOrNull != "SUCCESS") return@runCatching null
            root[1].jsonArray[0].jsonArray[1].jsonArray[0].jsonPrimitive.contentOrNull
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun predominantlyLatin(slots: List<TextSlot>): Boolean {
        var latin = 0
        var other = 0
        slots.forEach { slot ->
            slot.text.codePoints().forEach { codePoint ->
                if (Character.isLetter(codePoint)) {
                    if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.LATIN) latin++
                    else other++
                }
            }
        }
        return latin > 0 && latin >= other * 4
    }

    private fun hasNonLatinLetters(slots: List<TextSlot>): Boolean = slots.any { slot ->
        slot.text.codePoints().anyMatch { codePoint ->
            Character.isLetter(codePoint) &&
                Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.LATIN
        }
    }

    private fun unchangedWeight(slots: List<TextSlot>, transformed: List<String>): Int =
        slots.zip(transformed).sumOf { (slot, text) ->
            if (comparable(slot.text) == comparable(text)) slot.text.length else 0
        }

    private fun comparable(text: String): String = text
        .trim()
        .lowercase(Locale.ROOT)
        .replace(NameText.SPACES, " ")

    private suspend fun Call.awaitBody(): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val body = if (it.isSuccessful) it.body?.string() else null
                    if (!continuation.isActive) return
                    if (body != null) continuation.resume(body)
                    else continuation.resumeWithException(IOException("Translation HTTP ${it.code}"))
                }
            }
        })
    }

    /**
     * BitChord Audio: a translation lit line by line. Its words aren't the
     * sung words — swept by the original's timing, it filled in out of step
     * with the singing.
     */
    private fun lineTimed(lines: List<LyricLine>): List<LyricLine> = lines.map { l ->
        l.copy(
            words = emptyList(),
            timingSource = null,
            background = l.background?.copy(words = emptyList(), timingSource = null),
        )
    }

    private fun rebuild(
        original: List<LyricLine>,
        slots: List<TextSlot>,
        translated: List<String>,
    ): List<LyricLine> {
        val byLine = slots.zip(translated).groupBy { it.first.lineIndex }
        return original.mapIndexed { index, line ->
            val entries = byLine[index].orEmpty()
            val lead = entries.firstOrNull { !it.first.background }
            val backing = entries.firstOrNull { it.first.background }
            val leadText = lead?.let { (slot, text) -> if (slot.sectionHeader) "[$text]" else text }
                ?: line.text
            line.copy(
                text = leadText,
                words = retimeWords(line, leadText),
                timingSource = line.takeIf { it.isWordSynced },
                background = line.background?.let { source ->
                    val text = backing?.second ?: source.text
                    source.copy(
                        text = text,
                        words = retimeWords(source, text),
                        timingSource = source.takeIf { it.isWordSynced },
                    )
                },
            )
        }
    }

    /**
     * Keep the source vocal bounds without inventing translated word timings.
     * LyricLine.timingSource projects the original non-uniform character sweep
     * onto the new text, preserving holds, pauses and the original glow envelope.
     */
    private fun retimeWords(source: LyricLine, translated: String): List<LyricWord> {
        if (source.words.isEmpty()) return emptyList()
        if (translated.isEmpty()) return emptyList()
        val start = source.words.first().startMs
        return listOf(LyricWord(start, source.words.last().endMs, translated))
    }

    private fun canonicalLanguage(tag: String): String = when (
        Locale.forLanguageTag(tag.replace('_', '-')).language.lowercase(Locale.ROOT)
    ) {
        "iw" -> "he"
        "in" -> "id"
        "ji" -> "yi"
        else -> Locale.forLanguageTag(tag.replace('_', '-')).language.lowercase(Locale.ROOT)
    }

    private fun sameLanguage(first: String, second: String): Boolean =
        canonicalLanguage(first) == canonicalLanguage(second)

    private fun cacheKey(trackId: String, target: String, slots: List<TextSlot>): String {
        val source = buildString {
            append(trackId).append('\u0000').append(target)
            slots.forEach { append('\u0000').append(it.text) }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private suspend fun readCache(key: String): CachedTranslation? =
        readLocal(key) ?: fromMirror(key)

    /** Not on this device: perhaps translated on another, or before a reinstall. */
    private suspend fun fromMirror(key: String): CachedTranslation? {
        val m = mirror ?: return null
        val root = cacheDir ?: return null
        return withContext(Dispatchers.IO) {
            val directory = File(root, CACHE_DIRECTORY)
            if (!directory.exists() && !directory.mkdirs()) return@withContext null
            val temporary = File(directory, "$key.fetch")
            val got = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(6_000) { m.fetch("$key.json.gz", temporary) } == true
            }.getOrDefault(false)
            if (!got || temporary.length() == 0L) {
                temporary.delete()
                return@withContext null
            }
            diskMutex.withLock {
                val destination = File(directory, "$key.json.gz")
                if (!temporary.renameTo(destination)) {
                    temporary.copyTo(destination, overwrite = true)
                    temporary.delete()
                }
            }
            readLocal(key)
        }
    }

    private suspend fun readLocal(key: String): CachedTranslation? =
        withContext(Dispatchers.IO) {
            diskMutex.withLock {
                val root = cacheDir ?: return@withLock null
                val file = File(File(root, CACHE_DIRECTORY), "$key.json.gz")
                if (!file.isFile) return@withLock null
                runCatching {
                    val value = GZIPInputStream(FileInputStream(file)).bufferedReader().use {
                        json.decodeFromString<CachedTranslation>(it.readText())
                    }
                    file.setLastModified(System.currentTimeMillis())
                    value.takeIf { it.version == CACHE_VERSION }
                }.getOrNull()
            }
        }

    private suspend fun writeCache(key: String, value: CachedTranslation) =
        withContext(Dispatchers.IO) {
            diskMutex.withLock {
                val root = cacheDir ?: return@withLock
                val directory = File(root, CACHE_DIRECTORY)
                if (!directory.exists() && !directory.mkdirs()) return@withLock
                val destination = File(directory, "$key.json.gz")
                val temporary = File(directory, "$key.tmp")
                runCatching {
                    GZIPOutputStream(FileOutputStream(temporary)).bufferedWriter().use {
                        it.write(json.encodeToString(value))
                    }
                    if (!temporary.renameTo(destination)) {
                        temporary.copyTo(destination, overwrite = true)
                        temporary.delete()
                    }
                    trimCache(directory)
                    // And a copy to the mirror, in the background.
                    mirror?.let { m -> mirrorScope.launch { runCatching { m.send(destination.name, destination) } } }
                }.onFailure { temporary.delete() }
            }
        }

    private fun trimCache(directory: File) {
        val files = directory.listFiles { file -> file.extension == "gz" }
            ?.sortedByDescending(File::lastModified)
            .orEmpty()
        var kept = 0L
        files.forEach { file ->
            kept += file.length()
            if (kept > MAX_CACHE_BYTES) file.delete()
        }
    }
}
