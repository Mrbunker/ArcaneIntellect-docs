package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiTitleTranslationTest {
    private fun translate(text: String) = AiTitleTranslation.split(text).localTranslation()

    @Test
    fun protectsRecordingTagEvenWhenBodyNeedsTheModel() {
        val parts = AiTitleTranslation.split("雨の音【バイノーラル】")
        assertEquals("雨の音", parts.body)
        assertEquals("【双耳录音】", parts.recording)
        assertNull(parts.localTranslation())
        assertEquals("雨声【双耳录音】", translate("雨声【バイノーラル】"))
    }

    @Test
    fun translatesRoleNicknameAndRecordingTag() {
        assertEquals(
            "和女仆一起生活吧♪和くるみ酱在一起【双耳录音】",
            translate("メイドと暮らそ♪くるみちゃんと一緒【バイノーラル】")
        )
    }

    @Test
    fun dedicatedModelReceivesTheWholeTitleBody() {
        val parts = AiTitleTranslation.split("メイドと暮らそ♪くるみちゃんと一緒【バイノーラル】")
        assertNull(parts.localTranslation(allowPhraseRules = false))
        assertEquals("メイドと暮らそ♪くるみちゃんと一緒", parts.body)
        assertEquals("【双耳录音】", parts.recording)
    }

    @Test
    fun handlesAnotherRoleAndNameIndependently() {
        assertEquals("和ミオ酱在一起♪和管家一起生活吧",
            translate("ミオちゃんと一緒♪執事と暮らそう"))
    }

    @Test
    fun leavesUnknownPhrasesForTheModelWithoutDroppingThem() {
        assertNull(translate("メイドと暮らそ♪夜に散歩【バイノーラル】"))
        assertNull(translate("メイドと暮らそうとした"))
        assertNull(translate("雨の音【バイノーラル】"))
    }
}
