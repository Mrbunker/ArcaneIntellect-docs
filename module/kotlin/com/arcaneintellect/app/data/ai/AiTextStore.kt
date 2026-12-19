package com.arcaneintellect.app.data.ai

import android.content.Context
import com.arcaneintellect.app.data.model.Work
import com.arcaneintellect.app.ui.component.stripEditionPrefix
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 标题 / 文件名译文缓存（设计稿 §6.3）。
 *
 * 目录：`filesDir/ai/cache/text/<hostKey>/<workKey>.json`，每个作品一份：
 * 标题译文 `title{src,dst}` + 文件名译文 `names[path]{src,dst}`。
 * 不改写 `WorkMetaStore` / `TrackTreeStore` / `Work.title` 等原始数据，只在显示层做映射。
 *
 * 失效规则：
 *  - 条目级：`src != 当前原文` → 该条视为未翻译；
 *  - 记录级：`modelId` / `promptVersion` / `targetLang` 与当前不一致 → 整份记录作废。
 */
object AiTextStore {

    private const val SCHEMA = 1
    private const val MAX_RECORDS_PER_HOST = 2000
    private const val MODULE_DIR = "ai/cache/text"

    data class Entry(val src: String, val dst: String)

    private class Record(
        var modelId: String = "",
        var promptVersion: Int = 0,
        var targetLang: String = AiPrefs.TARGET_LANG,
        var workId: Int = 0,
        var sourceId: String? = null,
        var title: Entry? = null,
        val names: MutableMap<String, Entry> = LinkedHashMap()
    ) {
        fun matches(modelId: String, promptVersion: Int, targetLang: String): Boolean =
            this.modelId == modelId && this.promptVersion == promptVersion && this.targetLang == targetLang
    }

    private var rootDir: File? = null
    private val records = HashMap<String, Record>()
    private val dirtyLoaded = HashSet<String>()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun init(context: Context) {
        if (rootDir != null) return
        setRoot(File(context.applicationContext.filesDir, MODULE_DIR))
    }

    internal fun initForTest(dir: File?) {
        setRoot(dir)
        records.clear()
        dirtyLoaded.clear()
        _revision.value = 0
    }

    private fun setRoot(dir: File?) {
        rootDir = dir
        runCatching { dir?.mkdirs() }
    }

    // ─────────────────────────── 键 ───────────────────────────

    internal fun hostKeyFor(host: String): String = sha256Hex(host.ifBlank { "default" }).take(16)

    private fun currentHostKey(): String {
        val host = runCatching { com.arcaneintellect.app.data.prefs.AppPrefs.host.value }.getOrDefault("")
        return hostKeyFor(host)
    }

