package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 本地 AI 偏好默认值与「自动识别无字幕曲目」的联动机（设计稿 §11.2 / §14）。 */
class AiPrefsTest {

    @Before
    fun setUp() {
        AiPrefs.resetForTest()
    }

    @Test
    fun `默认值符合设计稿`() {
        assertTrue(AiPrefs.enabled.value)
        assertFalse(AiPrefs.showOriginalTitles.value)
        assertTrue(AiPrefs.autoTranslateTitles.value)
        assertTrue(AiPrefs.autoTranslateLyrics.value)
        assertFalse(AiPrefs.autoAsr.value)
        assertFalse(AiPrefs.autoAsrUserOff.value)
        assertTrue(AiPrefs.autoAsrWifiOnly.value)
        assertTrue(AiPrefs.wifiOnlyModelDownload.value)
        assertEquals("", AiPrefs.translationModelId.value)
        assertEquals("", AiPrefs.asrModelId.value)
        assertEquals("zh-Hans", AiPrefs.TARGET_LANG)
        assertEquals(AiLang.TARGET_LANG, AiPrefs.TARGET_LANG)
    }

    @Test
    fun `各开关与模型选择可独立切换`() {
        AiPrefs.setEnabled(false)
        AiPrefs.setShowOriginalTitles(true)
        AiPrefs.setAutoTranslateTitles(false)
        AiPrefs.setAutoTranslateLyrics(false)
        AiPrefs.setAutoAsrWifiOnly(false)
        AiPrefs.setWifiOnlyModelDownload(false)
        AiPrefs.setTranslationModel("qwen3.5-0.8b-q4")
        AiPrefs.setAsrModel("sensevoice-small-int8")

        assertFalse(AiPrefs.enabled.value)
        assertTrue(AiPrefs.showOriginalTitles.value)
        assertFalse(AiPrefs.autoTranslateTitles.value)
        assertFalse(AiPrefs.autoTranslateLyrics.value)
        assertFalse(AiPrefs.autoAsrWifiOnly.value)
        assertFalse(AiPrefs.wifiOnlyModelDownload.value)
        assertEquals("qwen3.5-0.8b-q4", AiPrefs.translationModelId.value)
        assertEquals("sensevoice-small-int8", AiPrefs.asrModelId.value)
    }

    @Test
    fun `安装识别模型后自动打开自动识别`() {
        assertFalse(AiPrefs.autoAsr.value)
        AiPrefs.onAsrModelInstalled()
        assertTrue(AiPrefs.autoAsr.value)
        assertFalse(AiPrefs.autoAsrUserOff.value)
    }

    @Test
    fun `用户手动关闭过则安装模型不再自动打开`() {
        AiPrefs.setAutoAsr(true)
        assertTrue(AiPrefs.autoAsr.value)
        assertFalse(AiPrefs.autoAsrUserOff.value)

        AiPrefs.setAutoAsr(false)
        assertFalse(AiPrefs.autoAsr.value)
        assertTrue(AiPrefs.autoAsrUserOff.value)

        AiPrefs.onAsrModelInstalled()
        assertFalse("手动关闭后不应被自动打开", AiPrefs.autoAsr.value)

        // 再次手动打开会清掉标记，之后安装模型可再次自动打开
        AiPrefs.setAutoAsr(true)
        assertFalse(AiPrefs.autoAsrUserOff.value)
        AiPrefs.setAutoAsr(false) // 又关了
        assertTrue(AiPrefs.autoAsrUserOff.value)
    }

    @Test
    fun `手动打开过的开关保持打开`() {
        AiPrefs.setAutoAsr(true)
        AiPrefs.onAsrModelInstalled()
        assertTrue(AiPrefs.autoAsr.value)
    }

    @Test
    fun `resetForTest 回到默认值`() {
        AiPrefs.setEnabled(false)
        AiPrefs.setAutoAsr(true)
        AiPrefs.setAutoAsr(false)
        AiPrefs.setTranslationModel("x")
        AiPrefs.resetForTest()
        assertTrue(AiPrefs.enabled.value)
        assertFalse(AiPrefs.autoAsr.value)
        assertFalse(AiPrefs.autoAsrUserOff.value)
        assertEquals("", AiPrefs.translationModelId.value)
    }
}
