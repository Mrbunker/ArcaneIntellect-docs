package com.arcaneintellect.app.data.ai

/** 模型类别：翻译（GGUF）与语音识别（ONNX） */
enum class AiModelKind { TRANSLATION, ASR }

/** ASR 模型类型：决定 SherpaBridge 使用哪种识别器配置 */
enum class AsrModelType { SENSE_VOICE, DOLPHIN }

data class AiModelFile(
    /** 保存到模型目录的相对文件名，如 `model.gguf` / `model.int8.onnx` / `tokens.txt` */
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
    /** 主源在前，镜像在后（全部 https） */
    val urls: List<String>
)

data class AiModelSpec(
    val id: String,
    val kind: AiModelKind,
    val asrType: AsrModelType? = null,
    val name: String,
    val summary: String,
    /** 清单变更 +1；旧安装（installed.json 版本不一致）视为未安装 */
    val version: Int,
    val files: List<AiModelFile>,
    /** 低于此内存（标称 GB）禁止下载（BLOCKED） */
    val minRamGb: Int,
    /** 达到此内存即为可流畅运行；介于两者为「可用 · 速度较慢」 */
    val recommendedRamGb: Int,
    /** 每类仅一个：标「推荐」并置顶 */
    val isDefault: Boolean = false,
    val licenseName: String,
    val licenseUrl: String,
    /** 仅翻译模型：译文缓存失效用 */
    val promptVersion: Int = 0,
    /** 是否为用户本地导入（不在内置目录里，只能删除不能更新） */
    val imported: Boolean = false
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
    val isTranslation: Boolean get() = kind == AiModelKind.TRANSLATION
    val isAsr: Boolean get() = kind == AiModelKind.ASR
}

/**
 * 内置模型清单（设计稿 §4.1 / §4.1.1，2026-12-19 核对）。
 *
 * 链接一律固定 revision（commit hash），上游更新不会导致 SHA-256 校验失败；
 * 每个文件给 2–3 个来源，下载器按序尝试。目录硬编码在 APK 中（离线可用）。
 */
object AiModelCatalog {

    private const val HF = "https://huggingface.co"
    private const val HF_MIRROR = "https://hf-mirror.com"
    private const val MODELSCOPE = "https://www.modelscope.cn/models"

    const val HY_MT3_ID = "hy-mt3-1.8b-q4"
    private const val HY_MT3_REPO = "tencent/Hy-MT3-1.8B-GGUF"
    private const val HY_MT3_REV = "02969629feae5b30a9c084179517a5de188f8862"

    private val APACHE = "Apache-2.0"
    private val APACHE_URL = "https://www.apache.org/licenses/LICENSE-2.0"
    private const val SENSEVOICE_LICENSE = "FunASR Model License（以模型仓库 LICENSE 为准）"
    private const val SENSEVOICE_LICENSE_URL =
        "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"

    private fun hfUrls(repo: String, revision: String, file: String): List<String> = listOf(
        "$HF/$repo/resolve/$revision/$file",
        "$HF_MIRROR/$repo/resolve/$revision/$file"
    )

    private fun asrUrls(msRepo: String, hfRepo: String, revision: String, file: String): List<String> = listOf(
        "$MODELSCOPE/$msRepo/resolve/master/$file",
        "$HF/$hfRepo/resolve/$revision/$file",
        "$HF_MIRROR/$hfRepo/resolve/$revision/$file"
    )

    private fun ggufFile(repo: String, revision: String, remoteName: String, size: Long, sha: String) =
        AiModelFile(
            name = "model.gguf",
            sizeBytes = size,
            sha256 = sha,
            urls = hfUrls(repo, revision, remoteName)
        )

    private val QWEN35_08B_REPO = "ggml-org/Qwen3.5-0.8B-GGUF"
    private val QWEN35_08B_REV = "1c0b5292de5ccd62235595d1557c0d70d46c3d9d"
    private val QWEN35_4B_REPO = "ggml-org/Qwen3.5-4B-GGUF"
    private val QWEN35_4B_REV = "8d43d974efc48399cb58957ad49c8b26bf5a109c"
    private val QWEN3_06B_REPO = "ggml-org/Qwen3-0.6B-GGUF"
    private val QWEN3_06B_REV = "afe8ad3577aa22500b3cd1c880f153b3b0e1cae8"
    private val QWEN3_17B_REPO = "ggml-org/Qwen3-1.7B-GGUF"
    private val QWEN3_17B_REV = "daeb8e2d528a760970442092f6bf1e55c3b659eb"
    private val UNSLOTH_2B_REPO = "unsloth/Qwen3.5-2B-GGUF"
    private val UNSLOTH_2B_REV = "f6d5376be1edb4d416d56da11e5397a961aca8ae"

