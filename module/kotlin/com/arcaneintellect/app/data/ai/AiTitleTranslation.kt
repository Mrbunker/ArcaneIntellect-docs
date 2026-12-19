package com.arcaneintellect.app.data.ai

/** Translate complete, unambiguous title fragments. Unknown wording goes to the model intact. */
internal object AiTitleTranslation {
    private val roles = mapOf("メイド" to "女仆", "執事" to "管家")
    private const val BINAURAL = "【バイノーラル】"
    private val companion = Regex("([ぁ-ゖァ-ヺー]{1,12})ちゃんと一緒")
    private val invitation = Regex("(.+)と暮らそ(?:う)?")

    data class Parts(val body: String, val recording: String) {
        fun localTranslation(allowPhraseRules: Boolean = true): String? {
            if (body.isEmpty()) return recording.ifEmpty { null }
            if (!AiLang.needsTranslation(body)) return body + recording
            if (!allowPhraseRules) return null
            val phrases = body.split('♪').map { phrase ->
                translatePhrase(phrase.trim()) ?: return null
            }
            return phrases.joinToString("♪") + recording
        }
    }

    fun split(title: String): Parts {
        val text = title.trim()
        val body = text.removeSuffix(BINAURAL)
        return Parts(body, if (body == text) "" else "【双耳录音】")
    }

    private fun translatePhrase(phrase: String): String? {
        val role = invitation.matchEntire(phrase)?.groupValues?.get(1)
        if (role != null) return roles[role]?.let { "和${it}一起生活吧" }
        val name = companion.matchEntire(phrase)?.groupValues?.get(1) ?: return null
        // Kana alone cannot identify a person's preferred kanji spelling.
        return "和${name}酱在一起"
    }
}
