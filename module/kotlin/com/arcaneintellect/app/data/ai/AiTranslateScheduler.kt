package com.arcaneintellect.app.data.ai

import android.content.Context
import com.arcaneintellect.app.data.ai.engine.AiEngineClient
import com.arcaneintellect.app.data.lyrics.LyricLine
import com.arcaneintellect.app.data.model.Track
import com.arcaneintellect.app.data.model.Work
import com.arcaneintellect.app.ui.component.stripEditionPrefix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 翻译调度器（设计稿 §6.2 / §6.6 / §8.1）。
 *
 * - 单通道串行：一个后台 worker 协程按优先级取批；
 * - 批处理：同一模式的条目攒够窗口（[AiPrompt.BATCH_WINDOW_MS]）后合并成一次生成，
 *   短文本跨作品合并（最多 10 条 / 400 字符），字幕同一曲目内合并（保留上下文）；
 * - 去重：`待处理 + 在途 + 缓存命中 + 失败冷却（10 分钟）` 四重拦截，列表滚动不会重复入队；
 * - 回退链：保留批内成功行 → 失败行逐条重试 → 保留原文并记失败冷却。
 *
 * 所有入口都是「即发即忘」的：界面只负责调用请求方法，结果通过 Store 的 revision 回流。
 */
object AiTranslateScheduler {

    enum class Priority(val order: Int) {
        INTERACTIVE(0),
        USER(1),
        BACKGROUND(2)
    }

    private class Item(
        val key: String,
        val modelId: String,
        val mode: AiPromptMode,
        val ownerKey: String,
        val text: String,
        val priority: Priority,
        val titleTranslation: String? = null,
        val onResult: (String?) -> Unit
    )

    private const val FAIL_COOLDOWN_MS = 10L * 60L * 1000L
    private const val MAX_TOTAL_CHARS = AiPrompt.MAX_BATCH_CHARS
    private const val MAX_ITEMS = AiPrompt.MAX_BATCH_ITEMS
    private const val GENERATE_TIMEOUT_MS = 25_000L
    private const val SINGLE_TIMEOUT_MS = 15_000L

    private val lock = Any()
    private val queues = Array(3) { ArrayDeque<Item>() }
    private val pendingKeys = HashSet<String>()
    private val inFlight = HashSet<String>()
    private val cooldownUntil = HashMap<String, Long>()
    private val signal = Channel<Unit>(Channel.CONFLATED)

    private var scope: CoroutineScope? = null

    /** 轻量初始化：只启动 worker（不加载模型、不排队） */
    fun init(context: Context) {
        if (scope != null) return
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch { workerLoop() }
    }

    // ─────────────────────────── 对外请求入口 ───────────────────────────

    /** 作品标题（Feed / 详情 / 播放器顶栏）：可见即入队，高优先级 */
    fun requestTitle(work: Work, isFeed: Boolean = false) {
        if (if (isFeed) !AiModelSelection.canAutoTranslateFeed()
            else !AiModelSelection.canAutoTranslateTitles()) return
        val src = stripEditionPrefix(work.title)
        if (!AiLang.needsTranslation(src)) return
        val modelId = AiModelSelection.translationModelId()
        if (modelId.isBlank()) return
        if (AiTextStore.titleOf(work, modelId) != null) return
        val title = AiTitleTranslation.split(src)
        val translated = title.localTranslation(allowPhraseRules = modelId != AiModelCatalog.HY_MT3_ID)
        enqueue(
            Item(
                key = "t|${work.id}|$modelId|$src",
                modelId = modelId,
                mode = AiPromptMode.SHORT,
                ownerKey = "",
                text = title.body,
                priority = Priority.INTERACTIVE,
                titleTranslation = translated,
                onResult = { dst ->
                    if (!dst.isNullOrBlank()) {
                        val fullTitle = if (translated == null) dst + title.recording else dst
                        AiTextStore.putTitle(work, src, fullTitle, modelId)
                    }
                }
            )
        )
    }