    private val SENSEVOICE_MS = "pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue"
    private val SENSEVOICE_HF = "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
    private val SENSEVOICE_REV = "2365baeacb507f821a0c8120fcee3d484dba7a07"
    private val DOLPHIN_REPO = "csukuangfj/sherpa-onnx-dolphin-base-ctc-multi-lang-int8-2025-04-02"
    private val DOLPHIN_REV = "1f3a53d0ecf658f8b0974e2cfde368eee40732fa"

    val specs: List<AiModelSpec> = listOf(
        // ── 翻译模型（GGUF，纯文本权重，不需要 mmproj） ──
        AiModelSpec(
            id = "qwen3.5-0.8b-q4",
            kind = AiModelKind.TRANSLATION,
            name = "Qwen3.5 0.8B · Q4_0",
            summary = "体积最小的一档，日常标题与字幕翻译够用，速度快",
            version = 1,
            files = listOf(
                ggufFile(
                    QWEN35_08B_REPO, QWEN35_08B_REV, "Qwen3.5-0.8B-Q4_0.gguf",
                    563_036_064L, "57d1997790d1744fba5b40a7317df71ea5e2acee28c47e78f0cce39c0703f8cf"
                )
            ),
            minRamGb = 6,
            recommendedRamGb = 8,
            isDefault = true,
            licenseName = APACHE,
            licenseUrl = APACHE_URL,
            promptVersion = 1
        ),
        AiModelSpec(
            id = HY_MT3_ID,
            kind = AiModelKind.TRANSLATION,
            name = "Hy-MT3 1.8B · Q4_K_M",
            summary = "专用离线翻译模型，适合日语标题、文件名和字幕",
            version = 1,
            files = listOf(ggufFile(
                HY_MT3_REPO, HY_MT3_REV, "Hy-MT3-1.8B-Q4_K_M.gguf",
                1_348_432_160L, "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942"
            )),
            minRamGb = 8,
            recommendedRamGb = 12,
            licenseName = APACHE,
            licenseUrl = "$HF/$HY_MT3_REPO/blob/$HY_MT3_REV/LICENSE.txt",
            promptVersion = 1
        ),
        AiModelSpec(
            id = "qwen3.5-0.8b-q8",
            kind = AiModelKind.TRANSLATION,
            name = "Qwen3.5 0.8B · Q8_0",
            summary = "小模型高保真版，译文更稳定，速度略慢",
            version = 1,
            files = listOf(
                ggufFile(
                    QWEN35_08B_REPO, QWEN35_08B_REV, "Qwen3.5-0.8B-Q8_0.gguf",
                    833_590_240L, "49738991d8d1441056f9048043a518bf61ff8c83bb51eed9b621358f7797da30"
                )
            ),
            minRamGb = 8,
            recommendedRamGb = 12,
            licenseName = APACHE,
            licenseUrl = APACHE_URL,
            promptVersion = 1
        ),
        AiModelSpec(
            id = "qwen3.5-2b-ud-q4",
            kind = AiModelKind.TRANSLATION,
            name = "Qwen3.5 2B · UD-Q4_K_XL",
            summary = "高质量推荐：长句和口语更自然，速度较慢",
            version = 1,
            files = listOf(
                ggufFile(
                    UNSLOTH_2B_REPO, UNSLOTH_2B_REV, "Qwen3.5-2B-UD-Q4_K_XL.gguf",
                    1_339_752_704L, "0af96165ea615bea39a04118d63f0b6d35908aea850ee4a51aa6151d851b8b35"
                )
            ),
            minRamGb = 8,
            recommendedRamGb = 12,
            licenseName = APACHE,
            licenseUrl = APACHE_URL,
            promptVersion = 1
        ),
        AiModelSpec(
            id = "qwen3.5-4b-q4",
            kind = AiModelKind.TRANSLATION,
            name = "Qwen3.5 4B · Q4_K_M",
            summary = "16GB 旗舰专属 · 极致质量，很慢，仅建议离线高质量场景",
            version = 1,
            files = listOf(
                ggufFile(
                    QWEN35_4B_REPO, QWEN35_4B_REV, "Qwen3.5-4B-Q4_K_M.gguf",
                    3_032_091_584L, "217002fa8008ef4fc6d548353a3aebef055a96e6ff8e0e2c0953ef8254a89c14"
                )
            ),
            minRamGb = 16,
            recommendedRamGb = 16,
            licenseName = APACHE,
            licenseUrl = APACHE_URL,
            promptVersion = 1
        ),
        AiModelSpec(
            id = "qwen3-0.6b-q4",
            kind = AiModelKind.TRANSLATION,
            name = "Qwen3 0.6B · Q4_0",
            summary = "超轻量 / 老机首选，最快，质量有限",
            version = 1,
            files = listOf(
                ggufFile(
                    QWEN3_06B_REPO, QWEN3_06B_REV, "Qwen3-0.6B-Q4_0.gguf",
                    428_970_080L, "da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4"
                )
            ),
            minRamGb = 4,
            recommendedRamGb = 6,
            licenseName = APACHE,
            licenseUrl = APACHE_URL,
            promptVersion = 1
        ),
        AiModelSpec(
            id = "qwen3-1.7b-q4",
            kind = AiModelKind.TRANSLATION,
            name = "Qwen3 1.7B · Q4_K_M",
            summary = "旧架构兼容备选，质量介于 0.8B 与 2B 之间",
            version = 1,
            files = listOf(
                ggufFile(
                    QWEN3_17B_REPO, QWEN3_17B_REV, "Qwen3-1.7B-Q4_K_M.gguf",
                    1_282_439_264L, "d2387ca2dbfee2ffabce7120d3770dadca0b293052bc2f0e138fdc940d9bc7b5"
                )
            ),
            minRamGb = 8,
            recommendedRamGb = 12,
            licenseName = APACHE,
            licenseUrl = APACHE_URL,
            promptVersion = 1
        ),
        // ── 语音识别模型（sherpa-onnx / ONNX；Silero VAD 随后端内置，不单独下载） ──
        AiModelSpec(
            id = "sensevoice-small-int8",
            kind = AiModelKind.ASR,
            asrType = AsrModelType.SENSE_VOICE,
            name = "SenseVoice-Small · int8",
            summary = "推荐：中英日韩粤，带时间戳与音频事件，约 229MB",
            version = 1,
            files = listOf(
                AiModelFile(
                    name = "model.int8.onnx",
                    sizeBytes = 239_233_841L,
                    sha256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                    urls = asrUrls(SENSEVOICE_MS, SENSEVOICE_HF, SENSEVOICE_REV, "model.int8.onnx")
                ),
                AiModelFile(
                    name = "tokens.txt",
                    sizeBytes = 315_894L,
                    sha256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
                    urls = asrUrls(SENSEVOICE_MS, SENSEVOICE_HF, SENSEVOICE_REV, "tokens.txt")
                )
            ),
            minRamGb = 4,
            recommendedRamGb = 6,
            isDefault = true,
            licenseName = SENSEVOICE_LICENSE,
            licenseUrl = SENSEVOICE_LICENSE_URL
        ),
        AiModelSpec(
            id = "dolphin-base-int8",
            kind = AiModelKind.ASR,
            asrType = AsrModelType.DOLPHIN,
            name = "Dolphin Base CTC · int8",
            summary = "超轻量备选：40+ 语种，约 104MB",
            version = 1,
            files = listOf(
                AiModelFile(
                    name = "model.int8.onnx",
                    sizeBytes = 103_729_802L,
                    sha256 = "a3aa46c97f3f60f135ff949793cb05fabe7a0b3c484dc2e3cc699d354ee11b76",
                    urls = asrUrls(DOLPHIN_REPO, DOLPHIN_REPO, DOLPHIN_REV, "model.int8.onnx")
                ),
                AiModelFile(
                    name = "tokens.txt",
                    sizeBytes = 504_662L,
                    sha256 = "c3788261a51df1899ea4b210b552cd42139204de72c0ad60f6cebb199078872e",
                    urls = asrUrls(DOLPHIN_REPO, DOLPHIN_REPO, DOLPHIN_REV, "tokens.txt")
                )
            ),
            minRamGb = 4,
            recommendedRamGb = 6,
            licenseName = APACHE,
            licenseUrl = APACHE_URL
        )
    )

    fun byId(id: String): AiModelSpec? = specs.firstOrNull { it.id == id }

    fun translationSpecs(): List<AiModelSpec> = specs.filter { it.isTranslation }

    fun asrSpecs(): List<AiModelSpec> = specs.filter { it.isAsr }

    /** 某类里标「推荐」的那个（目录不变量：每类恰一个） */
    fun defaultOf(kind: AiModelKind): AiModelSpec? =
        specs.firstOrNull { it.kind == kind && it.isDefault } ?: specs.firstOrNull { it.kind == kind }
}
