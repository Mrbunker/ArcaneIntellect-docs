package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ASR 语音段 → 字幕行的合并（设计稿 §7.3）。 */
class AiLyricsMergeTest {

    @Test
    fun `丢弃有效字符不足的噪声段并清洗标签`() {
        val lines = AiLyricsMerge.merge(
            listOf(
                AiAsrSegment(0, 500, "<|ja|>あ<|NEUTRAL|>"), // 1 字：丢弃
                AiAsrSegment(600, 900, "  。  "),              // 纯标点：丢弃
                AiAsrSegment(1000, 3000, "<|ja|>君のことが好き<|Speech|>")
            )
        )
        assertEquals(1, lines.size)
        assertEquals("君のことが好き", lines[0].original)
        assertEquals(1000L, lines[0].startMs)
    }

    @Test
    fun `段内按句末标点切分并按字符位置估算时间`() {
        val lines = AiLyricsMerge.merge(
            listOf(AiAsrSegment(1000, 3000, "あいう。えお。"))
        )
        assertEquals(2, lines.size)
        assertEquals("あいう。", lines[0].original)
        assertEquals("えお。", lines[1].original)
        assertEquals(1000L, lines[0].startMs)
        // 第一段 4 字符 / 两段合计 7 字符 → 1000 + 2000 * 4 / 7 = 2142
        assertEquals(2142L, lines[1].startMs)
    }

    @Test
    fun `没有标点的超长句按最大字数硬切`() {
        val text = "あ".repeat(AiLyricsMerge.MAX_LINE_CHARS + 5)
        val lines = AiLyricsMerge.merge(listOf(AiAsrSegment(0, 10_000, text)))
        assertEquals(2, lines.size)
        assertEquals(AiLyricsMerge.MAX_LINE_CHARS, lines[0].original.length)
        assertEquals(5, lines[1].original.length)
    }

    @Test
    fun `结果按开始时间升序`() {
        val lines = AiLyricsMerge.merge(
            listOf(
                AiAsrSegment(5000, 6000, "後半の歌詞"),
                AiAsrSegment(1000, 2000, "前半の歌詞")
            )
        )
        assertEquals(listOf("前半の歌詞", "後半の歌詞"), lines.map { it.original })
        assertEquals(listOf(1000L, 5000L), lines.map { it.startMs })
    }

    @Test
    fun `三秒内相邻重复行合并 超过三秒保留`() {
        val near = AiLyricsMerge.merge(
            listOf(
                AiAsrSegment(0, 1000, "同じ台詞"),
                AiAsrSegment(1000, 2000, "同じ台詞")
            )
        )
        assertEquals(1, near.size)

        val far = AiLyricsMerge.merge(
            listOf(
                AiAsrSegment(0, 1000, "同じ台詞"),
                AiAsrSegment(5000, 6000, "同じ台詞")
            )
        )
        assertEquals(2, far.size)
    }

    @Test
    fun `最多保留五百行`() {
        val segments = (0 until 600).map { i ->
            AiAsrSegment(i * 100L, i * 100L + 80L, "台詞${i}番")
        }
        val lines = AiLyricsMerge.merge(segments)
        assertEquals(AiLyricsMerge.MAX_LINES, lines.size)
        assertEquals("台詞0番", lines.first().original)
        assertEquals("台詞499番", lines.last().original)
    }

    @Test
    fun `空输入返回空表`() {
        assertTrue(AiLyricsMerge.merge(emptyList()).isEmpty())
    }

    @Test
    fun `段起止相同或倒挂时不产生负时间`() {
        val lines = AiLyricsMerge.merge(
            listOf(AiAsrSegment(-500, -100, "テスト行"), AiAsrSegment(2000, 1000, "別の台詞"))
        )
        assertEquals(2, lines.size)
        assertEquals(0L, lines[0].startMs)
        assertEquals(2000L, lines[1].startMs)
    }

    @Test
    fun `effectiveLength 只数字母 数字 汉字与假名`() {
        assertEquals(3, AiLyricsMerge.effectiveLength("あ。い！う"))
        assertEquals(0, AiLyricsMerge.effectiveLength("。。。 ！！"))
        assertEquals(4, AiLyricsMerge.effectiveLength("abc1"))
        assertEquals(2, AiLyricsMerge.effectiveLength("漢字"))
    }
}
