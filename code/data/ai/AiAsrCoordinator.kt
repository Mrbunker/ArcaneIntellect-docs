package com.arcaneintellect.app.data.ai

import android.content.Context
import com.arcaneintellect.app.data.ai.engine.AiEngineClient
import com.arcaneintellect.app.data.audio.AudioCacheStore
import com.arcaneintellect.app.data.download.DownloadSources
import com.arcaneintellect.app.data.lyrics.LyricLine
import com.arcaneintellect.app.data.lyrics.LyricsLoader
import com.arcaneintellect.app.data.model.Track
import com.arcaneintellect.app.data.repo.AsmrRepository
import com.arcaneintellect.app.player.AudioController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * 语音识别流程编排（设计稿 §7.1 / §7.4 / §7.6）。
 *
 * 取音频 → 解码成 16k PCM → `:ai` 识别 → 合并成行 → 落库 → 触发逐行翻译。
 * 每个曲目一个状态（[states]），可手动触发（字幕页按钮）或自动触发（无字幕曲目播放时）。
 * 任务跑在应用级 IO 作用域：切歌不取消用户发起的识别，页面离开也不取消。
 */
object AiAsrCoordinator {

    enum class Phase { DECODING, RECOGNIZING, DONE, ERROR, CANCELLED }

    data class AsrState(
        val phase: Phase,
        val progress: Int = 0,
        val message: String = ""
    )

    private data class PendingAuto(
        val workId: Int,
        val sourceId: String?,
        val track: Track
    )

    private const val AUTO_RETRY_INTERVAL_MS = 30_000L
    private const val SOURCE_TITLE_AI = "AI 识别"
    /** 整首音频下载的兜底超时（网络极慢时避免无限卡在「正在获取音频」） */
    private const val DOWNLOAD_TIMEOUT_MS = 10 * 60_000L

    @Volatile
    private var appContext: Context? = null

    private var scope: CoroutineScope? = null

    private val jobs = ConcurrentHashMap<String, Job>()
    private val autoTried = ConcurrentHashMap.newKeySet<String>()
    private val pendingAuto = AtomicReference<PendingAuto?>(null)

    private val _states = MutableStateFlow<Map<String, AsrState>>(emptyMap())
    val states: StateFlow<Map<String, AsrState>> = _states.asStateFlow()

    private fun key(workId: Int, trackPath: String): String = "$workId|$trackPath"

    /**
     * 音轨可用的下载地址，优先级与 [AsmrRepository.downloadToFile] 保持一致：
     * stream → download → 由 hash 推导。只用于「本地缓存是否已存在」的判断，
     * 真正下载仍交给 downloadToFile。
     */
    internal fun firstAvailableUrl(track: Track): String {
        val stream = track.mediaStreamUrl
        if (!stream.isNullOrBlank()) return stream
        val download = track.mediaDownloadUrl
        if (!download.isNullOrBlank()) return download
        return "" // hash 推导的 URL 需要 api 实例，这里不猜；交给 downloadToFile 兜底
    }

    /**
     * 从候选来源里挑出可用于 ASR 的音频文件（纯函数，便于单测）。
     * 优先级：已下载文件 > 完整缓存 > 足够大的 .part 缓存。
     *
     * `.part` 是播放器边播边写的临时文件（播放中点识别时 `.audio` 还不存在）。
     * 它按序追加、length 反映真实已下载量，所以即使正在写入也能用——
     * 调用方会把它复制成快照再解码，避免并发读写。这里只要求长度 >= 1MB，
     * 太短的片段识别不出内容。
     */
    internal fun resolveAudioFile(
        local: File?,
        complete: File?,
        part: File?,
        minPartBytes: Long = 1L * 1024L * 1024L
    ): File? {
        if (local != null && local.isFile && local.length() > 0L) return local
        if (complete != null && complete.isFile && complete.length() > 0L) return complete
        if (part != null && part.isFile && part.length() >= minPartBytes) return part
        return null
    }

    fun init(context: Context) {
        if (scope != null) return
        appContext = context.applicationContext
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch { autoRetryLoop() }
    }

    /** 当前曲目的识别状态；没有任务时返回 null */
    fun stateOf(workId: Int, trackPath: String): AsrState? =
        _states.value[key(workId, trackPath)]

    fun isRunning(workId: Int, trackPath: String): Boolean {
        val job = jobs[key(workId, trackPath)] ?: return false
        return job.isActive
    }

