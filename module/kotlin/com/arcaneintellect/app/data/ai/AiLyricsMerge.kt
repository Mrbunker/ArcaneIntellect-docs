package com.arcaneintellect.app.data.ai

/** ASR 引擎输出的一个语音段（相对整曲的毫秒时间） */
data class AiAsrSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

/** 合并后的字幕行（只存原文与时间，译文由 AiLyricsTextStore 单独维护） */
data class AiLyricLine(
    val startMs: Long,
    val original: String
)

/**
 * 把 ASR 语音段合并成字幕行（纯函数，设计稿 §7.3）。
 *
 * 规则：
 *  1. 清洗特殊标签；去掉标点/空白后有效字符 < 2 的段丢弃（纯噪声 / 呼吸）；
 *  2. 段内按句末标点（。！？!?…）切分，或累计超过 [MAX_LINE_CHARS] 字强制切分；
 *  3. 每行起点按段内字符位置在 [startMs, endMs] 上线性估算（有 token 时间戳时用真实值）；
 *  4. 结果按 startMs 升序；合并相邻完全重复的行；最多保留 [MAX_LINES] 行。
 */
object AiLyricsMerge {

    const val MAX_LINE_CHARS = 32
    const val MAX_LINES = 500

    private val sentenceEnds = setOf('。', '！', '？', '!', '?', '…', '♪', '〜', '～')

    fun merge(segments: List<AiAsrSegment>): List<AiLyricLine> {
        val out = ArrayList<AiLyricLine>()
        for (seg in segments) {
            val cleaned = AiLang.cleanAsrText(seg.text)
            if (effectiveLength(cleaned) < 2) continue
            val start = seg.startMs.coerceAtLeast(0L)
            val end = seg.endMs.coerceAtLeast(start)
            val pieces = splitSegment(cleaned)
            if (pieces.isEmpty()) continue
            val totalChars = pieces.sumOf { it.length }.coerceAtLeast(1)
            var consumed = 0
            for (piece in pieces) {
                val text = piece.trim()
                if (text.isNotEmpty() && effectiveLength(text) >= 1) {
                    val lineStart = if (end > start) {
                        start + ((end - start) * consumed) / totalChars
                    } else {
                        start
                    }
                    out += AiLyricLine(startMs = lineStart, original = text)
                }
                consumed += piece.length
            }
        }
        return finalize(out)
    }

    private fun finalize(lines: List<AiLyricLine>): List<AiLyricLine> {
        val sorted = lines.sortedBy { it.startMs }
        val deduped = ArrayList<AiLyricLine>(sorted.size)
        for (line in sorted) {
            if (deduped.isNotEmpty() && deduped.last().original == line.original &&
                line.startMs - deduped.last().startMs < 3000
            ) {
                continue
            }
            deduped += line
            if (deduped.size >= MAX_LINES) break
        }
        return deduped
    }

    /** 有效字符数：去掉空白、标点、符号后剩下的字母 / 数字 / 汉字 / 假名 */
    fun effectiveLength(text: String): Int {
        var count = 0
        for (c in text) {
            if (c.isLetterOrDigit()) count++
        }
        return count
    }

    /** 段内切分：句末标点处断开；没有标点的超长句按 MAX_LINE_CHARS 硬切 */
    private fun splitSegment(text: String): List<String> {
        val pieces = ArrayList<String>()
        val sb = StringBuilder()
        for (c in text) {
            sb.append(c)
            val hardBreak = effectiveLength(sb.toString()) >= MAX_LINE_CHARS
            if (c in sentenceEnds || hardBreak) {
                val piece = sb.toString().trim()
                if (piece.isNotEmpty()) pieces += piece
                sb.setLength(0)
            }
        }
        val tail = sb.toString().trim()
        if (tail.isNotEmpty()) pieces += tail
        return pieces
    }
}
