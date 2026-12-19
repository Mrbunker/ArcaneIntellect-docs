package com.arcaneintellect.app.data.ai

import java.text.Normalizer

/** 翻译提示模式：短文本（标题 / 文件名）与字幕台词 */
enum class AiPromptMode { SHORT, LYRICS }

/** 一次批量请求里的一条输入：`编号|原文` 的编号由调用方从 1 连续分配 */
data class AiPromptItem(val id: Int, val text: String)

/**
 * 批量翻译的提示词构建与输出解析（纯函数，可单测）。
 *
 * 设计稿 §6.2：
 *  - 短文本一次最多 8–12 条 / 约 400 字符；字幕按 8–12 行一批保留上下文；
 *  - 输入每行 `编号|原文`，要求模型输出保持相同编号与行数 `编号|译文`；
 *  - 调度器保留可解析的译文，只重试失败行。
 */
object AiPrompt {

    /** 提示词版本：改动后已缓存的译文自动失效重翻（写入缓存记录） */
    const val PROMPT_VERSION = 4

    /** 每批最大条数 */
    const val MAX_BATCH_ITEMS = 10

    /** 每批累计最大字符数 */
    const val MAX_BATCH_CHARS = 400

    /** 短文本批处理等待窗口（毫秒）：让同一屏的标题/文件名攒成一批 */
    const val BATCH_WINDOW_MS = 180L

    const val SHORT_SYSTEM = "将每行日语完整翻译成简体中文。保留编号，每行只写编号、竖线和译文。"

    const val LYRICS_SYSTEM = "将每行日语字幕完整翻译成简体中文。保留编号，每行只写编号、竖线和译文。"

    const val SINGLE_SYSTEM = "日译中。只输出一句简体中文译文。"

    fun hyMtUserPrompt(text: String): String =
        "将以下文本翻译为简体中文，注意只需要输出翻译后的结果，不要额外解释：\n\n${text.trim()}"

    fun parseHyMt(output: String, original: String): String? =
        cleanOutput(AiLang.stripThinking(output), original).ifEmpty { null }

    fun singleUserPrompt(text: String): String = "日文：${text.trim()}\n中文："

    fun systemPrompt(mode: AiPromptMode): String = when (mode) {
        AiPromptMode.SHORT -> SHORT_SYSTEM
        AiPromptMode.LYRICS -> LYRICS_SYSTEM
    }

    /** 拼用户消息：每条一行 `编号|原文`（原文里的换行压成空格，避免破坏行结构） */
    fun userPrompt(items: List<AiPromptItem>): String =
        items.joinToString("\n") { item ->
            "${item.id}|${item.text.replace('\n', ' ').replace('\r', ' ').trim()}"
        }

    /**
     * 给定批量的输出上限。
     *
     * Qwen3.5 即使走「非思考」分支，也会生成一小段 `<think>\n\n</think>\n\n`（约 6 token）；
     * 若 GGUF 内嵌模板较旧、模型意外进入思考模式，思考过程会先吃掉上百 token。
     * 因此给每批留足余量：每条约 3 倍原文长度 + 256 安全垫，下限 256、封顶 1024，
     * 避免译文刚冒头就被 maxTokens 截断、只剩日文残句（表现为「日文中文混杂」）。
     */
    fun maxTokensFor(items: List<AiPromptItem>): Int {
        val chars = items.sumOf { it.text.length }
        return (chars * 3 + 256).coerceIn(256, 1024)
    }

    /**
     * 解析批量输出。
     *
     * @param output 模型原始输出（可能带 `<think>` 或解释文字）
     * @param expected 期望的编号集合（1..n）
     * @param originals 编号 → 原文，用于清洗外层引号与判定空译文
     * @return 解析成功且编号集合完全一致时返回 `编号 → 译文`；否则 null
     */
    fun parseBatch(
        output: String,
        expected: Set<Int>,
        originals: Map<Int, String> = emptyMap()
    ): Map<Int, String>? = parseRows(output, expected, originals).takeIf { it.keys == expected }

