package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** AI 识别字幕（原文 + 时间轴）的存储（设计稿 §7.4）。 */
class AiLyricsStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        AiLyricsStore.initForTest(tmp.root)
    }

    private val track = "main/01.mp3"
    private val lines = listOf(
        AiLyricLine(0, "君のことが好き"),
        AiLyricLine(2500, "ずっと好きだった"),
        AiLyricLine(5000, "これからも")
    )

    @Test
    fun `保存并读取字幕行`() {
        AiLyricsStore.save("RJ000001", 1, track, "sensevoice-small-int8", lines)
        assertTrue(AiLyricsStore.hasLyrics("RJ000001", 1, track))
        assertEquals(lines, AiLyricsStore.load("RJ000001", 1, track))
    }

    @Test
    fun `同一曲目重复保存会覆盖旧结果`() {
        AiLyricsStore.save("RJ000001", 1, track, "m1", lines)
        val second = listOf(AiLyricLine(100, "新しい歌詞"))
        AiLyricsStore.save("RJ000001", 1, track, "m1", second)
        assertEquals(second, AiLyricsStore.load("RJ000001", 1, track))
    }

    @Test
    fun `未保存过的曲目返回 null`() {
        assertNull(AiLyricsStore.load("RJ000001", 1, track))
        assertFalse(AiLyricsStore.hasLyrics("RJ000001", 1, track))
    }

    @Test
    fun `空白曲目路径或空行列表不写入`() {
        AiLyricsStore.save("RJ000001", 1, "", "m1", lines)
        AiLyricsStore.save("RJ000001", 1, track, "m1", emptyList())
        assertFalse(AiLyricsStore.hasLyrics("RJ000001", 1, track))
        assertNull(AiLyricsStore.load("RJ000001", 1, ""))
    }

    @Test
    fun `没有 sourceId 时以 workId 命名并读取`() {
        AiLyricsStore.save(null, 7, track, "m1", lines)
        assertEquals(lines, AiLyricsStore.load(null, 7, track))
        assertNull(AiLyricsStore.load(null, 8, track))
        val file = tmp.root.listFiles()!!.first { it.name.endsWith(".json") }
        assertTrue(file.name.startsWith("w7__"))
    }

    @Test
    fun `读取时跳过空白原文行 全部空白视为无字幕`() {
        AiLyricsStore.save("RJ000001", 1, track, "m1", lines)
        // 直接把首行的 original 改成空白，验证加载时的过滤
        val file = tmp.root.listFiles()!!.first { it.name.endsWith(".json") }
        val text = file.readText(Charsets.UTF_8).replace("君のことが好き", "   ")
        file.writeText(text, Charsets.UTF_8)
        AiLyricsStore.initForTest(tmp.root) // 跳过内存（该 Store 本身无内存缓存，保险起见）
        val loaded = AiLyricsStore.load("RJ000001", 1, track)
        assertEquals(listOf("ずっと好きだった", "これからも"), loaded?.map { it.original })
    }

    @Test
    fun `delete 删除该曲目字幕`() {
        AiLyricsStore.save("RJ000001", 1, track, "m1", lines)
        AiLyricsStore.delete("RJ000001", 1, track)
        assertNull(AiLyricsStore.load("RJ000001", 1, track))
        assertFalse(AiLyricsStore.hasLyrics("RJ000001", 1, track))
    }

    @Test
    fun `sizeBytes 与 clearAll`() {
        AiLyricsStore.save("RJ000001", 1, track, "m1", lines)
        AiLyricsStore.save("RJ000001", 1, "main/02.mp3", "m1", lines)
        assertTrue(AiLyricsStore.sizeBytes() > 0)
        val r = AiLyricsStore.revision.value
        AiLyricsStore.clearAll()
        assertEquals(0L, AiLyricsStore.sizeBytes())
        assertNull(AiLyricsStore.load("RJ000001", 1, track))
        assertTrue(AiLyricsStore.revision.value > r)
    }

    @Test
    fun `保存会推进 revision 空保存不会`() {
        val r0 = AiLyricsStore.revision.value
        AiLyricsStore.save("RJ000001", 1, track, "m1", lines)
        val r1 = AiLyricsStore.revision.value
        assertTrue(r1 > r0)
        AiLyricsStore.save("RJ000001", 1, track, "m1", emptyList())
        assertEquals(r1, AiLyricsStore.revision.value)
    }
}