    private fun update(key: String, state: AsrState) {
        _states.update { it + (key to state) }
    }

    private fun clearState(workId: Int, trackPath: String) {
        val k = key(workId, trackPath)
        _states.update { it - k }
    }

    /** 关闭失败/完成状态提示（字幕页「关闭」按钮） */
    fun dismiss(workId: Int, trackPath: String) {
        if (!isRunning(workId, trackPath)) clearState(workId, trackPath)
    }

    // ─────────────────────────── 入口 ───────────────────────────

    /**
     * 用户手动触发（字幕页「用本地 AI 识别字幕」按钮）。
     * @return 是否成功入队；模型未装 / 总开关关闭 / 同曲目已在跑 / 无可用音频时返回 false
     */
    fun startManual(workId: Int, sourceId: String?, track: Track): Boolean {
        if (workId <= 0 || track.path.isBlank()) return false
        if (!AiPrefs.enabled.value) return false
        if (AiModelSelection.asrModelId().isBlank()) return false
        if (isRunning(workId, track.path)) return false
        pendingAuto.set(null)
        return startInternal(workId, sourceId, track)
    }

    /**
     * 自动触发（播放器当前曲目变化且该曲目没有文件字幕时调用）。
     *
     * 门槛：AI 总开关开、`自动识别无字幕曲目` 开、ASR 模型就绪、该曲目还没有 AI 字幕、
     * 本次播放没尝试过、电量 / Wi-Fi / 温控满足（[AiSystemGate.autoAsrAllowed]）。
     * 门槛不满足时记下待办，由后台循环每 30 秒重试一次，直到条件满足或切到别的曲目。
     */
    fun maybeAutoStart(workId: Int, sourceId: String?, track: Track) {
        pendingAuto.set(null)
        if (workId <= 0 || track.path.isBlank()) return
        if (!AiPrefs.enabled.value || !AiPrefs.autoAsr.value) return
        if (AiModelSelection.asrModelId().isBlank()) return
        val k = key(workId, track.path)
        if (isRunning(workId, track.path)) return
        if (k in autoTried) return
        if (AiLyricsStore.hasLyrics(sourceId, workId, track.path)) return
        val ctx = appContext ?: return
        if (!AiSystemGate.autoAsrAllowed(ctx, AiPrefs.autoAsrWifiOnly.value)) {
            pendingAuto.set(PendingAuto(workId, sourceId, track))
            return
        }
        autoTried += k
        startInternal(workId, sourceId, track)
    }

    /** 切歌 / 离开播放时清掉待重试的自动任务（例如自动开关被关掉） */
    fun cancelPendingAuto() {
        pendingAuto.set(null)
    }

    /** 取消某曲目正在进行的识别（丢弃本次半成品） */
    fun cancel(workId: Int, trackPath: String) {
        val k = key(workId, trackPath)
        pendingAuto.set(null)
        jobs[k]?.cancel()
    }

