package io.github.ccch1mneyyy.dsh_app.notify

import io.github.ccch1mneyyy.dsh_app.phone.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the 小米通知岛 template ([MiIslandTemplate]): the compact areas (ticker / AOD /
 * the big island's with- or without-progress state) use a short state word, never the full
 * conversation title or body; a blank chip shows a fixed word; the expanded card keeps the full
 * title and line; there is no outer-glow field; and every cut (including the 3072-byte trim) lands
 * on a code-point boundary, never splitting an emoji / surrogate pair. Pure JVM (no Android).
 */
class MiIslandTemplateTest {

    private fun parse(json: String): Map<*, *> = Json.parse(json) as Map<*, *>

    private fun Map<*, *>.obj(key: String): Map<*, *> = this[key] as Map<*, *>

    private fun paramV2(json: String): Map<*, *> = parse(json).obj("param_v2")

    /** Fails if [s] has an unpaired (lone) surrogate, i.e. a split emoji / code point. */
    private fun assertNoLoneSurrogate(s: String) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                Character.isHighSurrogate(c) -> {
                    assertTrue("high surrogate at end in '$s'", i + 1 < s.length && Character.isLowSurrogate(s[i + 1]))
                    i += 2
                }
                else -> {
                    assertFalse("lone low surrogate in '$s'", Character.isLowSurrogate(c))
                    i += 1
                }
            }
        }
    }

    @Test
    fun compactAreasUseTheShortStateWordNotTheFullTitle() {
        val longTitle = "把这套登录流程从开始到部署全都检查一遍并修复所有问题"
        val json = MiIslandTemplate.json(longTitle, "正在干活", "干活中", null, true)
        val p = paramV2(json)
        assertEquals("干活中", p["ticker"])
        assertEquals("干活中", p["aodTitle"])
        assertNotEquals(longTitle, p["ticker"])
        // The expanded card keeps the full title and the line.
        val base = p.obj("baseInfo")
        assertEquals(longTitle, base["title"])
        assertEquals("正在干活", base["content"])
        // No outer-glow field, and certainly not written empty.
        assertFalse(json.contains("outEffectSrc"))
        assertFalse(json.contains("outer_glow"))
    }

    @Test
    fun progressStateUsesTheShortWordAndAFixedPercentage() {
        val json = MiIslandTemplate.json("修复登录页", "正在部署到生产环境", "部署中", 42, true)
        val big = paramV2(json).obj("param_island").obj("bigIslandArea")
        val progressText = big.obj("progressTextInfo")
        assertEquals(42, (progressText.obj("progressInfo")["progress"] as Number).toInt())
        assertEquals(true, progressText.obj("progressInfo")["isCCW"])
        // Compact text: short word + fixed percentage, never the variable body.
        assertEquals("部署中", progressText.obj("textInfo")["title"])
        assertEquals("42%", progressText.obj("textInfo")["content"])
        assertNull(big["imageTextInfoRight"])
    }

    @Test
    fun noProgressStateShowsTheShortRightHandWord() {
        val json = MiIslandTemplate.json("修复登录页", "", "已完成", null, false)
        val big = paramV2(json).obj("param_island").obj("bigIslandArea")
        assertNull(big["progressTextInfo"])
        assertEquals("已完成", big.obj("imageTextInfoRight").obj("textInfo")["title"])
        assertEquals(false, paramV2(json)["updatable"])
    }

    @Test
    fun compactFieldsNeverCarryTheLongTitleOrBody() {
        val title = "这是很长很长的私人会话标题不应出现在紧凑区"
        val body = "这是很长的正文内容也不应进入紧凑进度区"
        // Without progress: right text is the short word only, no body.
        val p1 = paramV2(MiIslandTemplate.json(title, body, "干活中", null, true))
        assertEquals("干活中", p1["ticker"])
        assertEquals("干活中", p1["aodTitle"])
        val right = p1.obj("param_island").obj("bigIslandArea").obj("imageTextInfoRight").obj("textInfo")
        assertEquals("干活中", right["title"])
        assertNull(right["content"])
        assertEquals(title, p1.obj("baseInfo")["title"]) // the expanded card still has it
        // With progress: fixed percentage, not the body.
        val pt = paramV2(MiIslandTemplate.json(title, body, "部署中", 42, true))
            .obj("param_island").obj("bigIslandArea").obj("progressTextInfo").obj("textInfo")
        assertEquals("部署中", pt["title"])
        assertEquals("42%", pt["content"])
    }

    @Test
    fun englishChipsAreNotTruncatedMidWord() {
        for (word in listOf("Working", "Thinking", "Helpers", "Tidying", "Approve", "Reply", "Done", "Failed")) {
            assertEquals(word, MiIslandTemplate.compactWord(word))
        }
    }

    @Test
    fun blankChipUsesAFixedWordNotTheTitle() {
        assertEquals(MiIslandTemplate.FALLBACK_WORD, MiIslandTemplate.compactWord(""))
        assertEquals(MiIslandTemplate.FALLBACK_WORD, MiIslandTemplate.compactWord("   "))
        assertEquals("完成", MiIslandTemplate.compactWord("完成"))
    }

    @Test
    fun truncationNeverSplitsASurrogatePair() {
        // "a😀b😀c": 5 code points, 7 UTF-16 units. A UTF-16 cut at 3 units would split the first emoji.
        val s = "a😀b😀c"
        assertEquals("a😀", MiIslandTemplate.takeCodePoints(s, 2))
        assertEquals("a😀b", MiIslandTemplate.takeCodePoints(s, 3))
        assertEquals("a😀b😀c", MiIslandTemplate.takeCodePoints(s, 5))
        for (n in 0..6) assertNoLoneSurrogate(MiIslandTemplate.takeCodePoints(s, n))
    }

    @Test
    fun anOverlongTitleIsTrimmedWithinTheByteCapOnCodePointBoundaries() {
        val huge = "标".repeat(2000)
        val json = MiIslandTemplate.json(huge, "", "思考中", null, true)
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= MiIslandTemplate.PARAM_MAX_BYTES)
        val p = paramV2(json)
        assertEquals("思考中", p["ticker"])
        assertTrue((p.obj("baseInfo")["title"] as String).length < huge.length)
    }

    @Test
    fun anOverlongEmojiTitleTrimmedAtTheByteCapHasNoSplitSurrogate() {
        val title = "前缀" + "😀".repeat(2000)
        val json = MiIslandTemplate.json(title, "", "思考中", null, true)
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= MiIslandTemplate.PARAM_MAX_BYTES)
        val baseTitle = paramV2(json).obj("baseInfo")["title"] as String
        assertNoLoneSurrogate(baseTitle)
        assertEquals("思考中", paramV2(json)["ticker"])
    }
}