    private fun sanitize(value: String): String =
        value.trim().filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40)

    private fun workKeys(sourceId: String?, workId: Int): List<String> {
        val keys = ArrayList<String>(2)
        sanitize(sourceId.orEmpty()).takeIf { it.isNotEmpty() }?.let { keys += it }
        if (workId > 0) keys += "w$workId"
        return keys
    }

    private fun fileFor(hostKey: String, workKey: String): File? =
        rootDir?.let { File(File(it, hostKey), "$workKey.json") }

    private fun memoryKey(hostKey: String, workKey: String) = "$hostKey|$workKey"

    // ─────────────────────────── 查询 ───────────────────────────

    /**
     * 取作品标题译文；无有效译文返回 null。
     * `src` 与当前标题（截去语言版本前缀后）不一致视为失效。
     */
    fun titleOf(
        work: Work,
        modelId: String = AiModelSelection.translationModelId(),
        promptVersion: Int = AiPrompt.PROMPT_VERSION,
        targetLang: String = AiPrefs.TARGET_LANG,
        hostKey: String = currentHostKey()
    ): String? {
        if (modelId.isBlank()) return null
        val src = stripEditionPrefix(work.title)
        for (wk in workKeys(work.sourceId, work.id)) {
            val rec = record(hostKey, wk) ?: continue
            if (!rec.matches(modelId, promptVersion, targetLang)) continue
            val entry = rec.title ?: continue
            if (entry.src == src && entry.dst.isNotBlank()) return entry.dst
        }
        return null
    }

    /**
     * 取文件名 / 文件夹名的译文主体（不含扩展名）；`src` 不一致或无效返回 null。
     * @param path 文件名用节点 `path`，文件夹用文件夹 `path`（作为 names 的 key）
     */
    fun nameOf(
        work: Work,
        path: String,
        name: String,
        modelId: String = AiModelSelection.translationModelId(),
        promptVersion: Int = AiPrompt.PROMPT_VERSION,
        targetLang: String = AiPrefs.TARGET_LANG,
        hostKey: String = currentHostKey()
    ): String? {
        if (modelId.isBlank()) return null
        val key = path.ifBlank { name }
        for (wk in workKeys(work.sourceId, work.id)) {
            val rec = record(hostKey, wk) ?: continue
            if (!rec.matches(modelId, promptVersion, targetLang)) continue
            val entry = rec.names[key] ?: continue
            if (entry.src == name && entry.dst.isNotBlank()) return entry.dst
        }
        return null
    }

    // ─────────────────────────── 写入 ───────────────────────────

    fun putTitle(
        work: Work,
        src: String,
        dst: String,
        modelId: String = AiModelSelection.translationModelId(),
        promptVersion: Int = AiPrompt.PROMPT_VERSION,
        targetLang: String = AiPrefs.TARGET_LANG
    ) {
        if (modelId.isBlank() || src.isBlank() || dst.isBlank()) return
        val hostKey = currentHostKey()
        val workKey = workKeys(work.sourceId, work.id).firstOrNull() ?: return
        val rec = recordForWrite(hostKey, workKey, work, modelId, promptVersion, targetLang)
        rec.title = Entry(src, dst)
        persist(hostKey, workKey, rec)
    }

    fun putName(
        work: Work,
        path: String,
        src: String,
        dst: String,
        modelId: String = AiModelSelection.translationModelId(),
        promptVersion: Int = AiPrompt.PROMPT_VERSION,
        targetLang: String = AiPrefs.TARGET_LANG
    ) {
        if (modelId.isBlank() || src.isBlank() || dst.isBlank()) return
        val key = path.ifBlank { src }
        val hostKey = currentHostKey()
        val workKey = workKeys(work.sourceId, work.id).firstOrNull() ?: return
        val rec = recordForWrite(hostKey, workKey, work, modelId, promptVersion, targetLang)
        rec.names[key] = Entry(src, dst)
        persist(hostKey, workKey, rec)
    }

    private fun recordForWrite(
        hostKey: String,
        workKey: String,
        work: Work,
        modelId: String,
        promptVersion: Int,
        targetLang: String
    ): Record {
        val existing = record(hostKey, workKey)
        val rec = if (existing != null && existing.matches(modelId, promptVersion, targetLang)) {
            existing
        } else {
            Record(
                modelId = modelId,
                promptVersion = promptVersion,
                targetLang = targetLang
            )
        }
        rec.workId = work.id
        rec.sourceId = work.sourceId
        val mk = memoryKey(hostKey, workKey)
        synchronized(records) { records[mk] = rec }
        return rec
    }

    // ─────────────────────────── 读写盘 ───────────────────────────

    private fun record(hostKey: String, workKey: String): Record? {
        val mk = memoryKey(hostKey, workKey)
        synchronized(records) {
            records[mk]?.let { return it }
            if (mk in dirtyLoaded) return null
            dirtyLoaded += mk
        }
        val loaded = loadFile(hostKey, workKey) ?: return null
        synchronized(records) {
            records[mk] = loaded
            return loaded
        }
    }

    private fun loadFile(hostKey: String, workKey: String): Record? {
        val file = fileFor(hostKey, workKey) ?: return null
        if (!file.isFile) return null
        return runCatching {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            if (o.optInt("v", 0) != SCHEMA) return@runCatching null
            val rec = Record(
                modelId = o.optString("modelId"),
                promptVersion = o.optInt("promptVersion", 0),
                targetLang = o.optString("targetLang", AiPrefs.TARGET_LANG),
                workId = o.optInt("workId", 0),
                sourceId = o.optString("sourceId").takeIf { it.isNotBlank() }
            )
            o.optJSONObject("title")?.let { t ->
                val src = t.optString("src")
                val dst = t.optString("dst")
                if (src.isNotBlank() && dst.isNotBlank()) rec.title = Entry(src, dst)
            }
            o.optJSONObject("names")?.let { names ->
                val it = names.keys()
                while (it.hasNext()) {
                    val key = it.next()
                    val e = names.optJSONObject(key) ?: continue
                    val src = e.optString("src")
                    val dst = e.optString("dst")
                    if (src.isNotBlank() && dst.isNotBlank()) rec.names[key] = Entry(src, dst)
                }
            }
            rec
        }.getOrNull()
    }

    private fun persist(hostKey: String, workKey: String, rec: Record) {
        val root = rootDir ?: return
        val hostDir = File(root, hostKey)
        runCatching {
            hostDir.mkdirs()
            val json = JSONObject().apply {
                put("v", SCHEMA)
                put("modelId", rec.modelId)
                put("promptVersion", rec.promptVersion)
                put("targetLang", rec.targetLang)
                put("workId", rec.workId)
                rec.sourceId?.let { put("sourceId", it) }
                rec.title?.let { t ->
                    put("title", JSONObject().apply { put("src", t.src); put("dst", t.dst) })
                }
                put(
                    "names",
                    JSONObject().apply {
                        rec.names.forEach { (k, v) ->
                            put(k, JSONObject().apply { put("src", v.src); put("dst", v.dst) })
                        }
                    }
                )
            }.toString()
            val file = File(hostDir, "$workKey.json")
            val tmp = File(hostDir, "$workKey.json.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
            file.setLastModified(System.currentTimeMillis())
        }
        // 清理同一作品另一套命名留下的旧文件
        workKeys(rec.sourceId, rec.workId).filter { it != workKey }.forEach { stale ->
            runCatching { File(hostDir, "$stale.json").delete() }
        }
        prune(hostDir)
        _revision.value = _revision.value + 1
    }

    private fun prune(hostDir: File) {
        runCatching {
            val files = hostDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return
            if (files.size <= MAX_RECORDS_PER_HOST) return
            val target = (MAX_RECORDS_PER_HOST * 8) / 10
            val toDelete = files.sortedBy { it.lastModified() }.take(files.size - target)
            val deletedKeys = toDelete.mapNotNull { it.name.removeSuffix(".json").takeIf { n -> n.isNotEmpty() } }
            toDelete.forEach { it.delete() }
            val hostKey = hostDir.name
            synchronized(records) {
                deletedKeys.forEach { records.remove(memoryKey(hostKey, it)) }
            }
        }
    }

    fun sizeBytes(): Long {
        val root = rootDir ?: return 0L
        return runCatching {
            root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    fun clearAll() {
        val root = rootDir ?: return
        runCatching { root.deleteRecursively(); root.mkdirs() }
        synchronized(records) {
            records.clear()
            dirtyLoaded.clear()
        }
        _revision.value = _revision.value + 1
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append("%02x".format(b))
        return sb.toString()
    }
}
