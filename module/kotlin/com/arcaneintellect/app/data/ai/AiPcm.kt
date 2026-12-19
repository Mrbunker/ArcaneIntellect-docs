package com.arcaneintellect.app.data.ai

import kotlin.math.floor

/**
 * 音频 PCM 下混 / 重采样纯函数（设计稿 §7.2 / §12.1）。
 *
 * 输入是 MediaCodec 解出的浮点 PCM（交错、设备原生采样率/声道数），
 * 输出是 16kHz / 16bit / 单声道 little-endian，供 sherpa-onnx 离线识别使用。
 * 语音识别对采样质量要求不高，线性插值足够。
 */
object AiPcm {

    const val TARGET_SAMPLE_RATE = 16_000

    /** 交错多声道 → 单声道（各声道取平均） */
    fun mixToMono(interleaved: FloatArray, channels: Int): FloatArray {
        if (channels <= 1) return interleaved
        val frames = interleaved.size / channels
        val out = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0f
            val base = f * channels
            for (c in 0 until channels) sum += interleaved[base + c]
            out[f] = sum / channels
        }
        return out
    }

    /** 整段线性插值重采样（测试与短片段用；长音频走 [StreamingResampler]） */
    fun resampleLinear(input: FloatArray, inRate: Int, outRate: Int): FloatArray {
        if (input.isEmpty() || inRate <= 0 || outRate <= 0) return FloatArray(0)
        if (inRate == outRate) return input.copyOf()
        val outLen = ((input.size.toLong() * outRate) / inRate).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val step = inRate.toDouble() / outRate
        for (i in 0 until outLen) {
            val pos = i * step
            val i0 = floor(pos).toInt().coerceIn(0, input.lastIndex)
            val i1 = (i0 + 1).coerceAtMost(input.lastIndex)
            val frac = (pos - i0).toFloat()
            out[i] = input[i0] * (1f - frac) + input[i1] * frac
        }
        return out
    }

    /** 浮点采样（-1..1）→ 16bit little-endian 字节 */
    fun toPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        var j = 0
        for (s in samples) {
            val v = (s.coerceIn(-1f, 1f) * 32767f).toInt()
            out[j++] = (v and 0xFF).toByte()
            out[j++] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 16bit little-endian 字节 → 浮点采样 */
    fun pcm16ToFloat(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FloatArray {
        val n = (length / 2).coerceAtLeast(0)
        val out = FloatArray(n)
        for (i in 0 until n) {
            val lo = bytes[offset + i * 2].toInt() and 0xFF
            val hi = bytes[offset + i * 2 + 1].toInt()
            val v = (hi shl 8) or lo
            out[i] = v / 32768f
        }
        return out
    }

    /** 把一小段 PCM16 字节转换为单声道浮点采样（给定声道数） */
    fun pcm16BytesToMono(bytes: ByteArray, channels: Int): FloatArray {
        val f = pcm16ToFloat(bytes)
        return mixToMono(f, channels)
    }
}

/**
 * 流式重采样器：逐块喂入单声道浮点采样，按块输出重采样后的单声道浮点采样。
 *
 * 跨块保留最后一个输入采样做线性插值的左端点，避免块边界出现咔哒声；
 * 相位跨块延续，输出长度与整段重采样一致（误差 ±1 采样）。
 */
class StreamingResampler(
    private val inRate: Int,
    private val outRate: Int,
    private val sink: (FloatArray) -> Unit
) {
    private var last = 0f
    private var hasLast = false
    private var globalSamples = 0L
    private var nextOutPos = 0.0
    private val step = inRate.toDouble() / outRate

    fun feed(mono: FloatArray) {
        if (mono.isEmpty()) return
        if (inRate == outRate) {
            sink(mono)
            globalSamples += mono.size
            last = mono.last()
            hasLast = true
            return
        }
        // buf[0] 是上一块最后一个采样（第一块用本块第一个采样顶替）
        val n = mono.size
        val buf = FloatArray(n + 1)
        buf[0] = if (hasLast) last else mono[0]
        System.arraycopy(mono, 0, buf, 1, n)
        // 本块 buf 下标 ↔ 全局采样下标：bufIndex = globalIdx - blockStart + 1
        val blockStart = globalSamples
        val outLenEstimate = ((n / step).toInt() + 2)
        val out = FloatArray(outLenEstimate)
        var count = 0
        while (true) {
            val local = nextOutPos - blockStart + 1.0
            val i0 = floor(local).toInt()
            if (i0 < 0) {
                nextOutPos += step
                continue
            }
            if (i0 + 1 > n) break
            val frac = (local - i0).toFloat()
            val v = buf[i0] * (1f - frac) + buf[i0 + 1] * frac
            if (count == out.size) break
            out[count++] = v
            nextOutPos += step
        }
        if (count > 0) sink(if (count == out.size) out else out.copyOf(count))
        globalSamples += n
        last = mono[n - 1]
        hasLast = true
    }

    fun finish() = Unit
}
