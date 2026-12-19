package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设备评估与模型分档（设计稿 §5）。 */
class AiDeviceProfileTest {

    private fun profile(ramGb: Int, abis: List<String> = listOf("arm64-v8a"), lowRam: Boolean = false) =
        AiDeviceProfile(
            // 模拟 Android 报告的总内存比标称少 0.6–0.7GB
            totalRamBytes = (ramGb * 1_000_000_000L) - 650_000_000L,
            isLowRam = lowRam,
            cores = 8,
            abis = abis,
            socModel = "SM8550"
        )

    @Test
    fun `effectiveRamGb 加回 0_8GB 还原厂商标称容量`() {
        assertEquals(16, profile(16).effectiveRamGb)
        assertEquals(12, profile(12).effectiveRamGb)
        assertEquals(8, profile(8).effectiveRamGb)
        assertEquals(6, profile(6).effectiveRamGb)
        assertEquals(4, profile(4).effectiveRamGb)
        // 极端的 0 内存不出现负数
        assertEquals(0, AiDeviceProfile(0, false, 8, listOf("arm64-v8a"), "").effectiveRamGb)
    }

    @Test
    fun `tier 按内存与 64 位 ARM 分档`() {
        assertEquals(DeviceTier.HIGH, profile(16).tier)
        assertEquals(DeviceTier.HIGH, profile(12).tier)
        assertEquals(DeviceTier.MID, profile(8).tier)
        assertEquals(DeviceTier.LOW, profile(6).tier)
        assertEquals(DeviceTier.UNSUPPORTED, profile(4).tier)
        assertEquals(DeviceTier.UNSUPPORTED, profile(16).copy(abis = listOf("armeabi-v7a")).tier)
        assertEquals(DeviceTier.UNSUPPORTED, profile(16, lowRam = true).tier)
    }

    @Test
    fun `hasArm64 不区分大小写`() {
        assertTrue(profile(8, listOf("arm64-v8a")).hasArm64)
        assertTrue(profile(8, listOf("ARM64-V8A", "armeabi-v7a")).hasArm64)
        assertFalse(profile(8, listOf("x86_64")).hasArm64)
        assertFalse(profile(8, emptyList()).hasArm64)
    }

    @Test
    fun `16GB 骁龙 8 Gen 2 的推荐结果`() {
        val p = profile(16)
        val fits = AiModelCatalog.translationSpecs().associate { it.id to p.fit(it) }
        assertEquals(ModelFit.PRIMARY, fits["qwen3.5-0.8b-q4"])     // 唯一 PRIMARY（isDefault + 达到推荐内存）
        assertEquals(ModelFit.GOOD, fits["qwen3.5-0.8b-q8"])
        assertEquals(ModelFit.GOOD, fits["qwen3.5-2b-ud-q4"])
        assertEquals(ModelFit.GOOD, fits["qwen3.5-4b-q4"])
        assertEquals(ModelFit.GOOD, fits["qwen3-0.6b-q4"])
        assertEquals(ModelFit.GOOD, fits["qwen3-1.7b-q4"])
        // 翻译模型里只有一个是 PRIMARY
        assertEquals(1, fits.values.count { it == ModelFit.PRIMARY })
    }

    @Test
    fun `6GB 入门机 大模型不可用 只有小模型可用`() {
        val p = profile(6)
        assertEquals(ModelFit.USABLE, p.fit(AiModelCatalog.byId("qwen3.5-0.8b-q4")!!))
        assertEquals(ModelFit.BLOCKED, p.fit(AiModelCatalog.byId("qwen3.5-0.8b-q8")!!))
        assertEquals(ModelFit.BLOCKED, p.fit(AiModelCatalog.byId("qwen3.5-2b-ud-q4")!!))
        assertEquals(ModelFit.BLOCKED, p.fit(AiModelCatalog.byId("qwen3.5-4b-q4")!!))
        assertEquals(ModelFit.BLOCKED, p.fit(AiModelCatalog.byId("qwen3-1.7b-q4")!!))
        assertEquals(ModelFit.GOOD, p.fit(AiModelCatalog.byId("qwen3-0.6b-q4")!!))
    }

