package com.music.bitchord.data.webdav

/**
 * BitChord Audio: the rules by which a folder of pCloud is known to be whole in another place
 * ([CloudFolder]). Files are told apart by pCloud's own number for their contents, so a copy is
 * the same file, not only one of the same name.
 */
internal object FolderCopy {

    /** [path] under the folder; [modified] in ms; [folder]: the id of the folder it is in. */
    data class Item(val path: String, val size: Long, val hash: String, val modified: Long, val fileId: Long, val folder: Long)

    /** What of [from] isn't in [to], or isn't the same there. Nothing: the copy is whole. */
    fun missing(from: Collection<Item>, to: Collection<Item>): List<Item> {
        val there = to.associateBy { it.path }
        return from.filter { f -> there[f.path].let { it == null || it.size != f.size || it.hash != f.hash } }
    }

    /**
     * What was still written in the old folder while the change was being made: files the new one
     * lacks, or written later than the new one's. One written since in the new folder stays.
     */
    fun late(from: Collection<Item>, to: Collection<Item>): List<Item> {
        val there = to.associateBy { it.path }
        return missing(from, to).filter { f -> there[f.path].let { it == null || f.modified > it.modified } }
    }

    /** The folders [items] are in, a parent before what it holds. */
    fun folders(items: Collection<Item>): List<String> =
        items.flatMap { i -> generateSequence(i.path.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }.takeWhile { it.isNotEmpty() }.toList() }
            .distinct().sortedBy { p -> p.count { it == '/' } }
}

/** BitChord Audio: the names the weekly backup gives each version of a file, and which are kept. */
internal object BackupVersions {
    const val KEPT = 2
    private val DATED = Regex("""-(\d{4}-\d{2}-\d{2})\.gz$""")

    /** song_dna.json, 2027-01-06 → song_dna.json-2027-01-06.gz */
    fun name(file: String, day: String) = "$file-$day.gz"

    /** The versions of [file] among [names], the latest first; the one without a date (as they were sent before) last. */
    fun of(file: String, names: Collection<String>): List<String> =
        names.filter { it == "$file.gz" || (it.startsWith("$file-") && DATED.containsMatchIn(it)) }
            .sortedByDescending { DATED.find(it)?.groupValues?.get(1).orEmpty() }

    /** The versions of [file] that are one too many. */
    fun old(file: String, names: Collection<String>): List<String> = of(file, names).drop(KEPT)
}
