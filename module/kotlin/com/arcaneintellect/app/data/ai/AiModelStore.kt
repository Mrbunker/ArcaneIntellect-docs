package com.arcaneintellect.app.data.ai

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * 模型目录布局与安装状态（设计稿 §4.2 / §4.3）。
 *
 * ```
 * filesDir/ai/models/<modelId>/
 *   model.gguf | model.int8.onnx | tokens.txt
 *   installed.json      # { id, version, installedAt, files:[{name,size,sha256}] }
 *   *.part              # 下载中的临时文件（续传用）
 * ```
 *
 * 安装完成的唯一判据是 `installed.json` 存在、版本与目录清单一致、且清单里的每个文件都在。
 * 模型目录属于用户主动下载的数据：不随系统清缓存删除，也不在 `CacheManager` 清单里。
 */
object AiModelStore {

    const val DIR = "ai/models"
    private const val INSTALLED_JSON = "installed.json"
    private const val IMPORTED_PREFIX = "imported-"

    /** 本地导入 GGUF 的体积上限（4GB） */
    private const val MAX_IMPORT_BYTES = 4L * 1024 * 1024 * 1024

    private var rootDir: File? = null

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /**
     * 安装状态的内存快照。
     *
     * [isInstalled] / [installedSpecs] 每次都要读 installed.json 并对每个模型文件做
     * `isFile` + `length()`。而标题/文件名的显示 helper 会在**组合期间（主线程）**
     * 反复调用 [AiModelSelection.translationModelId]，文件树有几十上百个节点时，
     * 等于在主线程做几十上百次同步磁盘 IO —— 这正是打开作品页慢的主因。
     *
     * 这里按 [revision] 做失效：安装/删除模型会 [bumpRevision]，快照随之重建；
     * 稳定状态下所有查询都命中纯内存表。
     */
    private var installedSnapshotRevision = -1L
    private var installedSnapshot: Map<String, Boolean> = emptyMap()
    private var installedSpecsSnapshot: List<AiModelSpec> = emptyList()

    fun init(context: Context) {
        if (rootDir != null) return
        setRoot(File(context.applicationContext.filesDir, DIR))
    }

    internal fun initForTest(dir: File?) {
        setRoot(dir)
        _revision.value = 0
        installedSnapshotRevision = -1L
        installedSnapshot = emptyMap()
        installedSpecsSnapshot = emptyList()
    }

    private fun setRoot(dir: File?) {
        rootDir = dir
        runCatching { dir?.mkdirs() }
    }

    private fun root(): File? = rootDir

    fun modelDir(id: String): File? = root()?.let { root ->
        sanitizeId(id).takeIf { it.isNotEmpty() && it != "." && it != ".." }?.let { File(root, it) }
    }

    /** 翻译模型权重文件（固定 `model.gguf`） */
    fun ggufFile(id: String): File? = modelDir(id)?.let { File(it, "model.gguf") }

    fun fileOf(id: String, fileName: String): File? = modelDir(id)?.let { File(it, fileName) }

