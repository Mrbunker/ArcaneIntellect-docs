package com.arcaneintellect.app.data.ai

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
 *  - 解析失败（缺行 / 多出 / 空译文）返回 null，由调度器走重试回退链。
 */
object AiPrompt {

    /** 提示词版本：改动后已缓存的译文自动失效重翻（写入缓存记录） */
    const val PROMPT_VERSION = 1

    /** 每批最大条数 */
    const val MAX_BATCH_ITEMS = 10

    /** 每批累计最大字符数 */
    const val MAX_BATCH_CHARS = 400

    /** 短文本批处理等待窗口（毫秒）：让同一屏的标题/文件名攒成一批 */
    const val BATCH_WINDOW_MS = 180L

    const val SHORT_SYSTEM = """你是日译中翻译器，把日本音声作品的标题、文件名翻译成自然、口语化的简体中文。
规则：
1. 只输出译文，不要解释，不要增删内容。
2. 输入若干行「编号|原文」，输出必须保持相同编号与行数，格式「编号|译文」。
3. 文件名中的序号、下划线、括号【】、♪ 等符号与拟声词保留原有结构。
4. 若某行不是日文或无需翻译，原样输出。
5. 不要输出思考过程，直接输出结果。"""

    const val LYRICS_SYSTEM = """你是日译中字幕翻译，把日本音声作品的字幕/台词逐行翻译成自然、口语化的简体中文。
规则：
1. 只输出译文，不要解释，不要增删内容。
2. 输入若干行「编号|原文」，输出必须保持相同编号与行数，格式「编号|译文」。
3. 保留语气词与拟声词传达的语气，例如喘息、心跳、耳语等用中文拟声表达。
4. 若某行不是日文或无需翻译，原样输出。
5. 不要输出思考过程，直接输出结果。"""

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
    ): Map<Int, String>? {
        if (expected.isEmpty()) return emptyMap()
        val text = AiLang.stripThinking(output)
        if (text.isBlank()) return null

        val result = LinkedHashMap<Int, String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val parsed = parseNumberedLine(line) ?: continue
            val (id, value) = parsed
            // 不在期望集合里的编号：可能是解释文字里的 "1." 之类，直接忽略？
            // 设计稿要求「多出」也算失败，但真实输出里常有模型重复说明；
            // 这里只收期望内的编号，最后再核对集合完整性与条数一致。
            if (id !in expected) continue
            if (id in result) continue // 同一编号重复出现：保留第一次
            val original = originals[id].orEmpty()
            val cleaned = AiLang.cleanTranslation(value, original)
            if (cleaned.isEmpty()) return null // 空译文视同失败
            result[id] = cleaned
        }
        if (result.keys != expected) return null
        return result
    }

    /**
     * 单条重试时的宽松解析：优先按编号解析；若模型没带编号，
     * 取第一行非空文本（去掉解释性的「译文：」前缀）。
     */
    fun parseSingle(output: String, original: String): String? {
        val text = AiLang.stripThinking(output)
        if (text.isBlank()) return null
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return null
        // 带编号的行优先
        for (line in lines) {
            val parsed = parseNumberedLine(line) ?: continue
            val cleaned = AiLang.cleanTranslation(parsed.second, original)
            if (cleaned.isNotEmpty()) return cleaned
        }
        // 没有编号：取第一行，去掉常见前缀
        var first = lines.first()
        for (prefix in listOf("译文：", "译文:", "翻译：", "翻译:", "中文：", "中文:")) {
            if (first.startsWith(prefix)) {
                first = first.removePrefix(prefix).trim()
                break
            }
        }
        val cleaned = AiLang.cleanTranslation(first, original)
        return cleaned.ifEmpty { null }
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
