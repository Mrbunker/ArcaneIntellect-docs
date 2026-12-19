package com.arcaneintellect.app.data.ai

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 字幕逐行译文缓存（设计稿 §6.6）。
 *
 * 已有字幕文件（LRC / VTT / SRT / ASS / 内嵌）与 ASR 生成的字幕共用这一套缓存：
 * `filesDir/ai/cache/lyrics/<hostKey>/<workKey>__<trackHash>.json`
 * 条目为 `entries[行索引] = { src, dst }`，读取时校验 `src == 当前行原文`，
 * 字幕文件被替换后不会错位显示旧译文。
 *
 * 不改写字幕文件与 `LyricsStore`；文件自带 `translation` 的行由界面优先展示，不进这里。
 */
object AiLyricsTextStore {

    private const val SCHEMA = 1
    private const val MODULE_DIR = "ai/cache/lyrics"

    private class Doc(
        var modelId: String = "",
        var promptVersion: Int = 0,
        var targetLang: String = AiPrefs.TARGET_LANG,
        var srcVersion: String = "",
        val entries: MutableMap<Int, AiTextStore.Entry> = HashMap()
    ) {
        fun matches(modelId: String, promptVersion: Int, targetLang: String): Boolean =
            this.modelId == modelId && this.promptVersion == promptVersion && this.targetLang == targetLang
    }

    private var rootDir: File? = null
    private val docs = HashMap<String, Doc>()
    private val loadedKeys = HashSet<String>()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun init(context: Context) {
        if (rootDir != null) return
        setRoot(File(context.applicationContext.filesDir, MODULE_DIR))
    }

