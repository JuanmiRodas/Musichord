package com.music.bitchord

import com.music.bitchord.data.names.AutoLatin
import com.music.bitchord.data.names.DisplayNames
import com.music.bitchord.data.names.OfficialNames
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Every title in another script is shown as "Romaji (原文)", whoever wrote it. */
class DisplayNamesTest {

    /** What the dictionary reads, for the names below. */
    private val readings = mapOf(
        "カーマイン" to "Kaamain",
        "感謝。" to "Kansha",
        "負けないで" to "Makenaide",
        "曇天" to "Donten",
        "少年ハート" to "Shounen haato",
        "宇宙" to "Uchuu",
        "浜崎あゆみ" to "Hamasaki ayumi",
        "SAKURAドロップス" to "SAKURA doroppusu",
        "夢であるように" to "Yume de aru you ni",
        "BOYS BE BRAVE ～少年よ勇気を持て～" to "BOYS BE BRAVE ~Shounen yo yuuki wo mote~",
        "風にきえないで" to "Kaze ni kienaide",
        "彼方" to "Kanata",
        "炎" to "Honoo",
    )

    @Before
    fun setUp() {
        DisplayNames.latin = { _, original, _ -> readings[original]?.let { DisplayNames.Latin(it, guessed = true) } }
        DisplayNames.reads = { original, latin, _ -> readings[original]?.let { OfficialNames.soundsLike(it, latin) } }
    }

    @After
    fun tearDown() {
        DisplayNames.latin = null
        DisplayNames.reads = null
        DisplayNames.yours = null
    }

    private fun shown(title: String, expected: String, upload: Boolean = false) =
        assertEquals(expected, DisplayNames.title(title, "Someone", upload))

    @Test
    fun `YouTube Music's title is turned round`() {
        shown("カーマイン - Carmine", "Carmine (カーマイン)")
        shown("感謝。 - Kansha", "Kansha (感謝。)")
        shown("少年ハート - Shonen Heart", "Shonen Heart (少年ハート)")
        shown("Kansha - 感謝。", "Kansha (感謝。)")
        shown("SAKURAドロップス (Sakura Drops)", "Sakura Drops (SAKURAドロップス)")
        // Read otherwise than the dictionary has it, but romaji all the same.
        shown("宇宙 - Sora", "Sora (宇宙)")
        assertEquals("Carmine (カーマイン)", DisplayNames.album("カーマイン - Carmine", "Someone"))
    }

    @Test
    fun `your files' titles stay as they are`() {
        shown("Kansha (感謝。)", "Kansha (感謝。)")
        shown("Kaze ni Kienaide (風にきえないで) (Live)", "Kaze ni Kienaide (風にきえないで) (Live)")
        shown("Trill -starless night ver.- (トリル -starless night ver.-)", "Trill -starless night ver.- (トリル -starless night ver.-)")
        shown("Shining ray", "Shining ray")
        shown("Suberidai / Slide (すべり台)", "Suberidai / Slide (すべり台)")
        shown("Kataomoi - From THE FIRST TAKE (カタオモイ - From THE FIRST TAKE)", "Kataomoi - From THE FIRST TAKE (カタオモイ - From THE FIRST TAKE)")
    }

    @Test
    fun `a title with no Latin form gets its romaji`() {
        shown("負けないで", "Makenaide (負けないで)")
        shown("夢であるように (DEEN The Best DX)", "Yume de aru you ni (夢であるように) (DEEN The Best DX)")
        shown("BOYS BE BRAVE ～少年よ勇気を持て～", "BOYS BE BRAVE ~Shounen yo yuuki wo mote~ (BOYS BE BRAVE ～少年よ勇気を持て～)")
        shown("彼方 - From THE FIRST TAKE", "Kanata (彼方) - From THE FIRST TAKE")
        // Not read yet: as it came, till it is.
        shown("風", "風")
    }

    @Test
    fun `a translation gives way to the romaji`() {
        shown("曇天 - A Cloudy Sky", "Donten (曇天)")
    }

    @Test
    fun `a version note is said once, at the end`() {
        shown(
            "風にきえないで (\"True\" Mix) (Remastered 2022) - Kazenikienaide (\"True\" Mix) (Remastered 2022)",
            "Kazenikienaide (風にきえないで) (\"True\" Mix) (Remastered 2022)",
        )
        shown("彼方 - From THE FIRST TAKE - Kanata - From THE FIRST TAKE", "Kanata (彼方) - From THE FIRST TAKE")
        shown("感謝。 - Kansha (feat. X)", "Kansha (感謝。) (feat. X)")
        shown("感謝。 - Kansha (feat. 坂本龍一)", "Kansha (感謝。) (feat. 坂本龍一)")
        shown("負けないで (Live)", "Makenaide (負けないで) (Live)")
    }

    @Test
    fun `an upload's singer is not taken for the song's name`() {
        shown("浜崎あゆみ - SURREAL", "浜崎あゆみ - SURREAL", upload = true)
        shown("浜崎あゆみ / Greatful days", "浜崎あゆみ / Greatful days")
        shown("Aimer - 炎", "Aimer - 炎")
        shown("感謝。 - Kansha", "Kansha (感謝。)", upload = true)
    }

    @Test
    fun `signs keep the spaces the title has`() {
        assertEquals("Natsu o matsu seiru (ho) no you ni", AutoLatin.spaced("夏を待つセイル (帆)のように", "Natsu o matsu seiru ( ho) no you ni"))
        assertEquals("My Baby Grand ～nukumori ga hoshikute～", AutoLatin.spaced("My Baby Grand ～ぬくもりが欲しくて～", "My Baby Grand ～ nukumori ga hoshikute～"))
        assertEquals("Buraddi・paatii! ima", AutoLatin.spaced("ブラッディ・パーティー!今", "Buraddi ・ paatii! ima"))
    }

    @Test
    fun `the name you gave goes before any other`() {
        DisplayNames.yours = { _, original, _ -> "Homura".takeIf { "炎" in original } }
        shown("炎", "Homura (炎)")
        shown("炎 - Flame", "Homura (炎)")
        shown("Honoo (炎)", "Homura (炎)")
    }
}