    @Test
    fun `12GB 设备 4B 被拦 2B 与 0_8B 高保真可流畅`() {
        val p = profile(12)
        assertEquals(ModelFit.BLOCKED, p.fit(AiModelCatalog.byId("qwen3.5-4b-q4")!!))
        assertEquals(ModelFit.GOOD, p.fit(AiModelCatalog.byId("qwen3.5-2b-ud-q4")!!))
        assertEquals(ModelFit.GOOD, p.fit(AiModelCatalog.byId("qwen3.5-0.8b-q8")!!))
        assertEquals(ModelFit.PRIMARY, p.fit(AiModelCatalog.byId("qwen3.5-0.8b-q4")!!))
    }

    @Test
    fun `非 arm64 设备所有模型都是 BLOCKED`() {
        val p = profile(16, abis = listOf("x86_64"))
        assertTrue(AiModelCatalog.specs.all { p.fit(it) == ModelFit.BLOCKED })
    }

    @Test
    fun `ASR 模型在 4GB 为可用 6GB 为推荐`() {
        val sense = AiModelCatalog.byId("sensevoice-small-int8")!!
        val dolphin = AiModelCatalog.byId("dolphin-base-int8")!!
        assertEquals(ModelFit.PRIMARY, profile(6).fit(sense))
        assertEquals(ModelFit.GOOD, profile(6).fit(dolphin))
        assertEquals(ModelFit.USABLE, profile(4).fit(sense))
        assertEquals(ModelFit.BLOCKED, profile(2).fit(sense))
    }

    @Test
    fun `sort 按 PRIMARY GOOD USABLE BLOCKED 排序 同档按体积升序`() {
        val sorted16 = profile(16).sort(AiModelCatalog.translationSpecs())
        assertEquals("qwen3.5-0.8b-q4", sorted16.first().id)
        val goodIds = sorted16.drop(1).map { it.id }
        assertEquals(
            listOf("qwen3-0.6b-q4", "qwen3.5-0.8b-q8", "qwen3-1.7b-q4", "qwen3.5-2b-ud-q4", AiModelCatalog.HY_MT3_ID, "qwen3.5-4b-q4"),
            goodIds
        )
        assertEquals(AiModelCatalog.translationSpecs().size, sorted16.size)

        val sorted6 = profile(6).sort(AiModelCatalog.translationSpecs())
        assertEquals("qwen3-0.6b-q4", sorted6.first().id)   // GOOD 排第一
        assertEquals("qwen3.5-0.8b-q4", sorted6[1].id)      // 其后才是 USABLE
        val blocked = sorted6.drop(2).map { it.id }
        assertEquals(
            listOf("qwen3.5-0.8b-q8", "qwen3-1.7b-q4", "qwen3.5-2b-ud-q4", AiModelCatalog.HY_MT3_ID, "qwen3.5-4b-q4"),
            blocked
        )
    }

    @Test
    fun `summary 与 recommendationText 文案`() {
        val s = profile(16).summary
        assertTrue(s.contains("高性能设备"))
        assertTrue(s.contains("16GB"))
        assertTrue(s.contains("8 核"))
        assertTrue(s.contains("SM8550"))

        assertTrue(profile(16).recommendationText().contains("Qwen3.5 0.8B"))
        assertTrue(profile(12).recommendationText().contains("2B"))
        assertTrue(profile(8).recommendationText().contains("推荐"))
        assertTrue(profile(6).recommendationText().contains("速度较慢"))
        assertTrue(profile(4).recommendationText().contains("6GB"))
        assertTrue(profile(16, abis = listOf("x86_64")).recommendationText().contains("64 位 ARM"))
    }
}
