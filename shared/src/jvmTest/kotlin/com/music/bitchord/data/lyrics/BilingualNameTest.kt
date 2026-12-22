package com.music.bitchord.data.lyrics

import com.music.bitchord.data.lyrics.LyricsRepository.Spelling
import kotlin.test.assertEquals
import kotlin.test.Test

class BilingualNameTest {
    private fun same(vararg names: String) = names.forEach { assertEquals(listOf(it), BilingualName.split(it)) }

    @Test
    fun `the bracketed name is a name of its own`() {
        assertEquals(
            listOf("Ashita wa Atashi no Kaze ga Fuku", "アシタハアタシノカゼガフク"),
            BilingualName.split("Ashita wa Atashi no Kaze ga Fuku (アシタハアタシノカゼガフク)"),
        )
        assertEquals(listOf("AiM", "前田愛"), BilingualName.split("AiM (前田愛)"))
        assertEquals(listOf("六等星の夜", "Rokutousei no Yoru"), BilingualName.split("六等星の夜（Rokutousei no Yoru）"))
        assertEquals(
            listOf("Digimon Tamers Original Soundtrack", "デジモンテイマーズ オリジナルサウンドトラック"),
            BilingualName.split("Digimon Tamers Original Soundtrack (デジモンテイマーズ オリジナルサウンドトラック)"),
        )
    }

    @Test
    fun `a version or a credit is not another name`() = same(
        "Butter-Fly", "Butter-Fly (tri. Version)", "Butter-Fly (TV size)", "Butter-Fly (TVサイズ)",
        "Butter-Fly (アコースティック・バージョン)", "Butter-Fly (ヒカリ・バージョン)", "Album (初回限定盤)", "Brave Heart (カラオケ)",
        "夢 (Live at Budokan)", "夢 (Remix)", "夢 (feat. Ken)", "Hinata (CV: 水樹奈々)", "Song (アニメ「X」主題歌)", "Yume (Dream)", "(アシタ)", "",
    )

    @Test
    fun `a version stays on both names`() {
        assertEquals(listOf("Ashita (TV size)", "明日 (TV size)"), BilingualName.split("Ashita (明日) (TV size)"))
        assertEquals(
            listOf("Butterfly Version", "バタフライ・バージョン"),
            BilingualName.split("Butterfly Version (バタフライ・バージョン)"),
        )
    }

    @Test
    fun `several artists keep their order`() {
        assertEquals(listOf("Yuumao, Ayumu", "ゆうまお, あゆむ"), BilingualName.split("Yuumao (ゆうまお), Ayumu (あゆむ)"))
        assertEquals(listOf("AiM, Wada", "前田愛, Wada"), BilingualName.split("AiM (前田愛), Wada"))
        assertEquals(listOf("Hello, World", "ハロー・ワールド"), BilingualName.split("Hello, World (ハロー・ワールド)"))
    }

    @Test
    fun `one script first, then mixed`() {
        assertEquals(
            listOf(Spelling("Ashita", "AiM"), Spelling("明日", "前田愛"), Spelling("明日", "AiM"), Spelling("Ashita", "前田愛")),
            BilingualName.expand(listOf(Spelling("Ashita (明日)", "AiM (前田愛)"))),
        )
        assertEquals(listOf(Spelling("Ashita", ""), Spelling("明日", "")), BilingualName.pairs(listOf("Ashita (明日)"), emptyList()))
        assertEquals(listOf(Spelling("Halo", "Beyoncé")), BilingualName.expand(listOf(Spelling("Halo", "Beyoncé"))))
    }

    @Test
    fun `the album goes in the script of the title`() {
        assertEquals("歌", BilingualName.matching("Uta (歌)", "明日"))
        assertEquals("Uta", BilingualName.matching("Uta (歌)", "Ashita"))
        assertEquals("Best (Deluxe)", BilingualName.matching("Best (Deluxe)", "明日"))
    }

    @Test
    fun `a decomposed name is the same name`() {
        val decomposed = "カセ\u3099"
        assertEquals(listOf("Kaze", "カゼ"), BilingualName.split("Kaze ($decomposed)"))
        assertEquals(listOf("カゼ"), BilingualName.splitAll(listOf(decomposed, "カゼ")))
    }
}
