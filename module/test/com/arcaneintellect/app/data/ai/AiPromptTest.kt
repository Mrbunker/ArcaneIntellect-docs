package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 批量翻译提示词的构建与解析（设计稿 §6.2）。 */
class AiPromptTest {

    @Test
    fun dedicatedModelPreservesTrackNumbersAndRejectsEchoes() {
        val src = "01. 耳かきをしてあげるね"
        assertTrue(AiPrompt.hyMtUserPrompt(src).endsWith("\n\n$src"))
        assertEquals("01. 我来帮你掏耳朵", AiPrompt.parseHyMt("01. 我来帮你掏耳朵", src))
        assertNull(AiPrompt.parseHyMt(src, src))
    }

    @Test
    fun `标点和宽度变化或残留原句的轻微改字应触发重试`() {
        val src = "第３話：雨の音を聞きながら眠る"
        for (copy in listOf("第3話 雨の音を聞きながら眠る！", "第3话：雨の音を听きながら眠る")) {
            assertNull(AiPrompt.parseSingle(copy, src))
            assertNull(AiPrompt.parseBatch("1|$copy", setOf(1), mapOf(1 to src)))
        }
        assertNull(AiPrompt.parseSingle("おやすみなさぃ", "おやすみなさい"))
        assertNull(AiPrompt.parseSingle("今日はいい天气だね", "今日はいい天気だね"))
        assertEquals("ミオ的声音", AiPrompt.parseSingle("ミオ的声音", "ミオの声"))
        assertEquals("温泉旅馆", AiPrompt.parseSingle("温泉旅馆", "温泉の旅館"))
        assertEquals("さくら的声音", AiPrompt.parseSingle("さくら的声音", "さくらの声"))
    }

    @Test
    fun `部分回显或漏行时保留原编号上的合格译文`() {
        val originals = mapOf(1 to "目を閉じて", 2 to "雨の音を聞く", 3 to "朝まで", 4 to "ありがとう")
        val output = "4|谢谢\n2|雨の音を聞く！\n1|闭上眼睛"
        assertEquals(mapOf(4 to "谢谢", 1 to "闭上眼睛"),
            AiPrompt.parseRows(output, originals.keys, originals))
        assertNull(AiPrompt.parseBatch(output, originals.keys, originals))
    }

    @Test
    fun `日文原样回显不得缓存为成功译文`() {
        val src = "雨の音を聞きながら眠る"
        assertNull(AiPrompt.parseBatch("1|$src", setOf(1), mapOf(1 to src)))
        assertNull(AiPrompt.parseSingle("1|$src", src))
        assertNull(AiPrompt.parseSingle(src, src))
        assertEquals("听着雨声入睡", AiPrompt.parseSingle("1|听着雨声入睡", src))
    }

    @Test
    fun `systemPrompt 按模式返回并要求简体中文编号输出`() {
        val short = AiPrompt.systemPrompt(AiPromptMode.SHORT)
        val lyrics = AiPrompt.systemPrompt(AiPromptMode.LYRICS)
        assertTrue(lyrics.contains("字幕"))
        for (prompt in listOf(short, lyrics)) {
            assertTrue(prompt.contains("简体中文"))
            assertTrue(prompt.contains("编号"))
            assertTrue(prompt.contains("竖线"))
        }
        assertEquals(AiPrompt.SHORT_SYSTEM, short)
        assertEquals(AiPrompt.LYRICS_SYSTEM, lyrics)
    }

    @Test
    fun `userPrompt 每条一行 编号竖线原文 且压平换行`() {
        val msg = AiPrompt.userPrompt(
            listOf(
                AiPromptItem(1, "タイトル"),
                AiPromptItem(2, "一行目\n二行目\r\n三行目")
            )
        )
        assertEquals("1|タイトル\n2|一行目 二行目  三行目", msg)
    }

    @Test
    fun `maxTokensFor 有下限与上限`() {
        assertEquals(256, AiPrompt.maxTokensFor(emptyList()))
        assertEquals(259, AiPrompt.maxTokensFor(listOf(AiPromptItem(1, "あ")))) // 1 字 × 3 + 256
        assertEquals(556, AiPrompt.maxTokensFor(listOf(AiPromptItem(1, "あ".repeat(100)))))
        assertEquals(1024, AiPrompt.maxTokensFor(listOf(AiPromptItem(1, "あ".repeat(2000)))))
    }

