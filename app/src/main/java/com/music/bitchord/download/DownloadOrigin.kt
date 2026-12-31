package com.music.bitchord.download

/** BitChord Audio: who gave a download its bytes, kept with it ([Downloads.originOf]); a source's own name otherwise. */
object DownloadOrigin {
    const val YOUTUBE = "YouTube"
    const val LIBRARY = "Biblioteca"
    const val CACHE = "song cache"

    /**
     * BitChord Audio: whether a download is the song by where it came from: YouTube gives it by its
     * id and Biblioteca by its link. Everyone else is asked by title, artist and length, and those
     * agree in a cover or an acoustic take of it: 'Namikaze Satellite' came as Yllwjd's.
     */
    fun isSure(origin: String?, format: String?): Boolean =
        origin == YOUTUBE || origin == LIBRARY || (origin == null && format?.contains("(your library)") == true)
}
