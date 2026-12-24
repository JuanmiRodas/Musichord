package com.music.bitchord.data.cleanup

import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.library.LibraryFiling
import com.music.bitchord.data.model.Song
import org.json.JSONObject

/**
 * BitChord Audio: «Limpiar con asistente»'s services ([Gemini] and the others you added), asked
 * where a starred song goes in the library when its folders alone don't tell
 * ([com.music.bitchord.data.library.StarredToLibrary]). First among the artists' folders, then
 * among that artist's releases. An answer counts only when it is one of the folders it was given.
 */
object FilingAssistant {
    private const val TAG = "BitChord"
    private const val SURE = 0.7
    /** For a folder under another name. */
    private const val SURER = 0.8

    val ready: Boolean get() = Gemini.ready

    /** What it said: [path] null when it says there is none. */
    class Answer(val path: String?)

    private fun about(song: Song, credits: List<String>, release: LibraryFiling.Release?): String = buildString {
        appendLine("title: \"${song.title}\"")
        appendLine("credited artists, the main one first: ${credits.joinToString(" | ")}")
        appendLine("release: ${release?.let { "\"${it.title}\"${it.year?.let { y -> ", $y" } ?: ""}, ${if (it.single) "single" else "album or EP"}" } ?: "unknown"}")
        song.durationText?.let { appendLine("length: $it") }
    }

    /** The folder of the song's main artist among [folders]. Null: no answer to go by (nobody there, or not sure). */
    suspend fun artistFolder(song: Song, credits: List<String>, folders: List<String>): Answer? {
        val o = ask(
            """
A song has to be filed in a music library kept as one folder per artist. Which of these folders is the MAIN artist's?
${about(song, credits, null)}
The same artist may be written in Japanese, in romaji (either name order), run together, as a former name, or as the solo project's name. A folder of another artist who only takes part in the song is NOT the answer; neither is one that merely looks alike.
Folders:
${folders.joinToString("\n") { "- $it" }}
Answer ONLY a JSON object: {"folder": "the folder exactly as written above, or null when the main artist has none", "confidence": 0.0-1.0}
""".trim(),
        ) ?: return null
        return answer(o, folders)
    }

    /** The release's folder among [folders], those of the artist's; a null path when it needs a new one. */
    suspend fun releaseFolder(song: Song, credits: List<String>, release: LibraryFiling.Release?, folders: List<String>): Answer? {
        val o = ask(
            """
A song has to be filed in its artist's folder of a music library, where each album and each single has its own folder. Which of these is the release the song belongs to?
${about(song, credits, release)}
Only the very release: not another edition with other recordings, not a live album or a compilation, not one that merely looks alike.
Folders:
${folders.joinToString("\n") { "- $it" }}
Answer ONLY a JSON object: {"folder": "the folder exactly as written above, or null when none of them is it", "confidence": 0.0-1.0}
""".trim(),
        ) ?: return null
        return answer(o, folders)
    }

    /**
     * The second look at a [folder] it chose whose name isn't the main artist's, now with whose
     * music is in it ([inside]): the first answer goes by the names alone, and took the folder of
     * a label or a circle for the artist's. Null: no clear answer.
     */
    suspend fun sameArtist(song: Song, credits: List<String>, folder: String, inside: List<String>): Boolean? = sure(
        """
In a music library kept as one folder per artist, somebody proposes to file a song in a folder that has another name. Check it: be sceptical.
${about(song, credits, null)}
Proposed folder: $folder
Artists credited on the music already in it: ${inside.ifEmpty { listOf("unknown") }.joinToString(" | ")}
Is that folder the main artist's OWN: the very same person or group, under another spelling, script, former name or solo project? A label, a circle, a producer, a series, a band they were once in or an artist they worked with is NOT the same.
Answer ONLY a JSON object: {"same": true or false, "confidence": 0.0-1.0}
""".trim(),
    )

    /** The second look at a release's [folder] it chose when nothing says what the song came out on, with the [files] in it. */
    suspend fun sameRelease(song: Song, credits: List<String>, folder: String, files: List<String>): Boolean? = sure(
        """
In a music library, somebody proposes to file a song in the folder of one release, though nothing says what the song came out on. Check it: be sceptical.
${about(song, credits, null)}
Proposed folder: $folder
Files in it:
${files.joinToString("\n") { "- $it" }}
Did this very recording come out on that release? One that merely looks alike, or is by the same artist, is NOT enough.
Answer ONLY a JSON object: {"same": true or false, "confidence": 0.0-1.0}
""".trim(),
    )

    private suspend fun sure(prompt: String): Boolean? {
        val o = ask(prompt) ?: return null
        return sure(o.opt("same") as? Boolean, o.optDouble("confidence", 0.0))
    }

    internal fun sure(same: Boolean?, confidence: Double): Boolean? = when {
        same == true && confidence >= SURER -> true
        same == false && confidence >= SURE -> false
        else -> null
    }

    /** Which of [kinds] ("Otros artistas/JPOP", …) a new artist goes in. */
    suspend fun kindFolder(song: Song, credits: List<String>, kinds: List<String>): Answer? {
        val o = ask(
            """
A music library sorts its smaller artists by kind. In which of these folders does the main artist of this song belong?
${about(song, credits, null)}
Folders:
${kinds.joinToString("\n") { "- $it" }}
Answer ONLY a JSON object: {"folder": "the folder exactly as written above, or null when none fits", "confidence": 0.0-1.0}
""".trim(),
        ) ?: return null
        return answer(o, kinds)
    }

    private fun answer(o: JSONObject, offered: Collection<String>): Answer? {
        if (!o.has("folder")) return null
        val said = if (o.isNull("folder")) null else o.optString("folder").takeIf { it.isNotBlank() && it != "null" }
        return answer(said, o.optDouble("confidence", 0.0), offered)
    }

    internal fun answer(folder: String?, confidence: Double, offered: Collection<String>): Answer? = when {
        // Not NaN either.
        !(confidence >= SURE) -> null
        folder == null -> Answer(null)
        else -> LibraryFiling.offered(folder, offered)?.let(::Answer)
    }

    private suspend fun ask(prompt: String): JSONObject? {
        if (!ready) return null
        return Gemini.ask(prompt, null, null, search = false).also { TrackLog.d(TAG, "filing assistant: ${it?.toString()?.take(200) ?: "no answer"}") }
    }
}