    /** 仅测试用：重置全部状态 */
    internal fun resetForTest() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        autoTried.clear()
        pendingAuto.set(null)
        _states.value = emptyMap()
    }

    // ─────────────────────────── 自动重试 ───────────────────────────

    private suspend fun autoRetryLoop() {
        while (true) {
            delay(AUTO_RETRY_INTERVAL_MS)
            val pending = pendingAuto.get() ?: continue
            if (!AiPrefs.enabled.value || !AiPrefs.autoAsr.value) {
                pendingAuto.compareAndSet(pending, null)
                continue
            }
            if (AiModelSelection.asrModelId().isBlank()) {
                pendingAuto.compareAndSet(pending, null)
                continue
            }
            val ctx = appContext ?: continue
            val k = key(pending.workId, pending.track.path)
            if (k in autoTried || isRunning(pending.workId, pending.track.path)) {
                pendingAuto.compareAndSet(pending, null)
                continue
            }
            if (!AiSystemGate.autoAsrAllowed(ctx, AiPrefs.autoAsrWifiOnly.value)) continue
            if (!pendingAuto.compareAndSet(pending, null)) continue
            if (AiLyricsStore.hasLyrics(pending.sourceId, pending.workId, pending.track.path)) continue
            autoTried += k
            startInternal(pending.workId, pending.sourceId, pending.track)
        }
    }

    // ─────────────────────────── 主流程 ───────────────────────────

    @Synchronized
    private fun startInternal(workId: Int, sourceId: String?, track: Track): Boolean {
        val ctx = appContext ?: return false
        val s = scope ?: return false
        val modelId = AiModelSelection.asrModelId()
        if (modelId.isBlank()) return false
        val k = key(workId, track.path)
        if (jobs.containsKey(k)) return false

        update(k, AsrState(Phase.DECODING, 0, "正在准备音频…"))
        val job = s.launch(start = CoroutineStart.LAZY) {
            var remoteTemp: File? = null
            var pcmFile: File? = null
            try {
                // ① 找音频来源：已下载文件 → 音频缓存 → 远程临时下载。
                // 注意：AudioCacheStore.completeFile() 只拼路径、不校验存在性（其它调用方
                // 都自己补了 exists()），这里必须校验 isFile && length>0，否则会把一个
                // 不存在的 .audio 当成有效缓存，导致「音频文件不存在或为空」且永远走不到
                // 远程下载兜底（表现为大量曲目识别失败）。
                val local = DownloadSources.localFileFor(workId, track.path)
                val cacheKey = if (local == null) firstAvailableUrl(track).ifBlank { track.path } else ""
                val cacheId = if (local == null) AudioCacheStore.idFor(cacheKey) else ""
                // 缓存 id 必须与 AudioController 写入时一致：
                // idFor(url.orEmpty().ifBlank { track.path })。URL 为空时用 track.path 兜底，
                // 这样「无 URL 但播放过」的曲目也能复用缓存，而不是直接判定失败。
                val complete = if (local == null) {
                    runCatching { AudioController.cacheStore.completeFile(cacheId) }.getOrNull()
                } else null
                val partial = if (local == null && complete == null) {
                    runCatching { AudioController.cacheStore.partFile(cacheId) }.getOrNull()
                } else null
                // 完整缓存优先；其次用足够大的 .part（播放中点识别时 .audio 还不存在，
                // 复用 .part 避免整首重新下载）。.part 会被复制成快照再解码，避免并发读写。
                val cached = resolveAudioFile(local, complete, partial)
                val audioFile: File = when {
                    local != null -> local
                    cached != null -> cached
                    else -> {
                        val dir = File(ctx.cacheDir, "ai/src").apply { mkdirs() }
                        val target = File(dir, "$workId-" + AiLyricsTextStore.trackHash(track.path) + ".tmp")
                        remoteTemp = target
                        // 上次残留的空/半截文件不能复用，先删掉再下。
                        if (target.exists()) runCatching { target.delete() }
                        update(k, AsrState(Phase.DECODING, 0, "正在获取音频…"))
                        var lastBytesReport = -1L
                        // 整首音频可能上百 MB，网络慢时耗时很长。加一道超时保护：超过
                        // DOWNLOAD_TIMEOUT_MS 仍没下完就明确报错，避免"永远卡住"。
                        // 超时会取消内部下载，.part 保留供下次续传。
                        val downloaded = withTimeoutOrNull(DOWNLOAD_TIMEOUT_MS) {
                            AsmrRepository.downloadToFile(track, target) { done, total ->
                                if (total > 0L) {
                                    val pct = (done * 15L / total).toInt().coerceIn(0, 15)
                                    update(k, AsrState(Phase.DECODING, pct, "正在获取音频…"))
                                } else {
                                    // 服务端不返回 Content-Length 时 total=0：百分比永远是 0%，
                                    // 用户会以为卡死。改为报告已下载字节数，至少能看到在动。
                                    val mb = done / (1024L * 1024L)
                                    if (mb != lastBytesReport) {
                                        lastBytesReport = mb
                                        update(k, AsrState(Phase.DECODING, 0, "正在获取音频（${mb} MB）"))
                                    }
                                }
                            }
                        }
                        if (downloaded == null) {
                            throw AiAudioDecoder.UnsupportedAudioException(
                                "音频获取超时，请检查网络后重试（已下载部分会保留，下次继续）"
                            )
                        }
                        // 下载接口可能静默失败（返回 0 字节），这里兜底校验，给出明确错误。
                        if (!target.isFile || target.length() <= 0L) {
                            throw AiAudioDecoder.UnsupportedAudioException("音频下载失败或为空，请检查网络后重试")
                        }
                        // 下载完成，进入解码阶段前把进度推到 15%，避免用户看到 0% 卡住。
                        update(k, AsrState(Phase.DECODING, 15, "正在识别音频…"))
                        target
                    }
                }

                // 若选中了正在被播放器写入的 .part，先复制成快照再解码，避免并发读写
                // 导致半个帧损坏。复制到 length() 为止即可，正在写入的部分读不到。
                val decodeSource = if (partial != null && audioFile === partial) {
                    val dir = File(ctx.cacheDir, "ai/src").apply { mkdirs() }
                    val snapshot = File(dir, "$workId-" + AiLyricsTextStore.trackHash(track.path) + "-snap.tmp")
                    remoteTemp = snapshot
                    update(k, AsrState(Phase.DECODING, 0, "正在准备音频…"))
                    partial.inputStream().use { input ->
                        snapshot.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                    }
                    if (!snapshot.isFile || snapshot.length() <= 0L) {
                        throw AiAudioDecoder.UnsupportedAudioException("音频缓存读取失败，请重试")
                    }
                    snapshot
                } else audioFile

                // ② 解码为 16k mono PCM 文件
                val pcmDir = File(ctx.cacheDir, "ai/pcm").apply { mkdirs() }
                val pcm = File(pcmDir, "$workId-" + AiLyricsTextStore.trackHash(track.path) + ".pcm")
                pcmFile = pcm
                var lastPct = -1
                AiAudioDecoder.decodeToPcm16k(
                    source = decodeSource,
                    outPcm = pcm,
                    onProgress = { pct ->
                        if (pct >= lastPct + 2 || pct == 100) {
                            lastPct = pct
                            val overall = 15 + (pct * 15 / 100)
                            update(k, AsrState(Phase.DECODING, overall, "正在识别音频…"))
                        }
                    },
                    isCancelled = { !isActive }
                )

                // ③ 交给 :ai 进程识别
                update(k, AsrState(Phase.RECOGNIZING, 0, "正在识别语音…"))
                val outcome = AiEngineClient.transcribe(modelId, pcm.absolutePath) { p ->
                    update(k, AsrState(Phase.RECOGNIZING, p.coerceIn(0, 100), "正在识别语音…"))
                }
                if (!outcome.ok) {
                    val msg = outcome.message.ifBlank { "识别失败" }
                    if (msg == "已取消") {
                        update(k, AsrState(Phase.CANCELLED, 0, "已取消"))
                    } else {
                        update(k, AsrState(Phase.ERROR, 0, msg))
                    }
                    return@launch
                }

                // ④ 合并为字幕行并落库
                val segments = outcome.segments.map { AiAsrSegment(it.first, it.second, it.third) }
                val lines = AiLyricsMerge.merge(segments)
                if (lines.isEmpty()) {
                    update(k, AsrState(Phase.ERROR, 0, "未识别到可用的语音内容"))
                    return@launch
                }
                AiLyricsStore.save(sourceId, workId, track.path, modelId, lines)
                LyricsLoader.forgetTrack(workId, track.path)
                update(k, AsrState(Phase.DONE, 100, SOURCE_TITLE_AI))

                // ⑤ 触发逐行翻译（异步补齐，原文先可用）
                val lyricLines = lines.map { LyricLine(original = it.original, translation = "", startMs = it.startMs) }
                val indices = lyricLines.indices.filter { AiLang.needsTranslation(lyricLines[it].original) }
                if (indices.isNotEmpty()) {
                    runCatching {
                        AiTranslateScheduler.requestLyricsLines(
                            workId = workId,
                            sourceId = sourceId,
                            trackPath = track.path,
                            lines = lyricLines,
                            indices = indices,
                            priority = AiTranslateScheduler.Priority.USER
                        )
                    }
                }
            } catch (e: CancellationException) {
                update(k, AsrState(Phase.CANCELLED, 0, "已取消"))
                throw e
            } catch (e: AiAudioDecoder.UnsupportedAudioException) {
                update(k, AsrState(Phase.ERROR, 0, e.message ?: "该音频暂不支持本地识别"))
            } catch (e: Exception) {
                update(k, AsrState(Phase.ERROR, 0, e.message?.takeIf { it.isNotBlank() } ?: "识别失败，请重试"))
            } finally {
                runCatching { pcmFile?.delete() }
                runCatching { remoteTemp?.delete() }
            }
        }
        jobs[k] = job
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) update(k, AsrState(Phase.CANCELLED, 0, "已取消"))
            jobs.remove(k, job)
        }
        job.start()
        return true
    }
}
