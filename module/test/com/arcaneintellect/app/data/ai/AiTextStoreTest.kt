package com.arcaneintellect.app.data.ai

import com.arcaneintellect.app.data.model.Work
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 标题 / 文件名译文缓存与失效规则（设计稿 §6.3）。 */
class AiTextStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        AiTextStore.initForTest(tmp.root)
    }

    private fun work(id: Int = 1, title: String = "秘密のタイトル", sourceId: String? = "RJ000001") =
        Work(id = id, title = title, sourceId = sourceId)

    @Test
    fun `标题与文件名译文读写往返`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        AiTextStore.putName(w, "folder/A.mp3", "A.mp3", "A 译文", modelId = "m1")
        assertEquals("秘密的标题", AiTextStore.titleOf(w, modelId = "m1"))
        assertEquals("A 译文", AiTextStore.nameOf(w, "folder/A.mp3", "A.mp3", modelId = "m1"))
    }

    @Test
    fun `没有记录 模型为空 或译文为空时返回 null`() {
        val w = work()
        assertNull(AiTextStore.titleOf(w, modelId = "m1"))
        assertNull(AiTextStore.nameOf(w, "p", "A.mp3", modelId = "m1"))
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        assertNull(AiTextStore.titleOf(w, modelId = ""))
        assertNull(AiTextStore.nameOf(w, "p", "A.mp3", modelId = ""))
    }

    @Test
    fun `写入空值被忽略`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "")
        AiTextStore.putTitle(w, "", "秘密的标题", modelId = "m1")
        AiTextStore.putTitle(w, "秘密のタイトル", "  ", modelId = "m1")
        assertNull(AiTextStore.titleOf(w, modelId = "m1"))
    }

    @Test
    fun `条目级失效 原文变化后旧译文不再命中`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        assertNull(AiTextStore.titleOf(work(title = "別のタイトル"), modelId = "m1"))
        assertNull(AiTextStore.titleOf(work(title = "秘密のタイトル2"), modelId = "m1"))
        // 文件名同理
        AiTextStore.putName(w, "p", "A.mp3", "A 译文", modelId = "m1")
        assertNull(AiTextStore.nameOf(w, "p", "B.mp3", modelId = "m1"))
        assertEquals("A 译文", AiTextStore.nameOf(w, "p", "A.mp3", modelId = "m1"))
    }

    @Test
    fun `记录级失效 模型 提示词版本 目标语言不一致都不命中`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        assertNull(AiTextStore.titleOf(w, modelId = "m2"))
        assertNull(AiTextStore.titleOf(w, modelId = "m1", promptVersion = AiPrompt.PROMPT_VERSION + 1))
        assertNull(AiTextStore.titleOf(w, modelId = "m1", targetLang = "en"))
        assertEquals("秘密的标题", AiTextStore.titleOf(w, modelId = "m1", promptVersion = AiPrompt.PROMPT_VERSION, targetLang = "zh-Hans"))
    }

    @Test
    fun `切换模型后整份记录重置 旧模型译文失效`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "旧模型译文", modelId = "m1")
        AiTextStore.putName(w, "p", "A.mp3", "旧名字", modelId = "m1")

        AiTextStore.putTitle(w, "秘密のタイトル", "新模型译文", modelId = "m2")
        assertEquals("新模型译文", AiTextStore.titleOf(w, modelId = "m2"))
        assertNull(AiTextStore.titleOf(w, modelId = "m1"))
        assertNull(AiTextStore.nameOf(w, "p", "A.mp3", modelId = "m1"))
        assertNull(AiTextStore.nameOf(w, "p", "A.mp3", modelId = "m2"))
    }

    @Test
    fun `标题命中前会截去语言版本前缀`() {
        val w = work(title = "【简体中文】本編タイトル")
        AiTextStore.putTitle(w, "本編タイトル", "本篇标题", modelId = "m1")
        assertEquals("本篇标题", AiTextStore.titleOf(w, modelId = "m1"))
    }

    @Test
    fun `没有 sourceId 时退回 workId 作为键`() {
        val w = work(id = 5, sourceId = null)
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        assertEquals("秘密的标题", AiTextStore.titleOf(w, modelId = "m1"))
        assertNull(AiTextStore.titleOf(work(id = 6, sourceId = null), modelId = "m1"))
    }

    @Test
    fun `缺少 id 与 sourceId 的作品不写入`() {
        val w = Work(id = 0, title = "テスト", sourceId = null)
        AiTextStore.putTitle(w, "テスト", "测试", modelId = "m1")
        assertNull(AiTextStore.titleOf(w, modelId = "m1"))
    }

    @Test
    fun `path 为空时文件名用原文当键`() {
        val w = work()
        AiTextStore.putName(w, "", "B.mp3", "B 译文", modelId = "m1")
        assertEquals("B 译文", AiTextStore.nameOf(w, "", "B.mp3", modelId = "m1"))
        // 有 path 时按 path 作键，不会命中按原文落盘的条目
        assertNull(AiTextStore.nameOf(w, "另一个路径", "B.mp3", modelId = "m1"))
    }

    @Test
    fun `不同 hostKey 的记录互相隔离`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        assertNull(AiTextStore.titleOf(w, modelId = "m1", hostKey = AiTextStore.hostKeyFor("other-host")))
        assertNotNull(AiTextStore.titleOf(w, modelId = "m1"))
    }

    @Test
    fun `hostKeyFor 稳定且截断为 16 位十六进制`() {
        val k = AiTextStore.hostKeyFor("https://a.example")
        assertEquals(k, AiTextStore.hostKeyFor("https://a.example"))
        assertEquals(16, k.length)
        assertTrue(k.matches(Regex("[0-9a-f]{16}")))
        assertEquals(AiTextStore.hostKeyFor(""), AiTextStore.hostKeyFor("   "))
        assertTrue(k != AiTextStore.hostKeyFor("https://b.example"))
    }

    @Test
    fun `写入落盘 重启后仍能命中`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        AiTextStore.putName(w, "p", "A.mp3", "A 译文", modelId = "m1")
        assertTrue(AiTextStore.sizeBytes() > 0)

        AiTextStore.initForTest(tmp.root) // 清空内存缓存，模拟重启
        assertEquals("秘密的标题", AiTextStore.titleOf(w, modelId = "m1"))
        assertEquals("A 译文", AiTextStore.nameOf(w, "p", "A.mp3", modelId = "m1"))
    }

    @Test
    fun `有 sourceId 时以 sourceId 作为文件名 且无需 workId`() {
        val w = work(id = 0, sourceId = "RJ000001")
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        assertEquals("秘密的标题", AiTextStore.titleOf(w, modelId = "m1"))
        val hostDir = tmp.root.listFiles()!!.first { it.isDirectory }
        assertEquals("RJ000001.json", hostDir.listFiles()!!.single { it.name.endsWith(".json") }.name)
    }

    @Test
    fun `clearAll 清空缓存并推进 revision`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "秘密的标题", modelId = "m1")
        val r = AiTextStore.revision.value
        assertTrue(r > 0)
        AiTextStore.clearAll()
        assertNull(AiTextStore.titleOf(w, modelId = "m1"))
        assertEquals(0L, AiTextStore.sizeBytes())
        assertTrue(AiTextStore.revision.value > r)
    }

    @Test
    fun `重复写入会更新译文并推进 revision`() {
        val w = work()
        AiTextStore.putTitle(w, "秘密のタイトル", "第一版", modelId = "m1")
        val r1 = AiTextStore.revision.value
        AiTextStore.putTitle(w, "秘密のタイトル", "第二版", modelId = "m1")
        assertEquals("第二版", AiTextStore.titleOf(w, modelId = "m1"))
        assertTrue(AiTextStore.revision.value > r1)
    }
}
