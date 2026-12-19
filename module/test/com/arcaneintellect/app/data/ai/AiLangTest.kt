package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** 文本判断与清洗纯函数（设计稿 §6.1 / §12.1）。 */
class AiLangTest {

    // ─────────────────────────── hasKana / needsTranslation ───────────────────────────

    @Test
    fun `假名判定覆盖平假名 片假名 半角假名与长音符`() {
        assertEquals(true, AiLang.hasKana("あいう"))            // 平假名
        assertEquals(true, AiLang.hasKana("アイウ"))            // 片假名
        assertEquals(true, AiLang.hasKana("ｱｲｳ"))            // 半角片假名
        assertEquals(true, AiLang.hasKana("ラブリー"))          // 长音符 U+30FC
        assertEquals(true, AiLang.hasKana("ㇰ"))                // 片假名扩展
    }

    @Test
    fun `纯汉字 中文 英文 数字与符号不算需要翻译`() {
        assertFalse(AiLang.hasKana("漢字タイトル".replace("タイトル", "")))
        assertFalse(AiLang.hasKana("简体中文标题"))
        assertFalse(AiLang.hasKana("RJ123456"))
        assertFalse(AiLang.hasKana("abc-123_♪"))
        assertFalse(AiLang.hasKana("。！？…【】"))
    }

    @Test
    fun `needsTranslation 只对含假名的非空文本返回 true`() {
        assertEquals(false, AiLang.needsTranslation(""))
        assertEquals(false, AiLang.needsTranslation("   \n\t "))
        assertEquals(false, AiLang.needsTranslation("中文标题"))
        assertEquals(false, AiLang.needsTranslation("【简体中文】中文"))
        assertEquals(true, AiLang.needsTranslation(" 彼女の秘密 "))
        assertEquals(true, AiLang.needsTranslation("【简体中文】タイトル"))
    }

    // ─────────────────────────── stripThinking ───────────────────────────

    @Test
    fun `stripThinking 去掉成对思考段并保留正文`() {
        assertEquals("你好", AiLang.stripThinking("<think>思考中……</think>你好"))
        assertEquals("你好", AiLang.stripThinking("<think>第一步</think><think>第二步</think>你好"))
        assertEquals("A B", AiLang.stripThinking("<THINK>大写标签</Think>A B"))
    }

    @Test
    fun `stripThinking 丢弃未闭合思考段及残缺闭合标签之前的内容`() {
        assertEquals("", AiLang.stripThinking("<think>还没想完"))
        assertEquals("正文", AiLang.stripThinking("正文<think>还没想完"))
        assertEquals("正文", AiLang.stripThinking("思考尾巴</think>正文"))
        assertEquals("正常文本", AiLang.stripThinking("  正常文本  "))
    }

    // ─────────────────────────── cleanTranslation ───────────────────────────

    @Test
    fun `cleanTranslation 去掉模型擅自加的外层引号但尊重原文自带的引号`() {
        assertEquals("秘密", AiLang.cleanTranslation("「秘密」", "秘密"))
        assertEquals("秘密", AiLang.cleanTranslation("『秘密』", "秘密"))
        assertEquals("「秘密」", AiLang.cleanTranslation("「秘密」", "「秘密」"))
        // 只有一边的引号无法配对，保留原样
        assertEquals("「只有一边", AiLang.cleanTranslation("「只有一边", "原"))
        assertEquals("", AiLang.cleanTranslation("  ", "原"))
        assertEquals("普通译文", AiLang.cleanTranslation("  普通译文  ", "原"))
    }

    // ─────────────────────────── splitSuffix / stripSuffix ───────────────────────────

    @Test
    fun `splitSuffix 拆出主体与扩展名`() {
        assertEquals("foo" to ".mp3", AiLang.splitSuffix("foo.mp3"))
        assertEquals("a.b" to ".c", AiLang.splitSuffix("a.b.c"))
        assertEquals("作品" to ".flac", AiLang.splitSuffix("作品.flac"))
        assertEquals("noext" to null, AiLang.splitSuffix("noext"))
    }

    @Test
    fun `splitSuffix 对过长 含空白 首尾点 的伪扩展名不拆`() {
        assertEquals("a.toolongext" to null, AiLang.splitSuffix("a.toolongext"))
        assertEquals("a. mp3" to null, AiLang.splitSuffix("a. mp3"))
        assertEquals(".hidden" to null, AiLang.splitSuffix(".hidden"))
        assertEquals("trailing." to null, AiLang.splitSuffix("trailing."))
        assertEquals("无扩展名" to null, AiLang.splitSuffix("无扩展名"))
    }

    @Test
    fun `stripSuffix 返回主体`() {
        assertEquals("001 开场", AiLang.stripSuffix("001 开场.mp3"))
        assertEquals("没有点", AiLang.stripSuffix("没有点"))
    }

    // ─────────────────────────── cleanAsrText ───────────────────────────

    @Test
    fun `cleanAsrText 去掉特殊标签并压缩空白`() {
        assertEquals("こんにちは", AiLang.cleanAsrText("<|ja|>こんにちは<|NEUTRAL|><|Speech|>"))
        assertEquals("hello world", AiLang.cleanAsrText("  hello   \n  world  "))
        assertEquals("前 中 后", AiLang.cleanAsrText("<|zh|>前<|EMO_UNKNOWN|> 中 <|BGM|>后"))
    }

    @Test
    fun `cleanAsrText 不吞掉未闭合的尖括号`() {
        assertEquals("a <| b", AiLang.cleanAsrText("a  <|  b"))
        assertEquals("1<2", AiLang.cleanAsrText("1<2"))
        assertNull(null)
    }
}
