package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内置模型目录的不变量（设计稿 §4.1）。 */
class AiModelCatalogTest {

    @Test
    fun `模型 id 唯一且分类正确`() {
        val ids = AiModelCatalog.specs.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it.matches(Regex("[a-z0-9][a-z0-9.\\-]*")) })
        assertEquals(AiModelCatalog.specs.size, AiModelCatalog.translationSpecs().size + AiModelCatalog.asrSpecs().size)
        assertTrue(AiModelCatalog.translationSpecs().all { it.isTranslation && it.kind == AiModelKind.TRANSLATION })
        assertTrue(AiModelCatalog.asrSpecs().all { it.isAsr && it.kind == AiModelKind.ASR })
    }

    @Test
    fun `每类恰有一个推荐模型`() {
        assertEquals(1, AiModelCatalog.specs.count { it.isDefault && it.isTranslation })
        assertEquals(1, AiModelCatalog.specs.count { it.isDefault && it.isAsr })
        assertNotNull(AiModelCatalog.defaultOf(AiModelKind.TRANSLATION))
        assertNotNull(AiModelCatalog.defaultOf(AiModelKind.ASR))
        assertEquals(
            AiModelCatalog.specs.first { it.isDefault && it.isTranslation },
            AiModelCatalog.defaultOf(AiModelKind.TRANSLATION)
        )
        assertEquals(
            AiModelCatalog.specs.first { it.isDefault && it.isAsr },
            AiModelCatalog.defaultOf(AiModelKind.ASR)
        )
    }

    @Test
    fun `翻译与识别模型的类型专属字段正确`() {
        AiModelCatalog.translationSpecs().forEach { spec ->
            assertNull("翻译模型不该有 asrType：${spec.id}", spec.asrType)
            assertTrue("翻译模型应带 promptVersion：${spec.id}", spec.promptVersion > 0)
            assertEquals("翻译模型权重文件名应为 model.gguf：${spec.id}", "model.gguf", spec.files.single().name)
            assertFalse(spec.imported)
        }
        AiModelCatalog.asrSpecs().forEach { spec ->
            assertNotNull("识别模型应指定 asrType：${spec.id}", spec.asrType)
            assertEquals(0, spec.promptVersion)
            assertTrue(spec.files.any { it.name == "tokens.txt" })
            assertTrue(spec.files.any { it.name.endsWith(".onnx") })
            assertFalse(spec.imported)
        }
    }

    @Test
    fun `每个文件都有 64 位 sha256 与 https 下载源`() {
        val hex = Regex("^[0-9a-f]{64}$")
        AiModelCatalog.specs.flatMap { spec -> spec.files.map { spec.id to it } }.forEach { (id, file) ->
            assertTrue("$id/${file.name} sha256 格式不对：${file.sha256}", hex.matches(file.sha256))
            assertTrue("$id/${file.name} 体积应为正", file.sizeBytes > 0)
            assertTrue("$id/${file.name} 至少有一个下载源", file.urls.isNotEmpty())
            file.urls.forEach { url ->
                assertTrue("$id/${file.name} 非 https：$url", url.startsWith("https://"))
                assertTrue("$id/${file.name} 链接含空白：$url", url.none { it.isWhitespace() })
            }
            // 主源唯一，其余为镜像
            assertEquals("$id/${file.name} 下载源重复", file.urls.size, file.urls.toSet().size)
        }
    }

    @Test
    fun `HuggingFace 链接固定 40 位 commit 而不是分支名`() {
        val sha40 = Regex("/resolve/[0-9a-f]{40}/")
        AiModelCatalog.specs.flatMap { it.files }.forEach { file ->
            file.urls.filter { it.contains("huggingface.co") || it.contains("hf-mirror.com") }.forEach { url ->
                assertTrue("HF 链接未固定 revision：$url", sha40.containsMatchIn(url))
                assertFalse("HF 链接使用了可变分支 main/master：$url", url.contains("/resolve/main/"))
            }
            file.urls.filter { it.contains("modelscope.cn") }.forEach { url ->
                assertTrue("ModelScope 链接缺少仓库名：$url", url.contains("/models/"))
            }
        }
    }

    @Test
    fun `内存门槛自洽 且许可信息完整`() {
        AiModelCatalog.specs.forEach { spec ->
            assertTrue("${spec.id} minRam 应 >= 4", spec.minRamGb >= 4)
            assertTrue("${spec.id} recommendedRam 应 >= minRam", spec.recommendedRamGb >= spec.minRamGb)
            // 4B 旗舰是 16GB 专属
            if (spec.id == "qwen3.5-4b-q4") assertEquals(16, spec.minRamGb)
        }
        AiModelCatalog.specs.forEach { spec ->
            assertTrue("${spec.id} 缺少许可名", spec.licenseName.isNotBlank())
            assertNotNull("${spec.id} summary 为空", spec.summary.takeIf { it.isNotBlank() })
            assertTrue("${spec.id} 版本号应为正", spec.version > 0)
            assertEquals(spec.files.sumOf { it.sizeBytes }, spec.totalBytes)
            assertFalse(spec.imported)
        }
    }

    @Test
    fun `byId 能查到全部模型 未知 id 返回 null`() {
        AiModelCatalog.specs.forEach { assertEquals(it, AiModelCatalog.byId(it.id)) }
        assertNull(AiModelCatalog.byId(""))
        assertNull(AiModelCatalog.byId("不存在"))
    }

    @Test
    fun `目录至少覆盖两档识别与多档翻译`() {
        assertTrue(AiModelCatalog.translationSpecs().size >= 4)
        assertTrue(AiModelCatalog.asrSpecs().size >= 2)
        assertEquals(AsrModelType.SENSE_VOICE, AiModelCatalog.byId("sensevoice-small-int8")?.asrType)
        assertEquals(AsrModelType.DOLPHIN, AiModelCatalog.byId("dolphin-base-int8")?.asrType)
        assertTrue("默认翻译模型应为 0.8B Q4", AiModelCatalog.byId("qwen3.5-0.8b-q4")!!.isDefault)
    }
}