    internal fun initForTest(dir: File?) {
        setRoot(dir)
        docs.clear()
        loadedKeys.clear()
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

    /** `track.path` 的短哈希（取 SHA-256 前 8 字节，与 LyricsStore 命名法一致） */
    internal fun trackHash(trackPath: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(trackPath.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) sb.append("%02x".format(digest[i]))
        return sb.toString()
    }

    private fun fileFor(hostKey: String, workKey: String, trackHash: String): File? =
        rootDir?.let { File(File(it, hostKey), "${workKey}__$trackHash.json") }

    private fun memoryKey(hostKey: String, workKey: String, trackHash: String) =
        "$hostKey|$workKey|$trackHash"

    // ─────────────────────────── 查询 ───────────────────────────

    /**
     * 取某行的 AI 译文；条目 `src` 与当前行原文不一致（或记录失效）时返回 null。
     * 界面在组合中高频调用：内存命中 O(1)，首次访问时读一次小文件。
     */
    fun get(
        sourceId: String?,
        workId: Int,
        trackPath: String,
        index: Int,
        original: String,
        modelId: String = AiModelSelection.translationModelId(),
        promptVersion: Int = AiPrompt.PROMPT_VERSION,
        targetLang: String = AiPrefs.TARGET_LANG,
        hostKey: String = currentHostKey()
    ): String? {
        if (modelId.isBlank() || trackPath.isBlank() || original.isBlank()) return null
        val hash = trackHash(trackPath)
        for (wk in workKeys(sourceId, workId)) {
            val doc = doc(hostKey, wk, hash) ?: continue
            if (!doc.matches(modelId, promptVersion, targetLang)) continue
            val entry = doc.entries[index] ?: continue
            if (entry.src == original && entry.dst.isNotBlank()) return entry.dst
        }
        return null
    }

    /** 该曲目已有多少条有效 AI 译文（字幕页「正在翻译 x/y」用，可不用） */
    fun countFor(sourceId: String?, workId: Int, trackPath: String): Int {
        if (trackPath.isBlank()) return 0
        val hash = trackHash(trackPath)
        val hostKey = currentHostKey()
        for (wk in workKeys(sourceId, workId)) {
            val doc = doc(hostKey, wk, hash) ?: continue
            return doc.entries.size
        }
        return 0
    }

    // ─────────────────────────── 写入 ───────────────────────────

    /**
     * 写入一批行译文：`entries = 行索引 → (原文, 译文)`。
     * 记录级配置（模型 / 提示词版本 / 目标语言）变化时整份重置后写入。
     */
    fun put(
        sourceId: String?,
        workId: Int,
        trackPath: String,
        entries: Map<Int, Pair<String, String>>,
        modelId: String = AiModelSelection.translationModelId(),
        promptVersion: Int = AiPrompt.PROMPT_VERSION,
        targetLang: String = AiPrefs.TARGET_LANG,
        srcVersion: String = ""
    ) {
        if (modelId.isBlank() || trackPath.isBlank() || entries.isEmpty()) return
        val hostKey = currentHostKey()
        val hash = trackHash(trackPath)
        val workKey = workKeys(sourceId, workId).firstOrNull() ?: return
        val doc = docForWrite(hostKey, workKey, hash, modelId, promptVersion, targetLang)
        var changed = false
        for ((index, pair) in entries) {
            val (src, dst) = pair
            if (src.isBlank() || dst.isBlank()) continue
            val old = doc.entries[index]
            if (old != null && old.src == src && old.dst == dst) continue
            doc.entries[index] = AiTextStore.Entry(src, dst)
            changed = true
        }
        if (srcVersion.isNotBlank()) doc.srcVersion = srcVersion
        if (!changed) return
        persist(hostKey, workKey, hash, doc)
        _revision.value = _revision.value + 1
    }

    private fun docForWrite(
        hostKey: String,
        workKey: String,
        hash: String,
        modelId: String,
        promptVersion: Int,
        targetLang: String
    ): Doc {
        val existing = doc(hostKey, workKey, hash)
        val doc = if (existing != null && existing.matches(modelId, promptVersion, targetLang)) {
            existing
        } else {
            Doc(modelId = modelId, promptVersion = promptVersion, targetLang = targetLang)
        }
        val mk = memoryKey(hostKey, workKey, hash)
        synchronized(docs) { docs[mk] = doc }
        return doc
    }

    // ─────────────────────────── 读写盘 ───────────────────────────

    private fun doc(hostKey: String, workKey: String, hash: String): Doc? {
        val mk = memoryKey(hostKey, workKey, hash)
        synchronized(docs) {
            docs[mk]?.let { return it }
            if (mk in loadedKeys) return null
            loadedKeys += mk
        }
        val loaded = loadFile(hostKey, workKey, hash) ?: return null
        synchronized(docs) {
            docs[mk] = loaded
            return loaded
        }
    }

    private fun loadFile(hostKey: String, workKey: String, hash: String): Doc? {
        val file = fileFor(hostKey, workKey, hash) ?: return null
        if (!file.isFile) return null
        return runCatching {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            if (o.optInt("v", 0) != SCHEMA) return@runCatching null
            val doc = Doc(
                modelId = o.optString("modelId"),
                promptVersion = o.optInt("promptVersion", 0),
                targetLang = o.optString("targetLang", AiPrefs.TARGET_LANG),
                srcVersion = o.optString("srcVersion")
            )
            val entries = o.optJSONObject("entries") ?: return@runCatching doc
            val it = entries.keys()
            while (it.hasNext()) {
                val key = it.next()
                val idx = key.toIntOrNull() ?: continue
                val e = entries.optJSONObject(key) ?: continue
                val src = e.optString("src")
                val dst = e.optString("dst")
                if (src.isNotBlank() && dst.isNotBlank()) doc.entries[idx] = AiTextStore.Entry(src, dst)
            }
            doc
        }.getOrNull()
    }

    private fun persist(hostKey: String, workKey: String, hash: String, doc: Doc) {
        val root = rootDir ?: return
        val hostDir = File(root, hostKey)
        runCatching {
            hostDir.mkdirs()
            val json = JSONObject().apply {
                put("v", SCHEMA)
                put("modelId", doc.modelId)
                put("promptVersion", doc.promptVersion)
                put("targetLang", doc.targetLang)
                put("srcVersion", doc.srcVersion)
                put(
                    "entries",
                    JSONObject().apply {
                        doc.entries.forEach { (idx, e) ->
                            put(idx.toString(), JSONObject().apply { put("src", e.src); put("dst", e.dst) })
                        }
                    }
                )
            }.toString()
            val file = File(hostDir, "${workKey}__$hash.json")
            val tmp = File(hostDir, "${workKey}__$hash.json.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
            file.setLastModified(System.currentTimeMillis())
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
        synchronized(docs) {
            docs.clear()
            loadedKeys.clear()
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