    /** 文件树节点名（文件 / 文件夹）：只翻主体，扩展名由显示层保留 */
    fun requestName(work: Work, node: Track, priority: Priority = Priority.INTERACTIVE) {
        if (!AiModelSelection.canAutoTranslateTitles()) return
        val name = node.title
        val base = AiLang.stripSuffix(name)
        if (!AiLang.needsTranslation(base)) return
        val modelId = AiModelSelection.translationModelId()
        if (modelId.isBlank()) return
        val key = node.path.ifBlank { name }
        if (AiTextStore.nameOf(work, key, name, modelId) != null) return
        enqueue(
            Item(
                key = "n|${work.id}|$modelId|$key|$name",
                modelId = modelId,
                mode = AiPromptMode.SHORT,
                ownerKey = "",
                text = base,
                priority = priority,
                onResult = { dst ->
                    if (!dst.isNullOrBlank()) AiTextStore.putName(work, key, name, dst, modelId)
                }
            )
        )
    }

    /** 智能播放列表的分组名（来自文件夹名；「根目录」不翻） */
    fun requestFolder(work: Work, folderPath: String, folderName: String, priority: Priority = Priority.INTERACTIVE) {
        if (!AiModelSelection.canAutoTranslateTitles()) return
        if (folderName.isBlank() || folderName == "根目录") return
        if (!AiLang.needsTranslation(folderName)) return
        val modelId = AiModelSelection.translationModelId()
        if (modelId.isBlank()) return
        val key = folderPath.ifBlank { folderName }
        if (AiTextStore.nameOf(work, key, folderName, modelId) != null) return
        enqueue(
            Item(
                key = "f|${work.id}|$modelId|$key|$folderName",
                modelId = modelId,
                mode = AiPromptMode.SHORT,
                ownerKey = "",
                text = folderName,
                priority = priority,
                onResult = { dst ->
                    if (!dst.isNullOrBlank()) AiTextStore.putName(work, key, folderName, dst, modelId)
                }
            )
        )
    }

    /**
     * 字幕逐行翻译：请求 `indices` 里尚未翻译（且无文件自带译文）的行。
     * 同曲目的行会被合并成一批（≤ 10 行 / 400 字符）交给字幕模式提示词，保留上下文。
     */
    fun requestLyricsLines(
        workId: Int,
        sourceId: String?,
        trackPath: String,
        lines: List<LyricLine>,
        indices: List<Int>,
        priority: Priority
    ) {
        if (!AiModelSelection.canAutoTranslateLyrics()) return
        if (workId <= 0 || trackPath.isBlank() || lines.isEmpty()) return
        val modelId = AiModelSelection.translationModelId()
        if (modelId.isBlank()) return
        for (index in indices) {
            val line = lines.getOrNull(index) ?: continue
            if (line.translation.isNotBlank()) continue // 文件自带译文优先，不覆盖
            val original = line.original
            if (!AiLang.needsTranslation(original)) continue
            if (AiLyricsTextStore.get(sourceId, workId, trackPath, index, original, modelId) != null) continue
            enqueue(
                Item(
                    key = "l|$workId|$modelId|$trackPath|$index|$original",
                    modelId = modelId,
                    mode = AiPromptMode.LYRICS,
                    ownerKey = "$workId|$trackPath",
                    text = original,
                    priority = priority,
                    onResult = { dst ->
                        if (!dst.isNullOrBlank()) {
                            AiLyricsTextStore.put(
                                sourceId = sourceId,
                                workId = workId,
                                trackPath = trackPath,
                                entries = mapOf(index to (original to dst)),
                                modelId = modelId
                            )
                        }
                    }
                )
            )
        }
    }

    // ─────────────────────────── 入队 / 去重 ───────────────────────────

