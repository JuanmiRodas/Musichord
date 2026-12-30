package com.music.bitchord.data.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream

/**
 * BitChord Audio: the one list of likes — one entry per recording, whatever copies of it there
 * are (YouTube songs, your files), with when it was liked or un-liked and by whom. The rules,
 * without Android, so they can be tested whole (LikeLedgerTest); [LikeBook] feeds it.
 *
 * - The latest change wins, wherever it comes from and in whatever order they arrive. At the
 *   same instant, the un-like does.
 * - YouTube Music is a copy of this list. It gives no dates, so still listing a song un-liked
 *   here doesn't bring it back; only one that had left its list and is back among its newest was
 *   liked there again. A song it had and no longer lists was un-liked there — when its whole
 *   list was read, or the page the song should be on — and never many at once ([youtubeListed]).
 * - An id belongs to one entry. Two entries found to be the same recording become one, unless
 *   [separate] says they are not (a live and its studio song).
 *
 * On disk: a line for each change, added at the end. One cut short by a crash is left out, so
 * a change is there whole or not at all; the file is rewritten aside and renamed now and then.
 */
class LikeLedger(
    private val file: File?,
    /** Whether two entries must stay apart even if something ties them. */
    private val separate: (Entry, Entry) -> Boolean = { _, _ -> false },
    /** Whether a song YouTube lists under an id never seen is this entry's recording. */
    private val sameSong: (Entry, Info) -> Boolean = { _, _ -> false },
    /** The other ids of the recording a song YouTube lists is, by the library's links. */
    private val kin: (String, Info) -> Collection<String> = { _, _ -> emptyList() },
) {
    /** What a copy is called: enough to show it, and to know it under another id. */
    data class Info(
        val title: String = "",
        val artist: String = "",
        val album: String? = null,
        val seconds: Int? = null,
        val thumb: String? = null,
    )

    data class Entry(
        val key: String,
        /** Every id known for the recording. */
        val ids: Set<String>,
        /** The copies that hold the like; none when it is un-liked. */
        val on: Set<String>,
        /** YouTube songs of it that must not be liked there (another version replaced them). */
        val off: Set<String>,
        /** Its ids YouTube listed when last read. */
        val seen: Set<String>,
        val liked: Boolean,
        /** When it was liked or un-liked; 0 when that isn't known. */
        val at: Long,
        val by: String,
        val info: Info,
        /** Its ids YouTube took the like of but hasn't listed: some it never does. */
        val told: Set<String> = emptySet(),
        /** Un-liked, and YouTube's list was read since without it: there again, it was liked there. */
        val away: Boolean = false,
    )

    private val entries = LinkedHashMap<String, Entry>()
    private val index = HashMap<String, String>()
    private val changed = LinkedHashSet<String>()
    private var lines = 0
    private var mustRewrite = false

    /** When YouTube's whole list was last read; 0 before the first time. */
    var walkedAt = 0L
        private set
    private var metaChanged = false

    /**
     * Files from before [Entry.told] counted what YouTube was told as listed by it: until its
     * whole list is read once more, a song missing from it says nothing.
     */
    private var seenIsListed = true

    /** Lines of the file that couldn't be read (one, the last, after a crash mid-write). */
    var unreadable = 0
        private set

    init { load() }

    @Synchronized fun all(): List<Entry> = entries.values.toList()
    @Synchronized fun entryOf(id: String): Entry? = index[id]?.let(entries::get)

    /**
     * Whether [id]'s like is new and was given on YouTube ([by]), after [since]. Not so for a like
     * already here that YouTube lists again or under another id, nor for one the app itself gave there.
     */
    @Synchronized fun likedThere(id: String, since: Long, by: String): Boolean =
        entryOf(id)?.let { it.liked && it.by == by && it.at >= since } ?: true
    @Synchronized fun isLiked(id: String): Boolean = entryOf(id)?.liked == true

    // ── Changes ────────────────────────────────────────────────────────────

    /**
     * The recording of [ids] (the copy it was done on first) liked or un-liked at [at].
     * @return its entry when that changed whether it is liked, or since when.
     */
    @Synchronized
    fun change(like: Boolean, at: Long, by: String, ids: Collection<String>, info: Info = Info(), key: String? = null): Entry? {
        val main = ids.firstOrNull() ?: return null
        val e = gather(ids, info, key)
        val wins = at > e.at || e.by.isEmpty() || (at == e.at && !like && e.liked)
        if (wins) {
            put(e.copy(
                liked = like, at = at, by = by, away = false,
                on = if (like) e.on + main else emptySet(),
                off = if (like) e.off - main else e.off,
            ))
        } else if (like && e.liked && main !in e.on) {
            put(e.copy(on = e.on + main)) // Liked already, and later: one more copy of it.
        }
        write()
        return entryOf(main).takeIf { wins }
    }

    /** Several changes written as one. */
    @Synchronized
    fun together(block: () -> Unit) {
        holding = true
        try { block() } finally { holding = false; write() }
    }

    private var holding = false

    /** [a] and [b] are the same recording. */
    @Synchronized
    fun link(a: String, b: String) {
        if (a == b || (index[a] == null && index[b] == null)) return
        gather(listOf(a, b), Info(), null)
        write()
    }

    /** The like of [from] is held by [to] now: a file that moved, a video changed for its song. */
    @Synchronized
    fun move(from: String, to: String, info: Info = Info(), refused: Boolean = false) {
        val old = entryOf(from) ?: return
        val there = entryOf(to)
        // Said outright, so they are joined whatever their names say.
        val e = if (there == null || there.key == old.key) old else merged(old, there)
        put(e.copy(
            ids = e.ids + to,
            on = if (e.liked) e.on - from + to else emptySet(),
            off = (if (refused) e.off + from else e.off) - to,
            info = e.info.or(info),
        ))
        write()
    }

    /** [id] may be liked again (a version put back). */
    @Synchronized
    fun allow(id: String) {
        val e = entryOf(id) ?: return
        put(e.copy(off = e.off - id))
        write()
    }

    /**
     * [ids] of [id]'s entry are another recording after all, called [info]: an entry of their own,
     * with the same date, when one of them holds the like or YouTube lists it (null otherwise:
     * they only leave this one). What is left is called [left], when given.
     */
    @Synchronized
    fun split(id: String, ids: Set<String>, info: Info = Info(), left: Info? = null): Entry? {
        val e = entryOf(id) ?: return null
        val out = e.ids intersect ids
        if (out.isEmpty() || out.size == e.ids.size) return null
        fun part(key: String, mine: Set<String>, called: Info): Entry {
            val off = e.off intersect mine
            return e.copy(
                key = key, ids = mine, off = off, seen = e.seen intersect mine, told = e.told intersect mine, info = called,
                on = if (e.liked) ((e.on + e.seen + e.told) intersect mine) - off else emptySet(),
            )
        }
        val other = part(freeKey(out.first()), out, info)
        out.forEach(index::remove)
        put(part(e.key, e.ids - out, left ?: e.info))
        // Liked, but by none of these: nothing is known of them, not that they were un-liked.
        val kept = !e.liked || other.on.isNotEmpty()
        if (kept) put(other)
        write()
        return other.takeIf { kept }
    }

    /** Only this copy loses the like (a duplicate cleaned, a version replaced); the last one, all of it. */
    @Synchronized
    fun drop(id: String, at: Long, by: String, info: Info = Info()): Entry? {
        val e = entryOf(id)
        if (e == null || !e.liked || (e.on - id).isEmpty()) return change(false, at, by, listOf(id), info)
        put(e.copy(on = e.on - id, off = e.off + id))
        write()
        return null
    }

    // ── YouTube Music ──────────────────────────────────────────────────────

    /**
     * What reading YouTube's list changed: [likes] and [unlikes] made there; [held] un-likes too many
     * to believe; [doubted]: gone from the list, still liked here until YouTube says so of each ([youtubeSays]).
     */
    class Listed(val likes: List<Entry>, val unlikes: List<Entry>, val held: List<Entry>, val doubted: List<Entry> = emptyList())

    /**
     * YouTube lists [songs], newest first; [whole]: that is all of its list, asked for at [since]
     * (a like made while it was being read isn't missing from it). When it is only its first page,
     * [missing] are the songs that should be on it and aren't. [ask]: one gone from the list isn't
     * taken as un-liked, it is only [Listed.doubted]: YouTube lists some likes under another id.
     */
    @Synchronized
    fun youtubeListed(songs: List<Pair<String, Info>>, whole: Boolean, since: Long, by: String = "youtube", missing: Collection<String> = emptySet(), ask: Boolean = false): Listed {
        val likes = ArrayList<Entry>()
        val listed = songs.mapTo(HashSet(songs.size * 2)) { it.first }
        songs.forEachIndexed { place, (id, info) ->
            val known = entryOf(id)
                // A song whose YouTube id changed: the same recording, not a new like. The links
                // know it whatever it is called there; else by its name and length.
                ?: (kinOf(id, info) ?: entries.values.firstOrNull { sameSong(it, info) })?.also { put(it.copy(ids = it.ids + id)) }?.let { entryOf(id) }
            if (known == null) {
                val e = Entry(freeKey(id), setOf(id), setOf(id), emptySet(), setOf(id), true, since, by, info)
                put(e)
                likes += e
            } else if (!known.liked && known.away && place < NEWEST && id !in known.off && since > known.at + SETTLED_MS) {
                val e = known.copy(liked = true, at = since, by = by, on = setOf(id), seen = known.seen + id, away = false, info = known.info.or(info))
                put(e)
                likes += e
            } else if (id !in known.seen || id in known.told || (known.liked && id !in known.on && id !in known.off)) {
                put(known.copy(
                    seen = known.seen + id,
                    told = known.told - id,
                    on = if (known.liked && id !in known.off) known.on + id else known.on,
                    info = known.info.or(info),
                ))
            }
        }
        for (e in entries.values.toList()) {
            if (!e.liked && !e.away && since > e.at + SETTLED_MS && e.ids.none(listed::contains)) put(e.copy(away = true))
        }
        val gone = ArrayList<Entry>()
        val held = ArrayList<Entry>()
        val doubted = ArrayList<Entry>()
        fun unliked(e: Entry) {
            if (ask) { doubted += e; return }
            val now = e.copy(liked = false, on = emptySet(), seen = emptySet(), told = emptySet(), at = since, by = by, away = true)
            put(now)
            gone += now
        }
        if (!whole && missing.isNotEmpty() && seenIsListed) {
            val out = missing.mapNotNullTo(LinkedHashSet(), ::entryOf)
                .filter { it.liked && it.at + SETTLED_MS < since && it.seen.isNotEmpty() && it.seen.none(listed::contains) }
            if (out.size > MOST_ON_A_PAGE) held += out else out.forEach(::unliked)
        }
        if (whole) {
            val before = entries.values.count { it.liked && it.seen.isNotEmpty() }
            val out = entries.values.filter { it.liked && it.at < since && it.seen.isNotEmpty() && it.seen.none(listed::contains) }
            if (out.size > maxOf(MOST_AT_ONCE, before / 50)) held += out
            else if (!seenIsListed) for (e in out) put(e.copy(seen = emptySet(), told = e.told + e.seen))
            else out.forEach(::unliked)
            if (held.isEmpty()) {
                val asked = doubted.mapTo(HashSet()) { it.key }
                for (e in entries.values.toList()) {
                    if (e.key in asked) continue // As it was until YouTube answers.
                    val left = e.seen.filterTo(LinkedHashSet(), listed::contains)
                    if (left.size != e.seen.size) put(e.copy(seen = left))
                }
                walkedAt = since
                seenIsListed = true
                metaChanged = true
            }
        }
        write()
        return Listed(likes, gone, held, doubted)
    }

    /**
     * YouTube was asked about [e], [Listed.doubted] when its list was read at [since]: still [liked]
     * there (it takes the like of it and doesn't list it), or not.
     * @return the entry when it is un-liked by this; null when it stays, or something was done to it since.
     */
    @Synchronized
    fun youtubeSays(e: Entry, liked: Boolean, since: Long, by: String = "youtube"): Entry? {
        val now = entryOf(e.ids.first()) ?: return null
        if (!now.liked || now.at != e.at) return null
        put(
            if (liked) now.copy(seen = emptySet(), told = now.told + now.seen)
            else now.copy(liked = false, on = emptySet(), seen = emptySet(), told = emptySet(), at = since, by = by, away = true),
        )
        write()
        return entryOf(e.ids.first()).takeIf { !liked }
    }

    /** [e], [Listed.doubted], was taken off YouTube by the app itself with another version: it is told of its like again. */
    @Synchronized
    fun lostThere(e: Entry) {
        val now = entryOf(e.ids.first())?.takeIf { it.liked && it.at == e.at } ?: return
        put(now.copy(seen = emptySet(), told = emptySet()))
        write()
    }

    /** The like of [id], new in YouTube's list, is another version of one already here: not a new one. */
    @Synchronized
    fun listedAgain(id: String) {
        val e = entryOf(id) ?: return
        put(e.copy(by = AGAIN))
        write()
    }

    /**
     * What YouTube still has to be told: id → liked or not. The likes from before, only once its
     * whole list was read (what it already has isn't known until then).
     */
    @Synchronized
    fun forYouTube(isYouTube: (String) -> Boolean): Map<String, Boolean> {
        val out = LinkedHashMap<String, Boolean>()
        for (e in entries.values) {
            for (id in e.seen + e.told) if (!e.liked || id in e.off) out[id] = false
            if (e.liked && (walkedAt > 0L || e.by != BEFORE) && (e.seen + e.told).none { it !in e.off }) {
                (e.on.lastOrNull { isYouTube(it) && it !in e.off } ?: e.ids.lastOrNull { isYouTube(it) && it !in e.off })?.let { out[it] = true }
            }
        }
        return out
    }

    /** YouTube took [id]'s like, or its un-like. */
    @Synchronized
    fun youtubeTold(id: String, like: Boolean) {
        val e = entryOf(id) ?: return
        put(if (!like) e.copy(seen = e.seen - id, told = e.told - id) else if (id in e.seen) e else e.copy(told = e.told + id))
        write()
    }

    // ── The likes there were before ────────────────────────────────────────

    /** [listed]: it comes from YouTube's list as last read. */
    class Seed(val ids: List<String>, val at: Long, val info: Info, val key: String? = null, val listed: Boolean = false)

    /**
     * The likes kept until now, written in one go. [liked] is liked whatever its dates say; an
     * un-like of another copy of one of them only keeps that copy out of YouTube.
     */
    @Synchronized
    fun begin(liked: List<Seed>, unliked: List<Seed>) {
        for (s in liked) {
            val id = s.ids.firstOrNull() ?: continue
            val e = gather(s.ids, s.info, s.key, byName = false)
            put(e.copy(liked = true, on = e.on + id, seen = if (s.listed) e.seen + id else e.seen, at = maxOf(e.at, s.at), by = BEFORE))
        }
        for (s in unliked) {
            val id = s.ids.firstOrNull() ?: continue
            val tied = s.ids.firstNotNullOfOrNull { i -> entryOf(i)?.takeIf { it.liked } }
            when {
                tied == null -> {
                    val e = gather(s.ids, s.info, s.key, byName = false)
                    put(e.copy(at = maxOf(e.at, s.at), by = BEFORE))
                }
                index[id] == tied.key && id !in tied.on -> put(tied.copy(off = tied.off + id))
                index[id] == null -> put(tied.copy(ids = tied.ids + id, off = tied.off + id))
            }
        }
        rewrite()
    }

    // ── As a document on the sync server ───────────────────────────────────

    /** Every entry as text, for another device: all but what only this one knows (YouTube's list). */
    @Synchronized
    fun document(): Map<String, String> = entries.values.associate { e ->
        // In one order, so two devices that know the same say the same.
        e.key to json(e.copy(ids = e.ids.toSortedSet(), on = e.on.toSortedSet(), off = e.off.toSortedSet(), seen = emptySet(), told = emptySet(), away = false)).toString()
    }

    /** Entries from another device's [document]: each by its date, whatever the order. */
    @Synchronized
    fun takeDocument(values: Collection<String>) = together {
        for (v in values) {
            val e = runCatching { read(Json.parseToJsonElement(v) as JsonObject) }.getOrNull() ?: continue
            val main = e.on.firstOrNull() ?: e.ids.firstOrNull() ?: continue
            val won = change(e.liked, e.at, e.by, listOf(main) + (e.ids - main), e.info, e.key)
            val now = entryOf(main) ?: continue
            // The same change, or a later one: its copies too.
            if (won != null || (now.at == e.at && now.liked == e.liked)) {
                val mine = { id: String -> index[id] == now.key }
                put(now.copy(
                    // One of the two, the same one on every device.
                    info = maxOf(now.info, e.info, compareBy { it.toString() }),
                    on = if (e.liked) now.on + e.on.filter(mine) else now.on,
                    off = now.off + e.off.filter(mine) - (if (e.liked) e.on else emptySet()),
                ))
            }
        }
    }

    // ── Entries ────────────────────────────────────────────────────────────

    private fun freeKey(wanted: String): String {
        var k = wanted
        var n = 2
        while (k in entries) k = wanted + "#" + n++
        return k
    }

    /** The one entry of [ids], joined from those that had some of them; a new one when none did. */
    private fun gather(ids: Collection<String>, info: Info, key: String?, byName: Boolean = true): Entry {
        val main = ids.first()
        val hits = ids.mapNotNullTo(LinkedHashSet()) { index[it] }.mapNotNull(entries::get)
        val fresh = Entry(freeKey(key ?: main), linkedSetOf(main), emptySet(), emptySet(), emptySet(), false, 0L, "", info)
        // The copy's own entry; else one that shares an id, when it can be the same recording.
        var e = entryOf(main) ?: hits.firstOrNull { !separate(it, fresh) }
            // No id in common: the same song by its name and length (YouTube had given it another id).
            ?: (if (byName) entries.values.firstOrNull { sameSong(it, info) && !separate(it, fresh) } else null)
            ?: fresh
        for (h in hits) if (h.key != e.key && !separate(e, h)) e = merged(e, h)
        val free = ids.filter { val k = index[it]; k == null || k == e.key }
        e = e.copy(ids = e.ids + free, info = e.info.or(info))
        put(e)
        return e
    }

    private fun kinOf(id: String, info: Info): Entry? {
        val found = kin(id, info).firstNotNullOfOrNull(::entryOf) ?: return null
        return found.takeUnless { separate(it, Entry(id, setOf(id), emptySet(), emptySet(), emptySet(), false, 0L, "", info)) }
    }

    /**
     * The entry of [id] is kept as [key], its recording's own id in the library: a file renamed or
     * a song gone from YouTube is still known by it. Never when another entry has that name: two
     * likes are not made one here.
     */
    @Synchronized
    fun called(id: String, key: String): Boolean {
        val e = entryOf(id) ?: return false
        if (e.key == key || key in entries) return false
        remove(e.key)
        put(e.copy(key = key))
        write()
        return true
    }

    /** Two entries of one recording: what was last done to either. */
    private fun merged(a: Entry, b: Entry): Entry {
        val aLast = when {
            a.by.isEmpty() -> false
            b.by.isEmpty() -> true
            a.at != b.at -> a.at > b.at
            else -> !a.liked || b.liked
        }
        val last = if (aLast) a else b
        val other = if (aLast) b else a
        val on = if (last.liked) last.on + other.on else emptySet()
        remove(b.key)
        val e = last.copy(
            key = a.key,
            ids = a.ids + b.ids,
            on = on,
            off = a.off + b.off - last.on,
            seen = a.seen + b.seen,
            told = a.told + b.told - a.seen - b.seen,
            info = a.info.or(b.info),
        )
        put(e)
        return e
    }

    private fun Info.or(o: Info) = Info(
        title.ifBlank { o.title }, artist.ifBlank { o.artist }, album ?: o.album, seconds ?: o.seconds, thumb ?: o.thumb,
    )

    private fun put(e: Entry) {
        if (entries[e.key] == e) return
        entries[e.key] = e
        for (id in e.ids) index[id] = e.key
        changed += e.key
    }

    private fun remove(key: String) {
        val e = entries.remove(key) ?: return
        for (id in e.ids) if (index[id] == key) index.remove(id)
        changed += key
    }

    // ── On disk ────────────────────────────────────────────────────────────

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        val text = f.readText()
        // Without its line end, the last one was being written when the app was killed.
        val whole = text.substring(0, text.lastIndexOf('\n') + 1)
        if (whole.length != text.length) { unreadable++; mustRewrite = true }
        for (line in whole.lineSequence()) {
            if (line.isEmpty()) continue
            lines++
            val o = runCatching { Json.parseToJsonElement(line) as JsonObject }.getOrNull()
            if (o == null) { unreadable++; mustRewrite = true; continue }
            (o["del"] as? JsonArray)?.forEach { remove((it as JsonPrimitive).content) }
            (o["put"] as? JsonArray)?.forEach { put(read(it as JsonObject)) }
            (o["walked"] as? JsonPrimitive)?.longOrNull?.let { walkedAt = it; seenIsListed = it == 0L || o["told"] != null }
        }
        changed.clear()
        if (mustRewrite) rewrite()
    }

    /** Everything changed since the last line, as one line: a change is kept whole or not at all. */
    private fun write() {
        if (holding || (changed.isEmpty() && !metaChanged)) return
        val f = file
        if (f == null) { changed.clear(); metaChanged = false; return }
        if (mustRewrite || lines > entries.size + 2_000) { rewrite(); return }
        val line = line(changed.mapNotNull(entries::get), changed.filter { it !in entries })
        val done = runCatching {
            f.parentFile?.mkdirs()
            FileOutputStream(f, true).use { it.write(line.toByteArray()); it.fd.sync() }
        }.isSuccess
        // Not written whole (no space left): the next change writes the file again.
        if (done) lines++ else mustRewrite = true
        changed.clear()
        metaChanged = false
    }

    private fun rewrite() {
        changed.clear()
        metaChanged = false
        val f = file ?: return
        val done = runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                val w = out.bufferedWriter()
                w.write(line(emptyList(), emptyList()))
                entries.values.forEach { w.write(line(listOf(it), emptyList())) }
                w.flush()
                out.fd.sync()
            }
            check(tmp.renameTo(f))
        }.isSuccess
        mustRewrite = !done
        if (done) lines = entries.size + 1
    }

    private fun line(put: List<Entry>, del: List<String>): String = buildJsonObject {
        if (del.isNotEmpty()) put("del", array(del))
        if (put.isNotEmpty()) put("put", JsonArray(put.map(::json)))
        if (put.isEmpty() || metaChanged) {
            put("walked", JsonPrimitive(walkedAt))
            if (seenIsListed) put("told", JsonPrimitive(true))
        }
    }.toString() + "\n"

    private fun array(ids: Collection<String>) = JsonArray(ids.map(::JsonPrimitive))

    private fun json(e: Entry) = buildJsonObject {
        if (e.away) put("away", JsonPrimitive(true))
        put("k", JsonPrimitive(e.key))
        put("ids", array(e.ids))
        if (e.on.isNotEmpty()) put("on", array(e.on))
        if (e.off.isNotEmpty()) put("off", array(e.off))
        if (e.seen.isNotEmpty()) put("yt", array(e.seen))
        if (e.told.isNotEmpty()) put("told", array(e.told))
        put("like", JsonPrimitive(e.liked))
        put("at", JsonPrimitive(e.at))
        put("by", JsonPrimitive(e.by))
        if (e.info.title.isNotEmpty()) put("t", JsonPrimitive(e.info.title))
        if (e.info.artist.isNotEmpty()) put("a", JsonPrimitive(e.info.artist))
        e.info.album?.let { put("l", JsonPrimitive(it)) }
        e.info.seconds?.let { put("s", JsonPrimitive(it)) }
        e.info.thumb?.let { put("c", JsonPrimitive(it)) }
    }

    private fun read(o: JsonObject): Entry {
        fun str(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
        fun set(k: String) = (o[k] as? JsonArray)?.mapTo(LinkedHashSet<String>()) { (it as JsonPrimitive).content } ?: emptySet()
        return Entry(
            key = str("k")!!, ids = set("ids"), on = set("on"), off = set("off"), seen = set("yt"),
            liked = str("like") == "true", at = str("at")?.toLongOrNull() ?: 0L, by = str("by").orEmpty(),
            info = Info(str("t").orEmpty(), str("a").orEmpty(), str("l"), (o["s"] as? JsonPrimitive)?.intOrNull, str("c")),
            told = set("told"), away = str("away") == "true",
        )
    }

    companion object {
        /** Un-likes YouTube's list may show at once (or 2 % of it): more is YouTube failing, not you. */
        const val MOST_AT_ONCE = 25
        /** And that its first page may show at once. */
        const val MOST_ON_A_PAGE = 5
        /** How near the top of YouTube's list a song liked again there is. */
        const val NEWEST = 50
        /** YouTube's list takes a while to show a change. */
        const val SETTLED_MS = 10 * 60_000L
        const val BEFORE = "before"
        const val AGAIN = "again"
    }
}
