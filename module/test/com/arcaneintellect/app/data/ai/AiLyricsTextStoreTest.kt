package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 字幕逐行译文缓存与失效规则（设计稿 §6.6）。 */
class AiLyricsTextStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        AiLyricsTextStore.initForTest(tmp.root)
    }

    private val track = "03_omake/01_voice.mp3"

    private fun put(
        entries: Map<Int, Pair<String, String>>,
        modelId: String = "m1",
        promptVersion: Int = AiPrompt.PROMPT_VERSION,
        targetLang: String = AiPrefs.TARGET_LANG,
        sourceId: String? = "RJ000001",
        workId: Int = 1,
        trackPath: String = track
    ) = AiLyricsTextStore.put(
        sourceId = sourceId,
        workId = workId,
        trackPath = trackPath,
        entries = entries,
        modelId = modelId,
        promptVersion = promptVersion,
        targetLang = targetLang
    )

    private fun get(
        index: Int,
        original: String,
        modelId: String = "m1",
        promptVersion: Int = AiPrompt.PROMPT_VERSION,
        targetLang: String = AiPrefs.TARGET_LANG,
        sourceId: String? = "RJ000001",
        workId: Int = 1,
        trackPath: String = track
    ): String? = AiLyricsTextStore.get(
        sourceId = sourceId,
        workId = workId,
        trackPath = trackPath,
        index = index,
        original = original,
        modelId = modelId,
        promptVersion = promptVersion,
        targetLang = targetLang
    )

    @Test
    fun `逐行译文读写往返`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你"), 1 to ("ずっと" to "一直")))
        assertEquals("喜欢你", get(0, "君のことが好き"))
        assertEquals("一直", get(1, "ずっと"))
        assertEquals(2, AiLyricsTextStore.countFor("RJ000001", 1, track))
    }

    @Test
    fun `原文对不上 或行索引不存在时返回 null`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你")))
        assertNull(get(0, "君のことが嫌い"))
        assertNull(get(1, "君のことが好き"))
        assertNull(get(5, "何か"))
    }

    @Test
    fun `空模型 id 空曲目路径 空原文一律不命中`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你")))
        assertNull(get(0, "君のことが好き", modelId = ""))
        assertNull(get(0, "君のことが好き", trackPath = ""))
        assertNull(get(0, "  "))
        assertEquals(0, AiLyricsTextStore.countFor("RJ000001", 1, ""))
    }

    @Test
    fun `记录级失效 模型 提示词版本 目标语言不一致都不命中`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你")))
        assertNull(get(0, "君のことが好き", modelId = "m2"))
        assertNull(get(0, "君のことが好き", promptVersion = AiPrompt.PROMPT_VERSION + 1))
        assertNull(get(0, "君のことが好き", targetLang = "en"))
        assertEquals("喜欢你", get(0, "君のことが好き"))
    }

    @Test
    fun `不同曲目路径互相隔离`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你")))
        assertNull(get(0, "君のことが好き", trackPath = "03_omake/02_other.mp3"))
        assertEquals(0, AiLyricsTextStore.countFor("RJ000001", 1, "03_omake/02_other.mp3"))
    }

    @Test
    fun `切换模型后整份记录重置`() {
        put(mapOf(0 to ("君のことが好き" to "旧译文")), modelId = "m1")
        put(mapOf(0 to ("君のことが好き" to "新译文")), modelId = "m2")
        assertEquals("新译文", get(0, "君のことが好き", modelId = "m2"))
        assertNull(get(0, "君のことが好き", modelId = "m1"))
    }

    @Test
    fun `写入空白条目被跳过 无有效条目时不落盘`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你"), 1 to ("" to "空原文"), 2 to ("ずっと" to "  ")))
        assertEquals(1, AiLyricsTextStore.countFor("RJ000001", 1, track))
        assertNull(get(1, ""))
        assertNull(get(2, "ずっと"))

        assertTrue(AiLyricsTextStore.revision.value > 0)
        val r = AiLyricsTextStore.revision.value
        put(emptyMap())
        assertEquals(r, AiLyricsTextStore.revision.value)
    }

    @Test
    fun `内容未变时不重复写盘也不推进 revision`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你")))
        val r = AiLyricsTextStore.revision.value
        put(mapOf(0 to ("君のことが好き" to "喜欢你")))
        assertEquals(r, AiLyricsTextStore.revision.value)
    }

    @Test
    fun `没有 sourceId 时退回 workId 作为键`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你")), sourceId = null, workId = 7)
        assertEquals("喜欢你", get(0, "君のことが好き", sourceId = null, workId = 7))
        assertNull(get(0, "君のことが好き", sourceId = null, workId = 8))
    }

    @Test
    fun `落盘后重启仍能命中`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你"), 3 to ("ずっと" to "一直")))
        assertTrue(AiLyricsTextStore.sizeBytes() > 0)

        AiLyricsTextStore.initForTest(tmp.root) // 模拟重启
        assertEquals("喜欢你", get(0, "君のことが好き"))
        assertEquals("一直", get(3, "ずっと"))
    }

    @Test
    fun `文件名包含作品键与曲目哈希`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你")))
        val hostDir = tmp.root.listFiles()!!.first { it.isDirectory }
        val file = hostDir.listFiles()!!.single { it.name.endsWith(".json") }
        assertEquals("RJ000001__${AiLyricsTextStore.trackHash(track)}.json", file.name)
    }

    @Test
    fun `trackHash 稳定且为 16 位十六进制`() {
        val h = AiLyricsTextStore.trackHash(track)
        assertEquals(h, AiLyricsTextStore.trackHash(track))
        assertEquals(16, h.length)
        assertTrue(h.matches(Regex("[0-9a-f]{16}")))
        assertTrue(h != AiLyricsTextStore.trackHash("03_omake/02_other.mp3"))
    }

    @Test
    fun `hostKeyFor 与文本缓存一致`() {
        assertEquals(AiTextStore.hostKeyFor("https://a.example"), AiLyricsTextStore.hostKeyFor("https://a.example"))
        assertEquals(16, AiLyricsTextStore.hostKeyFor("").length)
    }

    @Test
    fun `clearAll 清空并推进 revision`() {
        put(mapOf(0 to ("君のことが好き" to "喜欢你")))
        val r = AiLyricsTextStore.revision.value
        AiLyricsTextStore.clearAll()
        assertNull(get(0, "君のことが好き"))
        assertEquals(0L, AiLyricsTextStore.sizeBytes())
        assertTrue(AiLyricsTextStore.revision.value > r)
    }
}
