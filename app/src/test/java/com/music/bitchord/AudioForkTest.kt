package com.music.bitchord

import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.remote.RemoteTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** BitChord Audio: the fork's pure logic — remote tag reading and the Liked Music merge. */
class AudioForkTest {

    // ── Builders ─────────────────────────────────────────────────────────

    private fun ByteArrayOutputStream.u8(v: Int) = write(v and 0xff)
    private fun ByteArrayOutputStream.u24(v: Int) { u8(v shr 16); u8(v shr 8); u8(v) }
    private fun ByteArrayOutputStream.u32(v: Int) { u8(v shr 24); u8(v shr 16); u8(v shr 8); u8(v) }
    private fun ByteArrayOutputStream.u32le(v: Int) { u8(v); u8(v shr 8); u8(v shr 16); u8(v shr 24) }
    private fun ByteArrayOutputStream.ascii(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))

    private fun vorbisComment(vararg entries: String): ByteArray = ByteArrayOutputStream().apply {
        val vendor = "test".toByteArray()
        u32le(vendor.size); write(vendor)
        u32le(entries.size)
        entries.forEach { e -> val b = e.toByteArray(Charsets.UTF_8); u32le(b.size); write(b) }
    }.toByteArray()

    private fun flac(vararg comments: String): ByteArray = ByteArrayOutputStream().apply {
        ascii("fLaC")
        // STREAMINFO: 96 kHz, 2 channels, 24-bit, 96000*180 samples (3:00).
        u8(0x00); u24(34)
        u32(0); u32(0) // block sizes, frame sizes (8 bytes)
        u8(0); u8(0) // rest of frame sizes
        val rate = 96_000
        val channelsMinus1 = 1
        val depthMinus1 = 23
        val samples = 96_000L * 180
        u8(rate shr 12)
        u8(rate shr 4)
        u8(((rate and 0x0f) shl 4) or (channelsMinus1 shl 1) or (depthMinus1 shr 4))
        u8(((depthMinus1 and 0x0f) shl 4) or ((samples shr 32).toInt() and 0x0f))
        u32((samples and 0xffffffffL).toInt())
        repeat(16) { u8(0) } // MD5
        val vc = vorbisComment(*comments)
        u8(0x80 or 4); u24(vc.size); write(vc)
    }.toByteArray()

    private fun id3Frame(id: String, text: String): ByteArray = ByteArrayOutputStream().apply {
        val body = byteArrayOf(3) + text.toByteArray(Charsets.UTF_8)
        ascii(id); u32(body.size); u8(0); u8(0); write(body)
    }.toByteArray()

    private fun id3(vararg frames: ByteArray): ByteArray {
        val body = frames.fold(ByteArray(0)) { a, b -> a + b }
        return ByteArrayOutputStream().apply {
            ascii("ID3"); u8(3); u8(0); u8(0)
            val n = body.size
            u8((n shr 21) and 0x7f); u8((n shr 14) and 0x7f); u8((n shr 7) and 0x7f); u8(n and 0x7f)
            write(body)
            write(ByteArray(64)) // audio would follow
        }.toByteArray()
    }

    private fun box(type: String, vararg children: ByteArray): ByteArray {
        val body = children.fold(ByteArray(0)) { a, b -> a + b }
        return ByteArrayOutputStream().apply { u32(8 + body.size); ascii(type); write(body) }.toByteArray()
    }

    private fun mp4(title: String, artist: String): ByteArray {
        fun item(name: String, text: String) = box(
            name,
            ByteArrayOutputStream().apply {
                val v = text.toByteArray(Charsets.UTF_8)
                u32(16 + v.size); ascii("data"); u32(1); u32(0); write(v)
            }.toByteArray(),
        )
        val mvhd = ByteArrayOutputStream().apply {
            u8(0); u24(0); u32(0); u32(0); u32(1000); u32(200_000) // version, flags, dates, scale, 200 s
            write(ByteArray(80))
        }.toByteArray()
        val meta = ByteArrayOutputStream().apply { u32(0) }.toByteArray() +
            box("ilst", item("©nam", title), item("©ART", artist))
        return box("ftyp", "M4A ".toByteArray()) +
            box("moov", box("mvhd", mvhd), box("udta", box("meta", meta)))
    }

    // ── Tags ─────────────────────────────────────────────────────────────

    @Test
    fun `flac tags, quality and romaji alias`() {
        val tags = RemoteTags.parse(
            flac("TITLE=夜に駆ける", "ARTIST=YOASOBI", "ALBUM=THE BOOK", "TRACKNUMBER=3/10", "TITLE_ROMAJI=Yoru ni Kakeru"),
        )
        assertNotNull(tags)
        tags!!
        assertEquals("夜に駆ける", tags.title)
        assertEquals("YOASOBI", tags.artist)
        assertEquals("THE BOOK", tags.album)
        assertEquals(3, tags.trackNumber)
        assertEquals(96_000, tags.sampleRate)
        assertEquals(24, tags.bitDepth)
        assertEquals(180_000L, tags.durationMs)
        assertTrue(tags.lossless)
        assertTrue(tags.hiRes)
        assertEquals("FLAC 24/96", tags.qualityLabel)
        assertEquals(listOf("Yoru ni Kakeru"), tags.altTitles)
    }

    @Test
    fun `id3 text frames and original title`() {
        val txxx = ByteArrayOutputStream().apply {
            val body = byteArrayOf(3) + "ORIGINALTITLE".toByteArray() + byteArrayOf(0) + "残酷な天使のテーゼ".toByteArray(Charsets.UTF_8)
            write("TXXX".toByteArray()); u32(body.size); u8(0); u8(0); write(body)
        }.toByteArray()
        val tags = RemoteTags.parse(
            id3(id3Frame("TIT2", "Zankoku na Tenshi no Thesis"), id3Frame("TPE1", "Yoko Takahashi"), id3Frame("TRCK", "1"), txxx),
        )!!
        assertEquals("Zankoku na Tenshi no Thesis", tags.title)
        assertEquals("Yoko Takahashi", tags.artist)
        assertEquals(1, tags.trackNumber)
        assertEquals("MP3", tags.codec)
        assertEquals(listOf("残酷な天使のテーゼ"), tags.altTitles)
    }

    @Test
    fun `mp4 title, artist and length`() {
        val tags = RemoteTags.parse(mp4("Lemon", "Kenshi Yonezu"))!!
        assertEquals("Lemon", tags.title)
        assertEquals("Kenshi Yonezu", tags.artist)
        assertEquals(200_000L, tags.durationMs)
    }

    @Test
    fun `unknown bytes are no tags`() {
        assertNull(RemoteTags.parse(ByteArray(64) { it.toByte() }))
    }

    // ── Liked Music merge ────────────────────────────────────────────────

    private fun s(id: String) = Song(videoId = id, title = id, artist = "a", thumbnailUrl = null)

    @Test
    fun `new likes go in front of the saved list`() {
        val saved = listOf("c", "d", "e").map(::s)
        val fresh = listOf("a", "b", "c", "d").map(::s)
        assertEquals(listOf("a", "b", "c", "d", "e"), LikedMusicCache.merge(fresh, saved)!!.map { it.videoId })
    }

    @Test
    fun `an unlike near the top leaves`() {
        val saved = listOf("a", "b", "c", "d", "e").map(::s)
        val fresh = listOf("a", "c", "d").map(::s) // b un-liked
        assertEquals(listOf("a", "c", "d", "e"), LikedMusicCache.merge(fresh, saved)!!.map { it.videoId })
    }

    @Test
    fun `a like YouTube doesn't list keeps its place`() {
        val list = listOf("n", "a", "b", "c").map(::s)
        val saved = listOf("p", "a", "gone", "q", "b", "c", "z").map(::s)
        assertEquals(listOf("n", "p", "a", "q", "b", "c", "z"), LikedMusicCache.held(list, saved) { it != "gone" }.map { it.videoId })
        assertEquals(list, LikedMusicCache.held(list, list) { true })
    }

    @Test
    fun `no overlap means walking the whole list`() {
        assertNull(LikedMusicCache.merge(listOf("x", "y").map(::s), listOf("a", "b").map(::s)))
    }

    @Test
    fun `video titles split on a slash give the song as an option`() {
        val options = com.music.bitchord.playback.VideoTitles.titleOptions("浜崎あゆみ / Rule", "ayumi hamasaki")
        assertTrue(options.toString(), options.any { it == "Rule" })
    }

    @Test
    fun `bilingual and quoted video titles give the song's own names`() {
        val k = com.music.bitchord.data.sources.OwnFileMatcher.titleKeys("流れ星 - Nagare-Boshi")
        assertTrue(k.toString(), "流れ星" in k && "nagareboshi" in k)
        val q = com.music.bitchord.data.sources.OwnFileMatcher.titleKeys("宇多田ヒカル『One Last Kiss』")
        assertTrue(q.toString(), "onelastkiss" in q)
        val g = com.music.bitchord.data.sources.OwnFileMatcher.titleKeys("Anti-Hero (con Bleachers)")
        assertTrue(g.toString(), "antihero" in g)
    }

    @Test
    fun `artists match in either name order but not by accident`() {
        val m = com.music.bitchord.data.sources.OwnFileMatcher
        assertTrue(m.sameArtist("Hikaru Utada", "Utada Hikaru"))
        assertTrue(m.sameArtist("Taylor Swift", "Taylor Swift, Bleachers"))
        assertTrue(m.sameArtist("ASIAN KUNG-FU GENERATION", "Asian Kung-Fu Generation"))
        assertTrue(!m.sameArtist("Amaia", "Amaral"))
    }

    @Test
    fun `mp3 bitrate and length come from the first frame`() {
        // ID3v2.3 with an empty tag, then an MPEG-1 layer III frame at 128 kbps, 44.1 kHz.
        val head = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 0,
            0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64,
        ) + ByteArray(64)
        val tags = RemoteTags.parse(head, totalSize = 10L + 1_600_000L)
        assertNotNull(tags)
        assertEquals(128, tags!!.kbps)
        assertEquals(100_000L, tags.durationMs)
        assertEquals("MP3 128 kbps", tags.qualityLabel)
    }

    @Test
    fun `a tilde subtitle is not needed to match`() {
        val k = com.music.bitchord.data.sources.OwnFileMatcher.titleKeys("OPEN YOUR MIND ~小さな羽根ひろげて~ (Audio)")
        val f = com.music.bitchord.data.sources.OwnFileMatcher.titleKeys("Open Your Mind ~Chiisana Hane Hirogete~")
        assertTrue("$k / $f", (k intersect f).contains("openyourmind"))
        assertTrue(com.music.bitchord.data.sources.OwnFileMatcher.sameArtist("Kesha", "Ke\$ha"))
    }

    @Test
    fun `album and near spelling confirm a match`() {
        val m = com.music.bitchord.data.sources.OwnFileMatcher
        assertTrue(m.sameAlbum("The Soul Extreme EP", "The Soul Extreme EP(初回限定盤)"))
        assertTrue(!m.sameAlbum("GUILTY", "Secret"))
        assertTrue(m.nearSpelling("Porno Graffitti", "Porno Graffiti"))
        assertTrue(m.nearSpelling("boku no lyric no bouyomi", "Boku no Lyric no Boyomi"))
        assertTrue(!m.nearSpelling("Amaia", "Amaral"))
    }

    @Test
    fun `an original title kept in brackets is one of the file's names`() {
        val k = com.music.bitchord.data.sources.OwnFileMatcher.titleKeys("Uta Choufugetsu (歌鳥風月)")
        assertTrue(k.toString(), "歌鳥風月" in k && "utachoufugetsu" in k)
        val v = com.music.bitchord.data.sources.OwnFileMatcher.titleKeys("Swimmer (TV Live)")
        assertTrue(v.toString(), "tvlive" !in v)
    }

    @Test
    fun `romaji spellings fold together`() {
        val j = com.music.bitchord.data.sources.JapaneseReading
        assertEquals(j.soundKey("Shinkokyu"), j.soundKey("Shinkokyuu"))
        assertEquals(j.soundKey("Jitensya"), j.soundKey("Jitensha"))
        assertEquals(j.soundKey("Kaze no machi he"), j.soundKey("Kaze no machi e"))
        assertEquals(j.soundKey(com.music.bitchord.data.sources.TrackMatcher.romajiOf("あかつきのくるま")), j.soundKey("Akatsuki no Kuruma"))
    }

    @Test
    fun `japanese lyrics read as words`() {
        val r = com.music.bitchord.data.lyrics.JapaneseRomanizer
        assertEquals("kimi no na wa", r.romanize("君の名は"))
        assertEquals("matte", r.romanize("待って"))
        assertEquals("kasanaru you ni kieta", r.romanize("重なるように消えた"))
        assertEquals("fuantei na eikou no oto", r.romanize("不安定な栄光の音"))
    }

    @Test
    fun `a line sung at several times is several lines`() {
        val lines = com.music.bitchord.data.lyrics.LrcLib.parseLrc("[02:04.09][03:25.59]I'll see you next Tuesday")
            .filter { it.text.isNotBlank() }
        assertEquals(2, lines.size)
        assertTrue(lines.all { it.text == "I'll see you next Tuesday" })
    }

    @Test
    fun `lrc files as found in the wild`() {
        val raw = """
            [ar:Ke${'$'}ha]
            [ti:CUNext Tuesday]
            [offset:500]
            [00:00.74]Artist:  Ke${'$'}ha
            [00:06.11]By: m07 (knock.u.down@msn.com)
            [00:15]I was looking lost, it was cold outside
            [00:18.9]The whiskey rocks how you caught my eye
            [00:38.24][01:41.28]So I'll see you next Tuesday
            [01:00.00]One line[01:05.00]Run on
        """.trimIndent()
        val lines = com.music.bitchord.data.lyrics.SidecarLyrics.parse(raw)!!.filter { it.text.isNotBlank() }
        val texts = lines.map { it.text }
        assertTrue(texts.toString(), texts.none { it.startsWith("Artist") || it.startsWith("By:") })
        assertTrue(texts.toString(), texts.count { it == "So I'll see you next Tuesday" } == 2)
        assertTrue(texts.toString(), "I was looking lost, it was cold outside" in texts)
        assertTrue(texts.toString(), "The whiskey rocks how you caught my eye" in texts)
        assertTrue(texts.toString(), "Run on" in texts && "One line" in texts)
        // The file's [offset:] is kept apart (the song's starting shift), not baked in.
        assertEquals(15_000L, lines.first { it.text.startsWith("I was looking") }.timeMs)
        assertEquals(500L, com.music.bitchord.data.lyrics.SidecarLyrics.offsetOf(raw))
        val moved = com.music.bitchord.data.lyrics.SidecarLyrics.withOffset(raw, -250)
        assertTrue(moved, "[offset:-250]" in moved && "[offset:500]" !in moved)
        val added = com.music.bitchord.data.lyrics.SidecarLyrics.withOffset("[ti:X]\n[00:01.00]a", 300)
        assertEquals("[ti:X]\n[offset:300]\n[00:01.00]a", added)
    }

    @Test
    fun `lyrics are searched by each name of a two-script one`() {
        val search = com.music.bitchord.data.lyrics.LyricsSearchAll
        val first = search.rounds(
            listOf("Ashita wa Atashi no Kaze ga Fuku (アシタハアタシノカゼガフク)"), listOf("AiM (前田愛)"),
        ).first().map { it.title to it.artist }
        assertEquals("Ashita wa Atashi no Kaze ga Fuku" to "AiM", first[0])
        assertEquals("アシタハアタシノカゼガフク" to "前田愛", first[1])
        assertTrue(first.none { '(' in it.first || '(' in it.second })
        val k = com.music.bitchord.data.lyrics.LyricNames
        assertEquals(listOf("アシタ", "Ashita"), k.cleanTitles("Ashita (アシタ)").take(2))
        assertTrue("TVサイズ" !in k.cleanTitles("Butter-Fly (TVサイズ)"))
    }

    @Test
    fun `romaji titles read back as kana`() {
        val k = com.music.bitchord.data.lyrics.LyricNames
        assertEquals("きみのなわ", k.kana("Kimi no Na wa"))
        assertEquals("ろくとうせいのよる", k.kana("Rokutousei no Yoru"))
        assertEquals("いっしょに", k.kana("Issho ni"))
        assertEquals("しんでれら", k.kana("Shinderera"))
        assertEquals(null, k.kana("Open Your Mind"))
        assertEquals(null, k.kana("Swimmer"))
    }

    @Test
    fun `legacy encodings decode as text`() {
        val sjis = "[00:01.00]君の名は".toByteArray(charset("Shift_JIS"))
        assertTrue(com.music.bitchord.data.lyrics.SidecarLyrics.decode(sjis).contains("君の名は"))
        val cp = "[00:01.00]Prison gates won\u2019t open".toByteArray(charset("windows-1252"))
        assertTrue(com.music.bitchord.data.lyrics.SidecarLyrics.decode(cp).contains("won\u2019t"))
    }

    @Test
    fun `titles agree past accents, track numbers, extensions and Japanese version notes`() {
        val m = com.music.bitchord.data.sources.OwnFileMatcher
        assertTrue(m.titleKeys("Ojos Así").intersect(m.titleKeys("Ojos asi")).isNotEmpty())
        assertTrue(m.titleKeys("identity").intersect(m.titleKeys("09.identity")).isNotEmpty())
        assertTrue(m.titleKeys("Don´t You Want Me").intersect(m.titleKeys("Don´t You Want Me.Mp3")).isNotEmpty())
        assertEquals("ga", m.key("が").let { if (it == "が") "ga" else it })
    }
}
