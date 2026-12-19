package com.arcaneintellect.app.data.ai

import com.arcaneintellect.app.data.model.Track
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ASR 音频来源选择的回归测试。
 *
 * 背景：曾因把 AudioCacheStore.completeFile()（只拼路径、不校验存在性）当成有效缓存，
 * 导致「没下载但有 URL」的曲目拿不存在的文件去解码，报「音频文件不存在或为空」，
 * 且永远走不到远程下载兜底。这里覆盖 URL 优先级这一半逻辑；
 * 缓存有效性校验（isFile && length>0）是内联的 takeIf，见 AiAsrCoordinator.startInternal。
 */
class AiAsrSourceTest {

    private fun track(
        stream: String? = null,
        download: String? = null,
        hash: String? = null
    ) = Track(
        title = "01.mp3",
        type = "audio",
        path = "mp3/01.mp3",
        hash = hash,
        mediaStreamUrl = stream,
        mediaDownloadUrl = download
    )

    @Test
    fun `stream URL 优先于 download URL`() {
        val t = track(stream = "https://cdn/stream", download = "https://cdn/download")
        assertEquals("https://cdn/stream", AiAsrCoordinator.firstAvailableUrl(t))
    }

    @Test
    fun `无 stream URL 时回退到 download URL`() {
        val t = track(stream = null, download = "https://cdn/download")
        assertEquals("https://cdn/download", AiAsrCoordinator.firstAvailableUrl(t))
    }

    @Test
    fun `stream URL 为空白时回退到 download URL`() {
        val t = track(stream = "   ", download = "https://cdn/download")
        assertEquals("https://cdn/download", AiAsrCoordinator.firstAvailableUrl(t))
    }

    @Test
    fun `两个 URL 都没有时返回空串，交给 downloadToFile 用 hash 兜底`() {
        val t = track(hash = "abc123")
        assertEquals("", AiAsrCoordinator.firstAvailableUrl(t))
    }

    @Test
    fun `download URL 为空白时同样返回空串`() {
        val t = track(stream = "", download = "\t")
        assertEquals("", AiAsrCoordinator.firstAvailableUrl(t))
    }
}
