package com.arcaneintellect.app.data.ai

/**
 * 本地 AI 的文本判断与清洗工具（纯函数，可在 JVM 单测覆盖）。
 *
 * 设计稿 §6.1：只翻译「需要翻译」的文本。
 *  - 含假名（平假名 / 片假名 / 长音符）→ 需要翻译（日文）；
 *  - 纯汉字（无假名，通常是中文或日文汉字标题）→ 不翻，避免把中文标题再翻一遍；
 *  - 纯 ASCII / 数字 / 符号 → 不翻。
 *
 * 另外集中处理 Qwen 系列可能残留的 `<think>…</think>` 以及模型输出里的外层引号。
 */
object AiLang {

    /** 目标语言：本期仅简体中文（设计稿 D6 / §14 已确认项 1） */
    const val TARGET_LANG = "zh-Hans"

    /**
     * 假名区间（不含 `・` 中点与 `ー` 长音符单独判定）：
     * 平假名 U+3040–309F、片假名 U+30A0–30FF（含 `ー` U+30FC）、片假名扩展 U+31F0–31FF。
     * 用逐字符扫描而不是正则，避免 Android ICU 与桌面 JVM 的正则方言差异。
     */
    fun hasKana(text: String): Boolean {
        for (c in text) {
            val code = c.code
            if (code in 0x3040..0x309F) return true
            if (code in 0x30A0..0x30FF) return true
            if (code in 0x31F0..0x31FF) return true
            if (code in 0xFF66..0xFF9F) return true
        }
        return false
    }

    /** 这段文本是否需要送去翻译 */
    fun needsTranslation(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        return hasKana(t)
    }

    /** 去掉 `<think>…</think>`；未闭合的 `<think>` 之后全部丢弃（思考段不该上屏） */
    fun stripThinking(raw: String): String {
        var s = raw
        while (true) {
            val open = s.indexOf("<think>", ignoreCase = true)
            if (open < 0) break
            val close = s.indexOf("</think>", open, ignoreCase = true)
            if (close < 0) {
                s = s.substring(0, open)
                break
            }
            s = s.substring(0, open) + s.substring(close + "</think>".length)
        }
        // 只有闭合标签的残缺输出：丢弃闭合标签之前的内容（通常是思考尾巴）
        val strayClose = s.indexOf("</think>", ignoreCase = true)
        if (strayClose >= 0) {
            s = s.substring(strayClose + "</think>".length)
        }
        return s.trim()
    }

    /**
     * 清洗单条译文：
     *  - 去首尾空白；
     *  - 去掉模型可能加的外层引号 `「」` / `『』`（仅当原文没有时）；
     *  - 译文为空则返回空串（调用方按失败处理）。
     */
    fun cleanTranslation(raw: String, original: String): String {
        var t = raw.trim()
        if (t.isEmpty()) return ""
        val originalHasQuote = original.contains('「') || original.contains('『')
        if (!originalHasQuote) {
            if (t.length >= 2 && t.startsWith('「') && t.endsWith('」')) {
                t = t.substring(1, t.length - 1).trim()
            } else if (t.length >= 2 && t.startsWith('『') && t.endsWith('』')) {
                t = t.substring(1, t.length - 1).trim()
            }
        }
        return t.trim()
    }

    /**
     * 拆出文件名的「主体 + 扩展名（含点）」。
     *
     * 判据与 `ui/component/FileNameText.kt` 的 `fileNameSuffixOf` 一致：
     * 扩展名 ≤ 5 字符、不含空白、不能是首尾的点。这样两边对「什么是扩展名」
     * 的判断不会分叉；扩展名本身不进模型，译文只翻主体。
     */
    fun splitSuffix(name: String): Pair<String, String?> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name to null
        val ext = name.substring(dot + 1)
        if (ext.length > 5 || ext.any { it.isWhitespace() }) return name to null
        return name.substring(0, dot) to name.substring(dot)
    }

    /** 去掉扩展名后的主体（没有扩展名时原样返回） */
    fun stripSuffix(name: String): String = splitSuffix(name).first

    /**
     * ASR 结果清洗：去掉 SenseVoice 输出的 `<|ja|>`、`<|NEUTRAL|>`、`<|Speech|>` 等
     * 特殊标签，把连续空白压成单个空格。
     */
    fun cleanAsrText(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '<' && i + 1 < raw.length && raw[i + 1] == '|') {
                val end = raw.indexOf("|>", i + 2)
                if (end > 0) {
                    i = end + 2
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }
}
