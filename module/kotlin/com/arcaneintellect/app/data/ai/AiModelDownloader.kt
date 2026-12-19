package com.arcaneintellect.app.data.ai

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 单个模型的下载状态（界面直接消费） */
sealed interface DownloadState {
    data object Idle : DownloadState

    data class Running(
        val modelId: String,
        val progress: Float,
        val doneBytes: Long,
        val totalBytes: Long,
        val fileIndex: Int,
        val fileCount: Int
    ) : DownloadState

    data class Verifying(val modelId: String) : DownloadState

    data class Failed(val modelId: String, val message: String) : DownloadState
}

/**
 * 模型下载器（设计稿 §4.3）。
 *
 * 独立于面向作品的 `DownloadManager`：逐个文件 Rename 续传到 `.part`，
 * 全部完成后校验大小与 SHA-256，再重命名为正式文件，最后写 `installed.json`。
 * 每个文件有多个来源（主源 → 国内镜像），按序尝试；某源失败换下一个。
 *
 * 下载协程挂在应用级作用域：离开设置页不取消，回来仍能看到进度；
 * 进程被杀后 `.part` 留在磁盘上，下次点下载从断点续传。
 */
object AiModelDownloader {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val FREE_SPACE_MARGIN = 200L * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()

    private val _states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = _states.asStateFlow()

    fun start(context: Context, spec: AiModelSpec) {
        val app = context.applicationContext
        if (jobs[spec.id]?.isActive == true) return
        setState(spec.id, DownloadState.Idle)
        val job = scope.launch {
            try {
                runDownload(app, spec)
            } catch (e: CancellationException) {
                // 取消：保留 .part 续传，状态回到 Idle
                setState(spec.id, DownloadState.Idle)
                throw e
            } catch (e: Throwable) {
                setState(spec.id, DownloadState.Failed(spec.id, e.message ?: "下载失败"))
            } finally {
                jobs.remove(spec.id)
            }
        }
        jobs[spec.id] = job
    }

    /** 取消下载：保留已下载的 `.part` 供续传 */
    fun cancel(specId: String) {
        jobs.remove(specId)?.cancel()
        setState(specId, DownloadState.Idle)
    }

    fun stateOf(specId: String): DownloadState =
        _states.value[specId] ?: DownloadState.Idle

    fun clearError(specId: String) {
        if (stateOf(specId) is DownloadState.Failed) setState(specId, DownloadState.Idle)
    }

    private fun setState(id: String, state: DownloadState) {
        _states.value = _states.value + (id to state)
    }