    // ─────────────────────────── parseBatch ───────────────────────────

    @Test
    fun `parseBatch 解析标准编号输出`() {
        val out = AiPrompt.parseBatch(
            "1|秘密的标题\n2|第二行",
            expected = setOf(1, 2),
            originals = mapOf(1 to "秘密のタイトル", 2 to "二行目")
        )
        assertEquals(mapOf(1 to "秘密的标题", 2 to "第二行"), out)
    }

    @Test
    fun `parseBatch 兼容全角竖线 冒号 点号 顿号 与前后空白`() {
        val out = AiPrompt.parseBatch(
            "  1 ｜ 甲 \n2：乙\n3. 丙\n4、丁",
            expected = setOf(1, 2, 3, 4)
        )
        assertEquals(mapOf(1 to "甲", 2 to "乙", 3 to "丙", 4 to "丁"), out)
    }

    @Test
    fun `parseBatch 先剥掉 think 段再解析`() {
        val out = AiPrompt.parseBatch(
            "<think>1|别用这个</think>\n1|真正的译文",
            expected = setOf(1)
        )
        assertEquals(mapOf(1 to "真正的译文"), out)
    }

    @Test
    fun `parseBatch 清洗模型加的外层引号`() {
        val out = AiPrompt.parseBatch("1|「翻译结果」", setOf(1), mapOf(1 to "原文"))
        assertEquals("翻译结果", out?.get(1))
    }

    @Test
    fun `parseBatch 缺行 空译文 空输出一律返回 null`() {
        assertNull(AiPrompt.parseBatch("1|甲", expected = setOf(1, 2)))
        assertNull(AiPrompt.parseBatch("1|甲\n2|   ", expected = setOf(1, 2)))
        assertNull(AiPrompt.parseBatch("    ", expected = setOf(1)))
        assertNull(AiPrompt.parseBatch("<think>没头没尾", expected = setOf(1)))
    }

    @Test
    fun `parseBatch 忽略期望外的编号与解释行 重复编号保留第一次`() {
        val out = AiPrompt.parseBatch(
            "以下是翻译结果：\n1|第一次\n1|第二次\n2|乙\n99|多余的",
            expected = setOf(1, 2)
        )
        assertEquals(mapOf(1 to "第一次", 2 to "乙"), out)
    }

    @Test
    fun `parseBatch 期望集合为空时返回空表`() {
        assertEquals(emptyMap<Int, String>(), AiPrompt.parseBatch("任何内容", emptySet()))
    }

    // ─────────────────────────── parseSingle ───────────────────────────

    @Test
    fun `parseSingle 优先取带编号的行`() {
        assertEquals("译文", AiPrompt.parseSingle("1|译文", "原文"))
        assertEquals("译文", AiPrompt.parseSingle("说明文字\n1｜译文", "原文"))
    }

    @Test
    fun `parseSingle 无编号时取第一行并去掉常见前缀`() {
        assertEquals("秘密", AiPrompt.parseSingle("译文：秘密", "秘密の"))
        assertEquals("秘密", AiPrompt.parseSingle("翻译: 秘密", "秘密の"))
        assertEquals("秘密", AiPrompt.parseSingle("中文：秘密", "秘密の"))
        assertEquals("秘密", AiPrompt.parseSingle("<think>想想</think>\n秘密", "秘密の"))
    }

    @Test
    fun `parseSingle 空或纯思考返回 null`() {
        assertNull(AiPrompt.parseSingle("", "原文"))
        assertNull(AiPrompt.parseSingle("   \n ", "原文"))
        assertNull(AiPrompt.parseSingle("<think>只有思考</think>", "原文"))
        assertNull(AiPrompt.parseSingle("译文：", "原文"))
        assertNull(AiPrompt.parseSingle("我来翻译：\n\n闭上眼睛", "目を閉じて"))
    }

    @Test
    fun `提示词常量与预算不变量`() {
        assertTrue(AiPrompt.PROMPT_VERSION >= 1)
        assertTrue(AiPrompt.MAX_BATCH_ITEMS in 8..12)
        assertTrue(AiPrompt.MAX_BATCH_CHARS in 300..600)
        assertTrue(AiPrompt.BATCH_WINDOW_MS in 100..400)
        assertNotNull(AiPromptMode.values().firstOrNull { it == AiPromptMode.SHORT })
    }
}
