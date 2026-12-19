package com.arcaneintellect.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 模型目录布局、安装判定与本地导入清单（设计稿 §4.2 / §4.3）。 */
class AiModelStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        AiModelStore.initForTest(tmp.root)
    }

    private fun spec(
        id: String = "tiny-1",
        version: Int = 1,
        files: List<AiModelFile> = listOf(AiModelFile("model.gguf", 8, "", emptyList()))
    ) = AiModelSpec(
        id = id,
        kind = AiModelKind.TRANSLATION,
        name = "Tiny",
        summary = "测试模型",
        version = version,
        files = files,
        minRamGb = 4,
        recommendedRamGb = 6,
        licenseName = "MIT",
        licenseUrl = "",
        promptVersion = 1
    )

    private fun writeModelFiles(id: String, vararg files: Pair<String, Int>) {
        val dir = AiModelStore.modelDir(id)!!
        dir.mkdirs()
        files.forEach { (name, size) -> File(dir, name).writeBytes(ByteArray(size) { 1 }) }
    }

    // ─────────────────────────── 目录布局 ───────────────────────────

    @Test
    fun `目录与文件路径按模型 id 隔离`() {
        assertEquals(File(tmp.root, "qwen3.5-0.8b-q4"), AiModelStore.modelDir("qwen3.5-0.8b-q4"))
        assertEquals(File(tmp.root, "qwen3.5-0.8b-q4/model.gguf"), AiModelStore.ggufFile("qwen3.5-0.8b-q4"))
        assertEquals(File(tmp.root, "sensevoice-small-int8/tokens.txt"), AiModelStore.fileOf("sensevoice-small-int8", "tokens.txt"))
    }

    @Test
    fun `模型 id 中的路径分隔符与空白被清洗 不会逃出模型根目录`() {
        val dir = AiModelStore.modelDir(" ../evil/id ")!!
        assertEquals(tmp.root, dir.parentFile)
        // 路径分隔符被剔除，点号保留（`..evilid` 仍是根目录下的普通子目录名）
        assertEquals("..evilid", dir.name)
        assertEquals(File(tmp.root, "ab"), AiModelStore.modelDir("a/b"))
    }

    @Test
    fun `清洗后的空目录和点目录不能用于模型删除`() {
        val marker = File(tmp.root, "keep").apply { writeText("ok") }
        for (id in listOf("", " / ", ".", "..", "/../")) {
            assertEquals(null, AiModelStore.modelDir(id))
            AiModelStore.delete(id)
            assertTrue(marker.isFile)
        }
    }

    @Test
    fun `校验失败切换镜像且只接收正确的续传范围`() = kotlinx.coroutines.runBlocking {
        val part = File(tmp.root, "model.part").apply { writeText("ab") }
        val expected = File(tmp.root, "expected").apply { writeText("abcdef") }
        java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val ranges = mutableListOf<String?>()
            val responder = java.util.concurrent.FutureTask {
                for (i in 0..2) server.accept().use { socket ->
                    val headers = socket.getInputStream().bufferedReader().lineSequence()
                        .takeWhile { it.isNotEmpty() }.toList()
                    ranges += headers.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                        ?.substringAfter(':')?.trim()
                    val response = when (i) {
                        0 -> "206 Partial Content\r\nContent-Range: bytes 1-4/6\r\nContent-Length: 4\r\n\r\ncdef"
                        1 -> "200 OK\r\nContent-Length: 6\r\n\r\nxxxxxx"
                        else -> "200 OK\r\nContent-Length: 6\r\n\r\nabcdef"
                    }
                    socket.getOutputStream().write("HTTP/1.1 $response".toByteArray())
                }
            }
            Thread(responder).apply { isDaemon = true }.start()
            val urls = (0..2).map { "http://127.0.0.1:${server.localPort}/$it" }
            val spec = AiModelFile("model", 6L, AiModelStore.sha256(expected), urls)
            AiModelDownloader.downloadOne(spec, part, {}, {})
            responder.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(listOf("bytes=2-", "bytes=2-", null), ranges)
            assertEquals("abcdef", part.readText())
        }
    }

    // ─────────────────────────── 安装判定 ───────────────────────────

    @Test
    fun `扫描期间完成安装时下次查询会重建快照`() {
        val model = spec(id = "imported-during-scan")
        val root = object : File(tmp.root.path) {
            var installOnList = true

            override fun listFiles(): Array<File>? {
                val beforeInstall = super.listFiles()
                if (installOnList) {
                    installOnList = false
                    writeModelFiles(model.id, "model.gguf" to 8)
                    AiModelStore.markInstalled(model, imported = true)
                }
                return beforeInstall
            }
        }
        AiModelStore.initForTest(root)
        AiModelStore.installedSpecsCached()
        assertTrue(AiModelStore.isInstalledIdCached(model.id))
    }

    @Test
    fun `缓存随安装删除刷新且拒绝不完整的本地模型`() {
        val model = spec(id = "imported-example")
        assertFalse(AiModelStore.isInstalledIdCached(model.id))
        writeModelFiles(model.id, "model.gguf" to 8)
        AiModelStore.markInstalled(model, imported = true)
        assertEquals(model.id, AiModelStore.installedSpecsCached().single().id)
        assertTrue(AiModelStore.isInstalledIdCached(model.id))
        AiModelStore.delete(model.id)
        assertTrue(AiModelStore.installedSpecsCached().isEmpty())

        writeModelFiles(model.id, "model.gguf" to 2)
        AiModelStore.markInstalled(model, imported = true)
        assertFalse(AiModelStore.isInstalledId(model.id))
        assertFalse(AiModelStore.isInstalledIdCached(model.id))
        assertTrue(AiModelStore.installedSpecsCached().isEmpty())
    }

    @Test
    fun `文件未到位时视作未安装`() {
        val s = spec()
        assertFalse(AiModelStore.isInstalled(s))
        assertFalse(AiModelStore.isInstalledId(s.id))
        assertTrue(AiModelStore.installedSpecs().isEmpty())
    }

    @Test
    fun `文件齐全且版本一致才算安装完成`() {
        val s = spec()
        writeModelFiles(s.id, "model.gguf" to 8)
        AiModelStore.markInstalled(s)
        assertTrue(AiModelStore.isInstalled(s))
        assertTrue(File(tmp.root, "${s.id}/installed.json").isFile)
        // 不在内置目录里的 id 不走 isInstalledId（只认目录模型与 imported- 前缀）
        assertFalse(AiModelStore.isInstalledId(s.id))
    }

    @Test
    fun `清单版本升级后旧安装视为未安装`() {
        writeModelFiles("tiny-1", "model.gguf" to 8)
        AiModelStore.markInstalled(spec(version = 1))
        assertTrue(AiModelStore.isInstalled(spec(version = 1)))
        assertFalse(AiModelStore.isInstalled(spec(version = 2)))
    }

    @Test
    fun `文件大小不符或缺文件视为未安装`() {
        val s = spec(files = listOf(AiModelFile("model.gguf", 8, "", emptyList()), AiModelFile("tokens.txt", 4, "", emptyList())))
        writeModelFiles(s.id, "model.gguf" to 8, "tokens.txt" to 4)
        AiModelStore.markInstalled(s)
        assertTrue(AiModelStore.isInstalled(s))

        // 缺一个文件
        File(tmp.root, "${s.id}/tokens.txt").delete()
        assertFalse(AiModelStore.isInstalled(s))

        // 大小被改动
        writeModelFiles(s.id, "model.gguf" to 9, "tokens.txt" to 4)
        assertFalse(AiModelStore.isInstalled(s))
    }

    @Test
    fun `installedSpecs 按类别筛选 未安装的目录模型不会出现`() {
        // 目录模型体积太大不实际写入文件：只验证未安装时为空
        assertTrue(AiModelStore.installedSpecs().isEmpty())
        assertTrue(AiModelStore.installedSpecs(AiModelKind.TRANSLATION).isEmpty())
        assertTrue(AiModelStore.installedSpecs(AiModelKind.ASR).isEmpty())

        // 导入的翻译模型只出现在翻译类别里
        val dir = File(tmp.root, "imported-12345678")
        dir.mkdirs()
        File(dir, "model.gguf").writeBytes(ByteArray(16))
        AiModelStore.markInstalled(
            spec(id = "imported-12345678").copy(
                imported = true,
                files = listOf(AiModelFile("model.gguf", 16, "", emptyList()))
            ),
            imported = true
        )
        assertEquals(listOf("imported-12345678"), AiModelStore.installedSpecs(AiModelKind.TRANSLATION).map { it.id })
        assertTrue(AiModelStore.installedSpecs(AiModelKind.ASR).isEmpty())
        assertEquals(listOf("imported-12345678"), AiModelStore.installedSpecs().map { it.id })
    }

    @Test
    fun `删除模型会清空目录并扣减占用`() {
        val s = spec()
        writeModelFiles(s.id, "model.gguf" to 8)
        AiModelStore.markInstalled(s)
        val before = AiModelStore.totalBytes()
        assertTrue(before > 0)

        AiModelStore.delete(s.id)
        assertFalse(AiModelStore.isInstalled(s))
        assertFalse(File(tmp.root, s.id).exists())
        assertEquals(0L, AiModelStore.totalBytes())
    }

    @Test
    fun `totalBytes 统计全部模型目录的文件`() {
        writeModelFiles("a", "model.gguf" to 10)
        writeModelFiles("b", "model.gguf" to 20, "tokens.txt" to 5)
        assertEquals(35L, AiModelStore.totalBytes())
    }

    @Test
    fun `安装与删除都会推进 revision`() {
        val s = spec()
        writeModelFiles(s.id, "model.gguf" to 8)
        val r0 = AiModelStore.revision.value
        AiModelStore.markInstalled(s)
        val r1 = AiModelStore.revision.value
        assertTrue(r1 > r0)
        AiModelStore.delete(s.id)
        assertTrue(AiModelStore.revision.value > r1)
    }

    // ─────────────────────────── 校验 ───────────────────────────

    @Test
    fun `verifyFile 同时校验大小与 sha256`() {
        val f = File(tmp.root, "v.bin")
        f.writeBytes(byteArrayOf(1, 2, 3, 4))
        val sha = AiModelStore.sha256(f)
        assertEquals(64, sha.length)
        assertTrue(AiModelStore.verifyFile(f, 4, sha))
        assertTrue(AiModelStore.verifyFile(f, 4, sha.uppercase()))
        assertTrue(AiModelStore.verifyFile(f, 4, ""))      // 缺 sha 时只校验大小
        assertFalse(AiModelStore.verifyFile(f, 5, sha))    // 大小不符
        assertFalse(AiModelStore.verifyFile(f, 4, "0".repeat(64)))
        assertFalse(AiModelStore.verifyFile(File(tmp.root, "不存在"), 4, sha))
    }

    @Test
    fun `sha256 与已知向量一致`() {
        val f = File(tmp.root, "abc.txt")
        f.writeText("abc", Charsets.UTF_8)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", AiModelStore.sha256(f))
    }

    // ─────────────────────────── 本地导入清单 ───────────────────────────

    @Test
    fun `本地导入的模型可被识别 且不混入目录的 isInstalled`() {
        val importedDir = File(tmp.root, "imported-deadbeef")
        importedDir.mkdirs()
        File(importedDir, "model.gguf").writeBytes(ByteArray(16) { 2 })
        val importedSpec = spec(id = "imported-deadbeef").copy(
            name = "本地导入 · 0MB",
            imported = true,
            licenseName = "用户本地导入（来源与许可由用户确认）",
            licenseUrl = "",
            files = listOf(AiModelFile("model.gguf", 16, "ab".repeat(32), emptyList()))
        )
        AiModelStore.markInstalled(importedSpec, imported = true)

        assertTrue(AiModelStore.isInstalledId("imported-deadbeef"))
        assertFalse(AiModelStore.isInstalled(importedSpec)) // 目录校验不认 imported
        val scanned = AiModelStore.importedSpecs()
        assertEquals(1, scanned.size)
        val s = scanned.single()
        assertEquals("imported-deadbeef", s.id)
        assertTrue(s.imported)
        assertEquals(16L, s.totalBytes)
        assertEquals("ab".repeat(32), s.files.single().sha256)
        assertEquals(listOf("imported-deadbeef"), AiModelStore.installedSpecs(AiModelKind.TRANSLATION).map { it.id })
        assertTrue(AiModelStore.installedSpecs(AiModelKind.ASR).none { it.imported })
    }

    @Test
    fun `没有 installed 清单的 imported 目录不会被扫描`() {
        val dir = File(tmp.root, "imported-cafebabe")
        dir.mkdirs()
        File(dir, "model.gguf").writeBytes(ByteArray(16))
        assertTrue(AiModelStore.importedSpecs().isEmpty())
        assertFalse(AiModelStore.isInstalledId("imported-cafebabe"))
    }

    @Test
    fun `isInstalledId 排除未知名与空 id`() {
        assertFalse(AiModelStore.isInstalledId(""))
        assertFalse(AiModelStore.isInstalledId("   "))
        assertFalse(AiModelStore.isInstalledId("unknown-model"))
        assertNull(AiModelCatalog.byId("imported-deadbeef"))
        assertNotNull(AiModelCatalog.byId("qwen3.5-0.8b-q4"))
    }
}