    private suspend fun runDownload(context: Context, spec: AiModelSpec) {
        val dir = AiModelStore.modelDir(spec.id) ?: error("模型目录尚未初始化")
        dir.mkdirs()

        // 空间预检：所需大小 + 200MB 余量
        val required = spec.totalBytes + FREE_SPACE_MARGIN
        val free = runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (free < required) {
            setState(spec.id, DownloadState.Failed(spec.id, "存储空间不足，需要约 ${formatMb(required)}"))
            return
        }

        val total = spec.totalBytes.coerceAtLeast(1L)
        var completed = 0L
        spec.files.forEachIndexed { index, file ->
            currentCoroutineContext().ensureActive()
            val target = File(dir, file.name)
            val part = File(dir, "${file.name}.part")

            // 已经校验通过的旧文件直接跳过
            if (target.isFile && AiModelStore.verifyFile(target, file.sizeBytes, file.sha256)) {
                completed += file.sizeBytes
                return@forEachIndexed
            }
            if (target.exists()) target.delete()

            setState(
                spec.id,
                DownloadState.Running(spec.id, completed / total.toFloat(), completed, total, index, spec.files.size)
            )
            downloadOne(spec, file, part, completed, total, index) { done ->
                setState(
                    spec.id,
                    DownloadState.Running(
                        spec.id,
                        ((completed + done) / total.toFloat()).coerceIn(0f, 1f),
                        completed + done,
                        total,
                        index,
                        spec.files.size
                    )
                )
            }

            setState(spec.id, DownloadState.Verifying(spec.id))
            val ok = AiModelStore.verifyFile(part, file.sizeBytes, file.sha256)
            if (!ok) {
                // 校验失败：删掉坏文件重下一次（仅重试一次）
                part.delete()
                downloadOne(spec, file, part, completed, total, index) { done ->
                    setState(
                        spec.id,
                        DownloadState.Running(
                            spec.id,
                            ((completed + done) / total.toFloat()).coerceIn(0f, 1f),
                            completed + done,
                            total,
                            index,
                            spec.files.size
                        )
                    )
                }
                if (!AiModelStore.verifyFile(part, file.sizeBytes, file.sha256)) {
                    part.delete()
                    setState(spec.id, DownloadState.Failed(spec.id, "文件校验失败，请重试或更换下载源"))
                    return
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            completed += file.sizeBytes
        }

        AiModelStore.markInstalled(spec)
        // 安装完成：若是 ASR 模型，按规则自动打开「自动识别无字幕曲目」
        if (spec.kind == AiModelKind.ASR) {
            AiPrefs.setAsrModel(spec.id)
            AiPrefs.onAsrModelInstalled()
        } else if (AiPrefs.translationModelId.value.isBlank()) {
            AiPrefs.setTranslationModel(spec.id)
        }
        setState(spec.id, DownloadState.Idle)
    }

    /**
     * 下载一个文件：按 URL 顺序尝试，支持 Range 续传（`.part` 已有字节）。
     * 单个来源失败自动换下一个；全部失败抛出异常（`.part` 保留）。
     */
    private suspend fun downloadOne(
        spec: AiModelSpec,
        file: AiModelFile,
        part: File,
        completedBefore: Long,
        totalBytes: Long,
        fileIndex: Int,
        onProgress: (Long) -> Unit
    ) {
        var lastError: String = "没有可用的下载源"
        for (url in file.urls) {
            currentCoroutineContext().ensureActive()
            val offset = resumeOffset(part, file.sizeBytes)
            if (offset >= file.sizeBytes && file.sizeBytes > 0) return
            val conn = (runCatching { URL(url).openConnection() as HttpURLConnection }.getOrNull())
                ?: continue
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "ArcaneIntellect/Android")
                if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    lastError = "HTTP $code"
                    continue
                }
                // 服务器忽略了 Range：从 0 重下
                val append = code == HttpURLConnection.HTTP_PARTIAL && offset > 0
                val startOffset = if (append) offset else 0L
                if (!append && part.exists()) part.delete()
                val input: InputStream = conn.inputStream
                var written = startOffset
                var lastNotify = 0L
                FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (file.sizeBytes > 0 && written + n > file.sizeBytes) {
                            // 超出预期大小：数据不对，丢弃换源
                            throw IllegalStateException("数据长度超出预期")
                        }
                        out.write(buf, 0, n)
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastNotify > 120) {
                            lastNotify = now
                            onProgress(written)
                        }
                    }
                }
                input.close()
                onProgress(written)
                if (file.sizeBytes > 0 && written != file.sizeBytes) {
                    lastError = "文件大小不符（$written / ${file.sizeBytes}）"
                    // 大小不符：删掉 .part 换源重来
                    part.delete()
                    continue
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e.message ?: "网络错误"
                // 网络中断：保留 .part，下次续传；本次尝试下一个源（会从断点续）
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        throw IllegalStateException("下载失败：$lastError")
    }

    /** 字节数 → 友好容量文本（MB / GB） */
    internal fun formatMb(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024) "%.2f GB".format(mb / 1024.0) else "%.0f MB".format(mb)
    }

    /**
     * 续传起点：`.part` 已有字节数；超过期望大小时视为脏数据，从 0 开始。
     * 纯函数，便于单测。
     */
    internal fun resumeOffset(part: File, expectedSize: Long): Long {
        if (!part.isFile) return 0L
        val len = part.length()
        if (len <= 0) return 0L
        if (expectedSize > 0 && len > expectedSize) return 0L
        return len
    }
}
