package com.music.bitchord.data.catalog

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/**
 * BitChord Audio: search in the catalog v3 (SERIES_PAGES_SPEC.md §7).
 *
 * What is typed gives two keys: [key] (NFKC, lower case, letters and digits only, and without
 * accents when it has no kana or kanji) and [loose] (for romaji written by ear: ck→k, c→k,
 * ou→o, doubled letters once, no final s). Both are looked up in `names/<first 2>.json`,
 * whole and as the start of a name; then every name of `anime-index.json` and
 * `games-index.json` is searched for them anywhere. "Pokémon", "Pocket Monsters",
 * "Pocketto monsuta" and "ポケモン" all find the same series.
 */
object CatalogSearch {

    /** A series or game found: its folder kind ("anime" / "games") and id, and how well it matched. */
    data class Hit(val kind: String, val id: String, val rank: Int)

    fun key(s: String): String {
        val n = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val kept = buildString { n.forEach { if (it.isLetterOrDigit()) append(it) } }
        if (hasKanaOrKanji(kept)) return kept
        return Normalizer.normalize(kept, Normalizer.Form.NFKD).filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
    }

    fun loose(key: String): String? {
        if (key.isEmpty() || key.any { it.code > 127 }) return null
        var s = key.replace("ck", "k")
        s = C_NOT_H.replace(s, "k")
        s = s.replace("ou", "o")
        s = DOUBLED.replace(s, "$1")
        if (s.length > 4 && s.endsWith("s")) s = s.dropLast(1)
        return s
    }

    /** The [Hit.rank] of a name with the query anywhere in it but at its start. */
    const val ANYWHERE = 4

    private val C_NOT_H = Regex("c(?!h)")
    private val DOUBLED = Regex("([a-z])\\1+")

    private fun hasKanaOrKanji(s: String) = s.any { c ->
        when (Character.UnicodeScript.of(c.code)) {
            Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HAN -> true
            else -> false
        }
    }

    /**
     * Series and games named [query], best first: a whole name, then the start of one, then
     * anywhere in one. A name that also leads to another page ("also") brings it along.
     * [local]: only the copies kept on the phone (no waiting on pCloud).
     */
    suspend fun search(query: String, local: Boolean = false): List<Hit> {
        val k = key(query)
        if (k.length < 2) return emptyList()
        val l = loose(k)?.takeIf { it.length >= 2 }
        val hits = ArrayList<Hit>()
        fun add(o: JSONObject, rank: Int) {
            val type = o.optString("type")
            if (type == "song") return
            kindOf(type)?.let { kind -> o.optString("id").takeIf { it.isNotBlank() }?.let { hits += Hit(kind, it, rank) } }
            o.optJSONArray("also")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { x ->
                    kindOf(x.optString("type"))?.let { kind -> x.optString("id").takeIf { it.isNotBlank() }?.let { hits += Hit(kind, it, rank + 1) } }
                }
            }
        }
        fun each(v: Any?, f: (JSONObject) -> Unit) {
            when (v) {
                is JSONObject -> f(v)
                is JSONArray -> for (i in 0 until v.length()) v.optJSONObject(i)?.let(f)
            }
        }
        for (q in listOfNotNull(k, l).distinct()) {
            val path = "names/${q.take(2)}.json"
            if (!local && !CatalogStore.has(path)) continue
            val shard = (if (local) CatalogStore.localJson(path) else CatalogStore.json(path)) ?: continue
            each(shard.opt(q)) { add(it, 0) }
            var prefixes = 0
            val keys = shard.keys()
            while (keys.hasNext() && prefixes < 40) {
                val name = keys.next()
                if (name != q && name.startsWith(q)) { each(shard.opt(name)) { add(it, 2) }; prefixes++ }
            }
        }
        for ((file, kind) in listOf("anime-index.json" to "anime", "games-index.json" to "games")) {
            val index = (if (local) CatalogStore.localJson(file) else CatalogStore.json(file)) ?: continue
            val listed = index.optJSONArray("items") ?: continue
            // With the pages made in the app that the catalog hasn't got yet.
            val items = (0 until listed.length()).mapNotNull { listed.optJSONObject(it) } + SeriesEdits.created(kind)
            for (item in items) {
                val keys = (namesOf(item.optJSONObject("names")) + SeriesDisplay.namesOf(item.optString("id"))).map(::key)
                val looseKeys = keys.mapNotNull(::loose)
                val rank = when {
                    keys.any { it == k } -> 1
                    keys.any { it.startsWith(k) } || (l != null && looseKeys.any { it.startsWith(l) }) -> 3
                    keys.any { k in it } || (l != null && looseKeys.any { l in it }) -> ANYWHERE
                    else -> continue
                }
                hits += Hit(kind, item.optString("id"), rank)
            }
        }
        return hits.filter { it.id.isNotBlank() }
            .groupBy { it.kind to it.id }
            .map { (_, v) -> v.minByOrNull { it.rank }!! }
            .sortedWith(compareBy<Hit> { it.rank }.thenBy { if (it.kind == "anime") 0 else 1 })
    }

    /** Every name in a `names` block: canonical, jp, en, es, romaji and aliases. */
    fun namesOf(n: JSONObject?): List<String> {
        if (n == null) return emptyList()
        val out = ArrayList<String>()
        for (k in listOf("canonical", "jp", "en", "es", "romaji", "aliases", "autoRomaji")) {
            when (val v = n.opt(k)) {
                is String -> if (v.isNotBlank()) out += v
                is JSONArray -> for (i in 0 until v.length()) v.optString(i).takeIf { it.isNotBlank() }?.let(out::add)
            }
        }
        return out.distinct()
    }

    private fun kindOf(type: String): String? = when (type) {
        "anime" -> "anime"
        "game", "games" -> "games"
        "artist", "artists" -> "artists"
        else -> null
    }
}