    private fun enqueue(item: Item) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (item.key in pendingKeys || item.key in inFlight) return
            val until = cooldownUntil[item.key] ?: 0L
            if (until > now) return
            queues[item.priority.order].addLast(item)
            pendingKeys += item.key
        }
        signal.trySend(Unit)
    }

    /** 仅测试用：重置队列与去重状态 */
    internal fun resetForTest() {
        synchronized(lock) {
            queues.forEach { it.clear() }
            pendingKeys.clear()
            inFlight.clear()
            cooldownUntil.clear()
        }
    }

    internal fun pendingCount(): Int = synchronized(lock) { pendingKeys.size }

    // ─────────────────────────── worker ───────────────────────────

    private suspend fun workerLoop() {
        while (true) {
            val batch = awaitBatch()
            if (batch.isEmpty()) continue
            runCatching { process(batch) }.onFailure { error ->
                synchronized(lock) {
                    batch.forEach { inFlight.remove(it.key) }
                }
                if (error is kotlinx.coroutines.CancellationException) throw error
            }
        }
    }

    private suspend fun awaitBatch(): List<Item> {
        while (true) {
            val batch = synchronized(lock) { takeBatchLocked() }
            if (batch.isNotEmpty()) return batch
            signal.receive()
            // 等一个短窗口攒批：同一屏的可见项通常在同一帧内依次入队
            delay(AiPrompt.BATCH_WINDOW_MS)
        }
    }

    private fun takeBatchLocked(): List<Item> {
        for (order in 0..2) {
            val q = queues[order]
            if (q.isEmpty()) continue
            val first = q.first()
            val batch = ArrayList<Item>(MAX_ITEMS)
            var chars = 0
            while (q.isNotEmpty() && batch.size < MAX_ITEMS) {
                val next = q.first()
                if (next.modelId != first.modelId || next.mode != first.mode) break
                if (first.mode == AiPromptMode.LYRICS && next.ownerKey != first.ownerKey) break
                if (next.priority != first.priority) break
                if (batch.isNotEmpty() && chars + next.text.length > MAX_TOTAL_CHARS) break
                q.removeFirst()
                pendingKeys.remove(next.key)
                inFlight += next.key
                batch += next
                chars += next.text.length
            }
            if (batch.isNotEmpty()) return batch
        }
        return emptyList()
    }

    private suspend fun process(batch: List<Item>) {
        val modelId = AiModelSelection.translationModelId()
        if (!AiPrefs.enabled.value || modelId != batch.first().modelId) {
            finish(batch, null)
            return
        }
        val pending = ArrayList<Item>(batch.size)
        for (item in batch) {
            val translation = item.titleTranslation
            if (translation == null) pending.add(item) else deliver(item, translation)
        }
        if (pending.isNotEmpty()) translateWithModel(pending, modelId)
    }

    private suspend fun translateWithModel(batch: List<Item>, modelId: String) {
        if (modelId == AiModelCatalog.HY_MT3_ID) {
            // The translation model expects a single user message for each source text.
            for (item in batch) {
                val prompt = AiPrompt.hyMtUserPrompt(item.text)
                val output = withTimeoutOrNull(GENERATE_TIMEOUT_MS) {
                    AiEngineClient.generate(modelId, "", prompt, 512, 2048, 0.7f)
                }
                deliver(item, output?.let { AiPrompt.parseHyMt(it, item.text) })
            }
            return
        }
        val mode = batch.first().mode
        val items = batch.mapIndexed { i, item -> AiPromptItem(i + 1, item.text) }
        val ids = items.map { it.id }.toSet()
        val originals = items.associate { it.id to it.text }
        val system = AiPrompt.systemPrompt(mode)
        val user = AiPrompt.userPrompt(items)
        val nCtx = if (mode == AiPromptMode.LYRICS) 3072 else 2048
        val maxTokens = AiPrompt.maxTokensFor(items)

        val first = withTimeoutOrNull(GENERATE_TIMEOUT_MS) {
            AiEngineClient.generate(modelId, system, user, maxTokens, nCtx, 0.25f)
        }
        val parsed = first?.let { AiPrompt.parseRows(it, ids, originals) }.orEmpty()
        for ((id, translation) in parsed) deliver(batch[id - 1], translation)

        for ((index, item) in batch.withIndex()) {
            if (index + 1 in parsed) continue
            val singleOut = withTimeoutOrNull(SINGLE_TIMEOUT_MS) {
                AiEngineClient.generate(
                    modelId, AiPrompt.SINGLE_SYSTEM, AiPrompt.singleUserPrompt(item.text),
                    512, 2048, 0.1f
                )
            }
            deliver(item, singleOut?.let { AiPrompt.parseSingle(it, item.text) })
        }
    }

    private fun deliver(item: Item, dst: String?) {
        try {
            if (dst != null) {
                item.onResult(dst)
            } else {
                synchronized(lock) {
                    cooldownUntil[item.key] = System.currentTimeMillis() + FAIL_COOLDOWN_MS
                }
            }
        } finally {
            synchronized(lock) { inFlight.remove(item.key) }
        }
    }

    private fun finish(batch: List<Item>, dst: String?) {
        batch.forEach { item ->
            try {
                if (dst != null) item.onResult(dst)
            } finally {
                synchronized(lock) { inFlight.remove(item.key) }
            }
        }
    }
}
