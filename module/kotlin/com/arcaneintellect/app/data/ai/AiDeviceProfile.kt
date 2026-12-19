package com.arcaneintellect.app.data.ai

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import kotlin.math.floor

enum class DeviceTier(val label: String) {
    HIGH("高性能设备"),
    MID("中端设备"),
    LOW("入门设备"),
    UNSUPPORTED("不支持")
}

enum class ModelFit(val label: String) {
    PRIMARY("推荐"),
    GOOD("可流畅运行"),
    USABLE("可用 · 速度较慢"),
    BLOCKED("内存不足，不可用")
}

/** 设备信息快照（进程内懒加载一次；可纯 JVM 构造用于单测） */
data class AiDeviceProfile(
    val totalRamBytes: Long,
    val isLowRam: Boolean,
    val cores: Int,
    val abis: List<String>,
    val socModel: String
) {
    /**
     * 标称内存（GB）。
     *
     * Android 的 `totalMem` 会比标称少约 0.4–0.8GB（16GB 机常报 15.xGB），
     * 直接取整会把 16GB 误判成 15GB、12GB 误判成 11GB，导致高门槛模型被错误置灰。
     * 这里加回 0.8GB 再向下取整，还原厂商标称容量。
     */
    val effectiveRamGb: Int
        get() = floor(totalRamBytes / 1_000_000_000.0 + 0.8).toInt().coerceAtLeast(0)

    val hasArm64: Boolean
        get() = abis.any { it.equals("arm64-v8a", ignoreCase = true) }

    val tier: DeviceTier
        get() = when {
            !hasArm64 || isLowRam || effectiveRamGb < 6 -> DeviceTier.UNSUPPORTED
            effectiveRamGb < 8 -> DeviceTier.LOW
            effectiveRamGb < 12 -> DeviceTier.MID
            else -> DeviceTier.HIGH
        }

    /** 给界面用的一句话评估 */
    val summary: String
        get() {
            val soc = socModel.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            return "${tier.label} · ${effectiveRamGb}GB 内存 · ${cores} 核$soc"
        }

    fun fit(spec: AiModelSpec): ModelFit = when {
        !hasArm64 -> ModelFit.BLOCKED
        effectiveRamGb < spec.minRamGb -> ModelFit.BLOCKED
        effectiveRamGb >= spec.recommendedRamGb && spec.isDefault -> ModelFit.PRIMARY
        effectiveRamGb >= spec.recommendedRamGb -> ModelFit.GOOD
        else -> ModelFit.USABLE
    }

    /**
     * 某类模型排序：`PRIMARY > GOOD > USABLE > BLOCKED`，同标签按体积升序；
     * 标签相同且体积相同按目录顺序（稳定排序）。
     */
    fun sort(specs: List<AiModelSpec>): List<AiModelSpec> {
        fun rank(fit: ModelFit): Int = when (fit) {
            ModelFit.PRIMARY -> 0
            ModelFit.GOOD -> 1
            ModelFit.USABLE -> 2
            ModelFit.BLOCKED -> 3
        }
        return specs.sortedWith(
            compareBy<AiModelSpec> { rank(fit(it)) }.thenBy { it.totalBytes }
        )
    }

    /** 推荐文案（设备评估卡下方的一句说明） */
    fun recommendationText(): String = when (tier) {
        DeviceTier.UNSUPPORTED ->
            if (!hasArm64) "当前设备不是 64 位 ARM，无法运行本地 AI"
            else "内存不足 6GB，无法运行本地翻译模型；语音识别仍可在 4GB 以上使用"
        DeviceTier.LOW -> "建议下载 Qwen3.5 0.8B（可用 · 速度较慢）与 SenseVoice 语音识别"
        DeviceTier.MID -> "建议下载 Qwen3.5 0.8B（推荐）与 SenseVoice 语音识别；2B 模型速度较慢"
        DeviceTier.HIGH ->
            if (effectiveRamGb >= 16) "设备性能充足：翻译质量优先选 Hy-MT3 1.8B，求快选 Qwen3.5 0.8B；也可尝试 2B / 4B"
            else "设备性能良好：翻译质量优先选 Hy-MT3 1.8B，求快选 Qwen3.5 0.8B，2B 可作高质量选项"
    }

    companion object {
        /** 从系统采集（需要在 Android 进程里调用；失败项用保守默认值） */
        fun collect(context: Context): AiDeviceProfile {
            val app = context.applicationContext
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            runCatching { am?.getMemoryInfo(mi) }
            val total = if (mi.totalMem > 0) mi.totalMem else 8L * 1024 * 1024 * 1024
            val lowRam = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val abis = runCatching { Build.SUPPORTED_ABIS?.toList().orEmpty() }.getOrDefault(emptyList())
            val soc = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE
            }.getOrNull().orEmpty()
            return AiDeviceProfile(
                totalRamBytes = total,
                isLowRam = lowRam,
                cores = cores,
                abis = abis,
                socModel = soc
            )
        }
    }
}