    /** 按原编号返回可用行，漏行和回显行可以分别重试。 */
    fun parseRows(
        output: String,
        expected: Set<Int>,
        originals: Map<Int, String>
    ): Map<Int, String> {
        val text = AiLang.stripThinking(output)
        val result = LinkedHashMap<Int, String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val parsed = parseNumberedLine(line) ?: continue
            val (id, value) = parsed
            if (id !in expected) continue
            if (id in result) continue // 同一编号重复出现：保留第一次
            val original = originals[id].orEmpty()
            val cleaned = cleanOutput(value, original)
            if (cleaned.isEmpty()) continue
            result[id] = cleaned
        }
        return result
    }

    /**
     * 单条重试时的宽松解析：优先按编号解析；若模型没带编号，
     * 接受单行文本（去掉解释性的「译文：」前缀）。
     */
    fun parseSingle(output: String, original: String): String? {
        val text = AiLang.stripThinking(output)
        if (text.isBlank()) return null
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return null
        // 带编号的行优先
        for (line in lines) {
            val parsed = parseNumberedLine(line) ?: continue
            val cleaned = cleanOutput(parsed.second, original)
            return cleaned.ifEmpty { null }
        }
        // 单句模式如输出多段解释，不应把开场白保存为译文。
        var first = lines.singleOrNull() ?: return null
        for (prefix in listOf("译文：", "译文:", "翻译：", "翻译:", "中文：", "中文:")) {
            if (first.startsWith(prefix)) {
                first = first.removePrefix(prefix).trim()
                break
            }
        }
        val cleaned = cleanOutput(first, original)
        return cleaned.ifEmpty { null }
    }

    private fun cleanOutput(value: String, original: String): String {
        val cleaned = AiLang.cleanTranslation(value, original)
        if (!AiLang.needsTranslation(original)) return cleaned
        val src = comparisonText(original)
        val dst = comparisonText(cleaned)
        if (dst.isEmpty() || src == dst) return ""
        // 只有残留日语语法且绝大部分相邻字仍来自原句时才拦截，允许共用汉字及保留人名。
        val copiedKana = hiraganaRun.findAll(dst).map { it.value }.filter { it in src }
        val retainsJapanese = copiedKana.distinct().take(2).count() == 2 ||
            japaneseGrammar.findAll(dst).any { it.value in src } ||
            kanaOnly.matches(dst)
        if (!retainsJapanese) return cleaned
        val pairs = src.windowed(2).toSet()
        val retained = dst.windowed(2).count { it in pairs }
        return if (retained * 2 >= maxOf(src.length, dst.length) - 1) "" else cleaned
    }

    private val kanaOnly = Regex("[ぁ-ゖァ-ヺー]+")
    private val hiraganaRun = Regex("[ぁ-ゖ]+")
    private val japaneseGrammar = Regex("ながら|ました|ません|です|ます|して|した|いる|れる|から|まで|を|(?<=[一-龯])[のにはでがと](?=[一-龯])")

    private fun comparisonText(text: String): String {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).filter { it.isLetterOrDigit() }
    }

    /** 匹配 `^\s*(\d+)\s*[|｜:：.、]\s*(.+)$`（手写扫描，避免正则方言差异） */
    private fun parseNumberedLine(line: String): Pair<Int, String>? {
        var i = 0
        while (i < line.length && line[i].isWhitespace()) i++
        val numStart = i
        while (i < line.length && line[i].isDigit()) i++
        if (i == numStart) return null
        val id = line.substring(numStart, i).toIntOrNull() ?: return null
        while (i < line.length && line[i].isWhitespace()) i++
        if (i >= line.length) return null
        val sep = line[i]
        if (sep != '|' && sep != '｜' && sep != ':' && sep != '：' && sep != '.' && sep != '、') {
            return null
        }
        i++
        while (i < line.length && line[i].isWhitespace()) i++
        if (i >= line.length) return null
        val value = line.substring(i).trim()
        if (value.isEmpty()) return null
        return id to value
    }
}
