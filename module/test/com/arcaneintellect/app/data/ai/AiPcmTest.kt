package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** PCM 下混 / 重采样 / 16bit 编解码（设计稿 §7.2）。 */
class AiPcmTest {

    @Test
    fun `mixToMono 立体声取平均 单声道原样返回`() {
        val stereo = floatArrayOf(1f, 0f, 0.5f, 0.5f, -1f, 1f)
        assertArrayEquals(floatArrayOf(0.5f, 0.5f, 0f), AiPcm.mixToMono(stereo, 2), 1e-6f)
        assertArrayEquals(stereo, AiPcm.mixToMono(stereo, 1), 0f)
        // 非整数帧：多余采样被忽略
        assertArrayEquals(floatArrayOf(0.5f), AiPcm.mixToMono(floatArrayOf(1f, 0f, 9f), 2), 1e-6f)
    }

    @Test
    fun `resampleLinear 同采样率返回副本`() {
        val input = floatArrayOf(0.1f, 0.2f, 0.3f)
        val out = AiPcm.resampleLinear(input, 16_000, 16_000)
        assertArrayEquals(input, out, 0f)
        assertTrue(out !== input)
    }

    @Test
    fun `resampleLinear 降采样按线性插值取值`() {
        val input = floatArrayOf(0f, 1f, 2f, 3f, 4f, 5f)
        // 48k → 16k：输出 2 点，位置 0 与 3
        val out = AiPcm.resampleLinear(input, 48_000, 16_000)
        assertEquals(2, out.size)
        assertEquals(0f, out[0], 1e-5f)
        assertEquals(3f, out[1], 1e-5f)
    }

    @Test
    fun `resampleLinear 升采样输出长度按比例且端点正确`() {
        val input = floatArrayOf(0f, 1f)
        val out = AiPcm.resampleLinear(input, 8_000, 16_000)
        assertEquals(4, out.size)
        assertEquals(0f, out[0], 1e-5f)
        assertEquals(0.5f, out[1], 1e-5f)
        // pos=1.0 与 1.5：超出最后一个采样的位置都钳到末点
        assertEquals(1f, out[2], 1e-5f)
        assertEquals(1f, out[3], 1e-5f)
    }

    @Test
    fun `resampleLinear 空输入或非法采样率返回空数组`() {
        assertEquals(0, AiPcm.resampleLinear(FloatArray(0), 16_000, 48_000).size)
        assertEquals(0, AiPcm.resampleLinear(floatArrayOf(1f), 0, 48_000).size)
        assertEquals(0, AiPcm.resampleLinear(floatArrayOf(1f), 16_000, -1).size)
    }

    @Test
    fun `toPcm16 与 pcm16ToFloat 往返一致`() {
        val samples = floatArrayOf(0f, 0.5f, -0.5f, 1f, -1f)
        val bytes = AiPcm.toPcm16(samples)
        assertEquals(samples.size * 2, bytes.size)
        val back = AiPcm.pcm16ToFloat(bytes)
        assertEquals(samples.size, back.size)
        for (i in samples.indices) {
            assertEquals(samples[i], back[i], 1e-3f)
        }
    }

    @Test
    fun `toPcm16 对超范围采样做钳位`() {
        val bytes = AiPcm.toPcm16(floatArrayOf(2f, -2f))
        val back = AiPcm.pcm16ToFloat(bytes)
        assertEquals(32767, (back[0] * 32768f).toInt())
        assertEquals(-32767, (back[1] * 32768f).toInt())
    }

    @Test
    fun `pcm16ToFloat 支持偏移与长度且忽略半个采样`() {
        val bytes = AiPcm.toPcm16(floatArrayOf(9f, 0.25f, -0.25f, 9f))
        val mid = AiPcm.pcm16ToFloat(bytes, offset = 2, length = 5) // 4 字节有效 = 2 采样
        assertEquals(2, mid.size)
        assertEquals(0.25f, mid[0], 1e-3f)
        assertEquals(-0.25f, mid[1], 1e-3f)
    }

    @Test
    fun `pcm16BytesToMono 按声道下混`() {
        // 两个立体声帧：(1, -1) → 0；(0.5, 0.5) → 0.5
        val monoFloat = floatArrayOf(1f, -1f, 0.5f, 0.5f)
        val bytes = AiPcm.toPcm16(monoFloat)
        val mono = AiPcm.pcm16BytesToMono(bytes, channels = 2)
        assertEquals(2, mono.size)
        assertEquals(0f, mono[0], 1e-3f)
        assertEquals(0.5f, mono[1], 1e-3f)
    }

    // ─────────────────────────── StreamingResampler ───────────────────────────

    @Test
    fun `StreamingResampler 跨块连续 48k 降到 16k 输出正确`() {
        // 爬坡输入 0..959（48k），按 480 采样分两块喂入，期望输出第 k 点 ≈ 输入第 3k 点
        val input = FloatArray(960) { it.toFloat() }
        val out = ArrayList<Float>()
        val resampler = StreamingResampler(48_000, 16_000) { chunk -> chunk.forEach { out += it } }
        resampler.feed(input.copyOfRange(0, 480))
        resampler.feed(input.copyOfRange(480, 960))
        assertEquals(320, out.size)
        for (k in 0 until 320) {
            assertEquals(input[3 * k], out[k], 1e-2f)
        }
        // 块边界处不应出现跳变或毛刺
        for (k in 1 until out.size) {
            assertTrue("第 $k 点跳变过大", kotlin.math.abs(out[k] - out[k - 1]) <= 3.5f)
        }
    }

    @Test
    fun `StreamingResampler 同采样率直接透传`() {
        val out = ArrayList<Float>()
        val resampler = StreamingResampler(16_000, 16_000) { chunk -> chunk.forEach { out += it } }
        val a = floatArrayOf(0f, 0.5f)
        val b = floatArrayOf(-0.5f, 1f)
        resampler.feed(a)
        resampler.feed(b)
        resampler.feed(FloatArray(0))
        resampler.finish()
        assertEquals(listOf(0f, 0.5f, -0.5f, 1f), out)
    }

    @Test
    fun `StreamingResampler 升采样 8k 到 16k 输出长度约为两倍`() {
        val input = FloatArray(800) { kotlin.math.sin(it * 0.05f) }
        val out = ArrayList<Float>()
        val resampler = StreamingResampler(8_000, 16_000) { chunk -> chunk.forEach { out += it } }
        for (start in input.indices step 200) {
            resampler.feed(input.copyOfRange(start, start + 200))
        }
        assertEquals(AiPcm.TARGET_SAMPLE_RATE, 16_000)
        // 块边界需要等下一块的首采样才能插值，末尾最多少输出几个采样（误差 ≤ 4）
        assertTrue("实际输出 ${out.size}", kotlin.math.abs(out.size - 1600) <= 4)
        // 首点对应输入首点（线性插值左端用本块首采样顶替）
        assertEquals(input[0], out[0], 1e-4f)
    }
}
