package com.arcaneintellect.app.data.ai

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * AI 生成的字幕（ASR 原始行 + 时间戳，设计稿 §7.4）。
 *
 * 位置：`filesDir/ai/lyrics/<workKey>__<trackHash>.json`（不含 hostKey，与 LyricsStore 一致）。
 * 这里只存识别出的原文行与时间；译文存在 [AiLyricsTextStore]，两者共用同一套键与显示逻辑。
 *
 * 作为 `LyricsLoader` 的兜底：文件字幕（同名字幕文件/内嵌）→ `LyricsStore` → 本存储 → None。
 * 写入后调用 `LyricsLoader.forgetTrack` 让内存缓存失效。
 */
object AiLyricsStore {

    private const val SCHEMA = 1
    private const val MODULE_DIR = "ai/lyrics"

    private var rootDir: File? = null

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun init(context: Context) {
        if (rootDir != null) return
        setRoot(File(context.applicationContext.filesDir, MODULE_DIR))
    }

    internal fun initForTest(dir: File?) {
        setRoot(dir)
        _revision.value = 0
    }

    private fun setRoot(dir: File?) {
        rootDir = dir
        runCatching { dir?.mkdirs() }
    }

    private fun sanitize(value: String): String =
        value.trim().filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40)

    private fun workKeys(sourceId: String?, workId: Int): List<String> {
        val keys = ArrayList<String>(2)
        sanitize(sourceId.orEmpty()).takeIf { it.isNotEmpty() }?.let { keys += it }
        if (workId > 0) keys += "w$workId"
        return keys
    }

    private fun candidates(sourceId: String?, workId: Int, trackPath: String): List<File> {
        val root = rootDir ?: return emptyList()
        if (trackPath.isBlank()) return emptyList()
        val hash = AiLyricsTextStore.trackHash(trackPath)
        return workKeys(sourceId, workId).map { File(root, "${it}__$hash.json") }
    }

    /** 同步读取（小文件；在 IO 线程调用，或像 LyricsStore 一样由 Loader 包在 IO 里） */
    fun load(sourceId: String?, workId: Int, trackPath: String): List<AiLyricLine>? {
        val file = candidates(sourceId, workId, trackPath).firstOrNull { it.isFile } ?: return null
        return runCatching {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            if (o.optInt("v", 0) != SCHEMA) return@runCatching null
            val arr = o.optJSONArray("lines") ?: return@runCatching null
            val lines = ArrayList<AiLyricLine>(arr.length())
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val original = e.optString("original")
                if (original.isBlank()) continue
                lines += AiLyricLine(startMs = e.optLong("startMs", 0L), original = original)
            }
            lines.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    fun hasLyrics(sourceId: String?, workId: Int, trackPath: String): Boolean =
        candidates(sourceId, workId, trackPath).any { it.isFile }

    fun save(
        sourceId: String?,
        workId: Int,
        trackPath: String,
        modelId: String,
        lines: List<AiLyricLine>
    ) {
        if (lines.isEmpty()) return
        val targets = candidates(sourceId, workId, trackPath)
        val file = targets.firstOrNull() ?: return
        runCatching {
            val json = JSONObject().apply {
                put("v", SCHEMA)
                put("modelId", modelId)
                put("createdAt", System.currentTimeMillis())
                put("workId", workId)
                sourceId?.let { put("sourceId", it) }
                put("trackPath", trackPath)
                put(
                    "lines",
                    JSONArray().apply {
                        lines.forEach { line ->
                            put(
                                JSONObject().apply {
                                    put("startMs", line.startMs)
                                    put("original", line.original)
                                }
                            )
                        }
                    }
                )
            }.toString()
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
            targets.drop(1).forEach { stale -> runCatching { stale.delete() } }
        }
        _revision.value = _revision.value + 1
    }

    fun delete(sourceId: String?, workId: Int, trackPath: String) {
        candidates(sourceId, workId, trackPath).forEach { runCatching { it.delete() } }
        _revision.value = _revision.value + 1
    }

    fun sizeBytes(): Long {
        val root = rootDir ?: return 0L
        return runCatching {
            root.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        }.getOrDefault(0L)
    }

    fun clearAll() {
        val root = rootDir ?: return
        runCatching { root.listFiles()?.forEach { it.delete() } }
        _revision.value = _revision.value + 1
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append("%02x".format(b))
        return sb.toString()
    }
}
