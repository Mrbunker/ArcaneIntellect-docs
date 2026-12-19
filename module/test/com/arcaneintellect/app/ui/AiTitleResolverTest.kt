package com.arcaneintellect.app.ui

import com.arcaneintellect.app.data.model.Track
import com.arcaneintellect.app.data.model.Work
import com.arcaneintellect.app.ui.component.AiTitleResolver
import org.junit.Assert.assertEquals
import org.junit.Test

/** 标题 / 文件名译文显示规则（设计稿 §6.4）。 */
class AiTitleResolverTest {

    private val work = Work(id = 1, title = "【简体中文】彼女の秘密", sourceId = "RJ000001")
    private val track = Track(title = "01_彼女の秘密.mp3", path = "main/01_彼女の秘密.mp3")

    @Test
    fun `作品标题 开关关闭 切换原文 或无译文时显示原文`() {
        assertEquals("彼女の秘密", AiTitleResolver.workTitle(work, enabled = false, showOriginal = false, translation = "她的秘密"))
        assertEquals("彼女の秘密", AiTitleResolver.workTitle(work, enabled = true, showOriginal = true, translation = "她的秘密"))
        assertEquals("彼女の秘密", AiTitleResolver.workTitle(work, enabled = true, showOriginal = false, translation = null))
        assertEquals("彼女の秘密", AiTitleResolver.workTitle(work, enabled = true, showOriginal = false, translation = "  "))
    }

    @Test
    fun `作品标题 有译文时显示译文 且原文先截去语言版本前缀`() {
        assertEquals("她的秘密", AiTitleResolver.workTitle(work, enabled = true, showOriginal = false, translation = "她的秘密"))
    }

    @Test
    fun `文件名 译文只替换主体 保留原扩展名`() {
        assertEquals("她的秘密.mp3", AiTitleResolver.fileName("01_彼女の秘密.mp3", true, false, "她的秘密"))
        assertEquals("她的秘密.flac", AiTitleResolver.fileName("01_彼女の秘密.flac", true, false, "她的秘密"))
        assertEquals("没有扩展名", AiTitleResolver.fileName("01_彼女の秘密", true, false, "没有扩展名"))
    }

    @Test
    fun `文件名 关闭 切原文 或无译文时原样返回`() {
        assertEquals("01_彼女の秘密.mp3", AiTitleResolver.fileName("01_彼女の秘密.mp3", false, false, "她的秘密"))
        assertEquals("01_彼女の秘密.mp3", AiTitleResolver.fileName("01_彼女の秘密.mp3", true, true, "她的秘密"))
        assertEquals("01_彼女の秘密.mp3", AiTitleResolver.fileName("01_彼女の秘密.mp3", true, false, null))
    }

    @Test
    fun `节点名与文件名规则一致`() {
        assertEquals("她的秘密.mp3", AiTitleResolver.nodeName(track, true, false, "她的秘密"))
        assertEquals("01_彼女の秘密.mp3", AiTitleResolver.nodeName(track, false, false, "她的秘密"))
        assertEquals("01_彼女の秘密.mp3", AiTitleResolver.nodeName(track, true, true, "她的秘密"))
    }

    @Test
    fun `文件夹名 根目录与空名不翻`() {
        assertEquals("根目录", AiTitleResolver.folderName("根目录", true, false, "根目录译"))
        assertEquals("", AiTitleResolver.folderName("", true, false, "空名译"))
        assertEquals("   ", AiTitleResolver.folderName("   ", true, false, "空白译"))
        assertEquals("特典音声", AiTitleResolver.folderName("おまけボイス", true, false, "特典音声"))
        assertEquals("おまけボイス", AiTitleResolver.folderName("おまけボイス", true, true, "特典音声"))
        assertEquals("おまけボイス", AiTitleResolver.folderName("おまけボイス", false, false, "特典音声"))
        assertEquals("おまけボイス", AiTitleResolver.folderName("おまけボイス", true, false, null))
    }
}