    private fun sanitizeId(id: String): String =
        id.trim().filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }.take(64)

    // ─────────────────────────── 安装状态 ───────────────────────────

    private fun readInstalled(id: String): JSONObject? {
        val file = modelDir(id)?.let { File(it, INSTALLED_JSON) } ?: return null
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun filesPresent(id: String, json: JSONObject): Boolean {
        val dir = modelDir(id) ?: return false
        val arr = json.optJSONArray("files") ?: return false
        if (arr.length() == 0) return false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: return false
            val name = o.optString("name")
            if (name.isBlank()) return false
            val f = File(dir, name)
            if (!f.isFile) return false
            val size = o.optLong("size", -1L)
            if (size >= 0 && f.length() != size) return false
        }
        return true
    }

    /** 目录模型是否已安装（版本一致且文件齐全） */
    fun isInstalled(spec: AiModelSpec): Boolean {
        val json = readInstalled(spec.id) ?: return false
        if (json.optBoolean("imported", false)) return false
        if (json.optInt("version", -1) != spec.version) return false
        return filesPresent(spec.id, json)
    }

    /** 任意模型 id 是否可用（目录模型或本地导入） */
    fun isInstalledId(id: String): Boolean {
        if (id.isBlank()) return false
        if (id.startsWith(IMPORTED_PREFIX)) {
            val json = readInstalled(id) ?: return false
            if (!json.optBoolean("imported", false)) return false
            return filesPresent(id, json)
        }
        val spec = AiModelCatalog.byId(id) ?: return false
        return isInstalled(spec)
    }

    fun installedSpecs(kind: AiModelKind? = null): List<AiModelSpec> {
        val catalog = AiModelCatalog.specs.filter { spec ->
            (kind == null || spec.kind == kind) && isInstalled(spec)
        }
        val imported = if (kind == null || kind == AiModelKind.TRANSLATION) importedSpecs() else emptyList()
        return catalog + imported
    }

    /**
     * 重建内存快照（仅当 [revision] 变化时）。安装 / 删除模型会 [bumpRevision]，
     * 因此这里的磁盘 IO 只在这些低频操作后的首次查询发生。
     */
    private fun ensureInstalledSnapshot() {
        if (installedSnapshotRevision == _revision.value) return
        val all = installedSpecs()
        installedSpecsSnapshot = all
        installedSnapshot = all.associateBy({ it.id }) { true }
        installedSnapshotRevision = _revision.value
    }

    /** 纯内存的安装状态查询（供组合期的高频调用使用） */
    fun isInstalledCached(spec: AiModelSpec): Boolean {
        ensureInstalledSnapshot()
        return installedSnapshot[spec.id] == true
    }

    /** 纯内存的任意 id 安装状态查询（目录模型与本地导入都算） */
    fun isInstalledIdCached(id: String): Boolean {
        if (id.isBlank()) return false
        ensureInstalledSnapshot()
        return installedSnapshot[id] == true
    }

    /** 纯内存的已安装模型查询（供组合期的高频调用使用） */
    fun installedSpecsCached(kind: AiModelKind? = null): List<AiModelSpec> {
        ensureInstalledSnapshot()
        return if (kind == null) {
            installedSpecsSnapshot
        } else {
            installedSpecsSnapshot.filter { it.kind == kind }
        }
    }

    /** 写入 installed.json 作为安装完成标志（先写 .tmp 再 rename） */
    fun markInstalled(spec: AiModelSpec, imported: Boolean = false) {
        val dir = modelDir(spec.id) ?: error("模型目录无效")
        dir.mkdirs()
        val json = JSONObject().apply {
            put("id", spec.id)
            put("version", spec.version)
            put("installedAt", System.currentTimeMillis())
            if (imported) {
                put("imported", true)
                put("name", spec.name)
                put("licenseName", spec.licenseName)
            }
            put(
                "files",
                JSONArray().apply {
                    spec.files.forEach { f ->
                        put(
                            JSONObject().apply {
                                put("name", f.name)
                                put("size", f.sizeBytes)
                                put("sha256", f.sha256)
                            }
                        )
                    }
                }
            )
        }.toString()
        val tmp = File(dir, "$INSTALLED_JSON.tmp")
        tmp.writeText(json, Charsets.UTF_8)
        val target = File(dir, INSTALLED_JSON)
        check(tmp.renameTo(target)) { "无法保存模型安装清单" }
        bumpRevision()
    }

    /** 删除整个模型目录（已生成的译文与 AI 字幕保留） */
    fun delete(id: String) {
        val dir = modelDir(id) ?: return
        runCatching { dir.deleteRecursively() }
        bumpRevision()
    }

    /** 全部模型占用（字节） */
    fun totalBytes(): Long {
        val dir = root() ?: return 0L
        return runCatching {
            dir.listFiles()?.filter { it.isDirectory }?.sumOf { d ->
                d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            } ?: 0L
        }.getOrDefault(0L)
    }

    private fun bumpRevision() {
        _revision.update { it + 1 }
    }

    // ─────────────────────────── 校验 ───────────────────────────

    fun sha256(file: File): String = FileInputStream(file).use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            digest.update(buf, 0, n)
        }
        hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02x".format(b))
        return sb.toString()
    }

    /** 校验文件大小与 SHA-256（任一不符即失败） */
    fun verifyFile(file: File, expectedSize: Long, expectedSha: String): Boolean {
        if (!file.isFile) return false
        if (expectedSize > 0 && file.length() != expectedSize) return false
        if (expectedSha.isBlank()) return true
        return runCatching { sha256(file).equals(expectedSha, ignoreCase = true) }.getOrDefault(false)
    }

    // ─────────────────────────── 本地导入 GGUF ───────────────────────────

    /**
     * 从系统文件选择器选中的 GGUF 导入为翻译模型。
     *
     * 校验：读取前 4 字节为 `GGUF` 魔数、体积 ≤ 4GB；流式复制到
     * `models/imported-<sha 前 8 位>/model.gguf` 并同步计算 SHA-256，写 installed.json。
     * 不保证来源可信，也不能自动更新；译文缓存按 modelId 天然隔离。
     */
    suspend fun importGguf(context: Context, uri: Uri): Result<AiModelSpec> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.applicationContext.contentResolver
            val header = ByteArray(4)
            resolver.openInputStream(uri)?.use { input ->
                var read = 0
                while (read < 4) {
                    val n = input.read(header, read, 4 - read)
                    if (n <= 0) break
                    read += n
                }
            } ?: error("无法读取所选文件")
            if (!(header[0] == 'G'.code.toByte() && header[1] == 'G'.code.toByte() &&
                    header[2] == 'U'.code.toByte() && header[3] == 'F'.code.toByte())
            ) {
                error("不是有效的 GGUF 模型文件")
            }

            val tmpFile = File(root() ?: error("模型目录尚未初始化"), "import-${UUID.randomUUID()}.tmp")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmpFile).use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_IMPORT_BYTES) error("模型文件超过 4GB 上限")
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                } ?: error("无法读取所选文件")
                if (total < 1024 * 1024) {
                    tmpFile.delete()
                    error("模型文件过小，无法使用")
                }
                val sha = hex(digest.digest())
                val id = "$IMPORTED_PREFIX${sha.take(8)}"
                val dir = modelDir(id) ?: error("模型目录尚未初始化")
                dir.mkdirs()
                val target = File(dir, "model.gguf")
                check(tmpFile.renameTo(target)) { "无法安装导入的模型" }
                val spec = AiModelSpec(
                    id = id,
                    kind = AiModelKind.TRANSLATION,
                    name = "本地导入 · ${target.length() / 1024 / 1024}MB",
                    summary = "从设备导入的 GGUF 模型（来源与许可由用户自行确认，不能自动更新）",
                    version = 1,
                    files = listOf(
                        AiModelFile(
                            name = "model.gguf",
                            sizeBytes = target.length(),
                            sha256 = sha,
                            urls = emptyList()
                        )
                    ),
                    minRamGb = 4,
                    recommendedRamGb = 8,
                    licenseName = "用户本地导入（来源与许可由用户确认）",
                    licenseUrl = "",
                    promptVersion = 1,
                    imported = true
                )
                markInstalled(spec, imported = true)
                spec
            } finally {
                tmpFile.delete()
            }
        }
    }

    /** 扫描已导入的本地模型 */
    fun importedSpecs(): List<AiModelSpec> {
        val dir = root() ?: return emptyList()
        val dirs = runCatching {
            dir.listFiles()?.filter { it.isDirectory && it.name.startsWith(IMPORTED_PREFIX) }.orEmpty()
        }.getOrDefault(emptyList())
        return dirs.mapNotNull { d ->
            val json = readInstalled(d.name) ?: return@mapNotNull null
            if (!json.optBoolean("imported", false)) return@mapNotNull null
            val f = File(d, "model.gguf")
            if (!f.isFile) return@mapNotNull null
            val filesArr = json.optJSONArray("files")
            val sha = (0 until (filesArr?.length() ?: 0))
                .mapNotNull { filesArr?.optJSONObject(it) }
                .firstOrNull { it.optString("name") == "model.gguf" }
                ?.optString("sha256")
                .orEmpty()
            AiModelSpec(
                id = d.name,
                kind = AiModelKind.TRANSLATION,
                name = json.optString("name").ifBlank { "本地导入 · ${f.length() / 1024 / 1024}MB" },
                summary = "从设备导入的 GGUF 模型（来源与许可由用户自行确认，不能自动更新）",
                version = json.optInt("version", 1),
                files = listOf(
                    AiModelFile(
                        name = "model.gguf",
                        sizeBytes = f.length(),
                        sha256 = sha,
                        urls = emptyList()
                    )
                ),
                minRamGb = 4,
                recommendedRamGb = 8,
                licenseName = "用户本地导入（来源与许可由用户确认）",
                licenseUrl = "",
                promptVersion = 1,
                imported = true
            )
        }
    }
}
