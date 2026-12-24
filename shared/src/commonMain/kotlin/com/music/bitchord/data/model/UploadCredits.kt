package com.music.bitchord.data.model

/**
 * BitChord Audio: who a song put up by a channel is by. The one rule, wherever such a song comes from.
 *
 * YouTube Music credits a song of its catalogue, and a video on an artist's official channel, to the
 * artist's page. Anything else ("One Piece - Ending 1 (Castellano) 4K" on "Desert La Spada") it lists
 * under the channel that put it up, which says who uploaded it and nothing of who sings it. So:
 *
 *  1. what the mapping calls the song, when it knows it ([mapped]);
 *  2. the channel, only when it is the artist's own by what YouTube names it ([officialArtist]);
 *  3. nobody ([NO_ARTIST]). The channel is kept beside it ([Song.upload]), to tell uploads apart and
 *     to match a video by, never as an artist.
 */
object UploadCredits {

    /** What an artist field reads when nobody is known to be the artist; no matcher takes it for a name. */
    const val NO_ARTIST = "Unknown artist"

    /** Set by the app: the title and artist the mapping has for the YouTube song [videoId], or null. */
    var mapped: ((videoId: String) -> Pair<String, String>?)? = null

    fun isNobody(artist: String): Boolean = artist.isBlank() || artist.trim().equals(NO_ARTIST, ignoreCase = true)

    /** The channels YouTube and Vevo make for an artist: "ZARD - Topic", "DuaLipaVEVO". */
    private val TOPIC = Regex("""^(.+?)\s+-\s+Topic$""")
    private val VEVO = Regex("""^(.+?)\s*VEVO$""")
    private val CAMEL = Regex("""(?<=\p{Ll})(?=\p{Lu})""")

    /** The artist whose official channel [channel] is by its name alone, or null. */
    fun officialArtist(channel: String): String? {
        val name = channel.trim()
        TOPIC.matchEntire(name)?.let { return it.groupValues[1] }
        val vevo = VEVO.matchEntire(name)?.groupValues?.get(1) ?: return null
        return if (' ' in vevo) vevo else vevo.replace(CAMEL, " ")
    }

    /** The title and artist of the upload [title] of [channel]. */
    fun namesOf(videoId: String, title: String, channel: String): Pair<String, String> =
        mapped?.invoke(videoId)?.takeUnless { isNobody(it.second) || it.first.isBlank() }
            ?: (title to (officialArtist(channel) ?: NO_ARTIST))

    /** [song], put up by [channel], by its own names. The channel's page is not the artist's. */
    fun credited(song: Song, channel: String): Song {
        val (title, artist) = namesOf(song.videoId, song.title, channel)
        return song.copy(title = title, artist = artist, artistId = null, artists = emptyList(), upload = Upload(song.title, channel))
    }
}

/** BitChord Audio: what a channel's upload is called where it was put up. */
data class Upload(val title: String, val channel: String)

/** BitChord Audio: the name to match the song by: its artist, else the channel it is on. */
val Song.byline: String get() = if (UploadCredits.isNobody(artist)) upload?.channel ?: artist else artist

/** BitChord Audio: every name a search result may be the wanted artist's under: its artist and the channel it is on. */
val Song.billing: String get() = upload?.channel?.takeUnless { UploadCredits.isNobody(artist) }?.let { "$artist, $it" } ?: byline
