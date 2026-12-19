package com.arcaneintellect.app.data.ai.engine

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.arcaneintellect.app.data.ai.AiModelCatalog
import com.arcaneintellect.app.data.ai.AiModelKind
import com.arcaneintellect.app.data.ai.AiModelStore
import com.arcaneintellect.app.data.ai.AiSystemGate
import com.arcaneintellect.app.data.ai.AsrModelType
import com.arcaneintellect.app.data.ai.IAiEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * `:ai` 进程内的推理服务（设计稿 §3.2 / §8.1）。
 *
 * - 独立进程：native 崩溃 / 大内存分配不会拖垮播放器，系统也可单独回收；
 * - 单线程执行器：所有生成与识别串行，Binder 线程并发进来也只排队；
 * - 同一时刻只驻留一个翻译模型（切换先释放旧的）与一个 ASR 任务；
 * - 模型权重只在 `:ai` 进程，主进程内存不受影响。
 */
class AiEngineService : Service() {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ai-engine").apply { isDaemon = true }
    }

    // ── 翻译模型句柄（仅执行线程访问，volatile 便于 release） ──
    @Volatile
    private var llamaModelId: String = ""
    @Volatile
    private var llamaHandle: Long = 0L

    private data class Job(
        var state: String = "running",
        var progress: Int = 0,
        var message: String = "",
        var segmentsJson: JSONArray = JSONArray()
    )

    private val jobs = ConcurrentHashMap<Int, Job>()
    private val nextJobId = AtomicInteger(1)
    @Volatile
    private var latestJobId: Int = -1

    private val binder = object : IAiEngine.Stub() {
        override fun isAvailable(): Boolean = LlamaBridge.available

        override fun generate(
            modelId: String,
            system: String,
            user: String,
            maxTokens: Int,
            nCtx: Int,
            temperature: Float
        ): String {
            if (!LlamaBridge.available || modelId.isBlank()) return ""
            return runCatching {
                executor.submit<String> {
                    generateInternal(modelId, system, user, maxTokens, nCtx, temperature)
                }.get()
            }.getOrDefault("")
        }

        override fun startTranscribe(modelId: String, pcmPath: String): Int {
            if (!LlamaBridge.available || modelId.isBlank() || pcmPath.isBlank()) return -1
            val jobId = nextJobId.getAndIncrement()
            val job = Job()
            jobs[jobId] = job
            latestJobId = jobId
            executor.submit {
                transcribeInternal(jobId, job, modelId, pcmPath)
            }
            return jobId
        }

        override fun pollTranscribe(jobId: Int): String {
            val job = jobs[jobId] ?: return JSONObject().apply {
                put("state", "error")
                put("progress", 0)
                put("message", "任务不存在")
                put("segments", JSONArray())
            }.toString()
            return synchronized(job) {
                JSONObject().apply {
                    put("state", job.state)
                    put("progress", job.progress)
                    put("message", job.message)
                    put("segments", job.segmentsJson)
                }.toString()
            }
        }

        override fun cancelTranscribe(jobId: Int) {
            val job = jobs[jobId] ?: return
            synchronized(job) {
                if (job.state == "running") {
                    job.state = "cancelled"
                    job.message = "已取消"
                }
            }
            if (jobId == latestJobId) runCatching { SherpaBridge.nativeCancelTranscribe() }
        }

        override fun release(modelId: String) {
            runCatching {
                executor.submit {
                    if (modelId.isBlank() || modelId == llamaModelId) releaseLlama()
                }.get()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        runCatching { executor.submit { releaseLlama() }.get() }
        executor.shutdownNow()
        super.onDestroy()
    }

    // ─────────────────────────── 翻译 ───────────────────────────

    private fun generateInternal(
        modelId: String,
        system: String,
        user: String,
        maxTokens: Int,
        nCtx: Int,
        temperature: Float
    ): String {
        val spec = AiModelCatalog.byId(modelId) ?: AiModelStore.importedSpecs().firstOrNull { it.id == modelId }
        if (spec != null && spec.kind != AiModelKind.TRANSLATION) return ""
        val modelFile = AiModelStore.ggufFile(modelId) ?: return ""
        if (!modelFile.isFile) return ""

        if (llamaModelId != modelId || llamaHandle == 0L) {
            releaseLlama()
            val ctx = nCtx.coerceIn(1024, 4096)
            val threads = AiSystemGate.inferenceThreads(applicationContext)
            val handle = LlamaBridge.nativeLoad(modelFile.absolutePath, ctx, threads)
            if (handle == 0L) return ""
            llamaHandle = handle
            llamaModelId = modelId
        }
        // Qwen3.5 的 chat template 在 enable_thinking 未指定时会自动插入
        // 「<think>\n\n</think>\n\n」空思考块（已关闭思考）；不要再往 user 消息里
        // 拼 /no_think —— 它会被模型当成待翻译文本的一部分，造成输出混杂。
        val userForModel = user
        return runCatching {
            LlamaBridge.nativeGenerate(
                handle = llamaHandle,
                system = system,
                user = userForModel,
                maxTokens = maxTokens.coerceIn(16, 2048),
                temperature = temperature.coerceIn(0f, 1.5f),
                topP = 0.8f,
                topK = 20,
                repeatPenalty = 1.05f
            )
        }.getOrDefault("")
    }

    private fun releaseLlama() {
        if (llamaHandle != 0L) {
            runCatching { LlamaBridge.nativeFree(llamaHandle) }
        }
        llamaHandle = 0L
        llamaModelId = ""
    }

    // ─────────────────────────── 语音识别 ───────────────────────────

    private fun transcribeInternal(jobId: Int, job: Job, modelId: String, pcmPath: String) {
        fun finishError(message: String) {
            synchronized(job) {
                if (job.state == "cancelled") return
                job.state = "error"
                job.message = message
                job.progress = 0
            }
        }
        val spec = AiModelCatalog.byId(modelId)
        if (spec == null || spec.kind != AiModelKind.ASR || spec.asrType == null) {
            finishError("未找到语音识别模型：$modelId")
            return
        }
        val modelDir = AiModelStore.modelDir(modelId)?.absolutePath ?: ""
        val tokens = File(modelDir, "tokens.txt")
        val model = File(modelDir, "model.int8.onnx")
        if (!model.isFile || !tokens.isFile) {
            finishError("语音识别模型文件缺失，请重新下载")
            return
        }
        val pcm = File(pcmPath)
        if (!pcm.isFile || pcm.length() < 2) {
            finishError("音频解码结果为空")
            return
        }
        // Silero VAD：随 APK 放在 assets/vad/silero_vad.onnx，首次使用时解到 filesDir/ai/vad/
        val vadPath = runCatching {
            val out = File(applicationContext.filesDir, "ai/vad/silero_vad.onnx")
            if (!out.isFile) {
                out.parentFile?.mkdirs()
                applicationContext.assets.open("vad/silero_vad.onnx").use { input ->
                    out.outputStream().use { o -> input.copyTo(o) }
                }
            }
            out.absolutePath
        }.getOrDefault("")

        val type = when (spec.asrType) {
            AsrModelType.SENSE_VOICE -> 0
            AsrModelType.DOLPHIN -> 1
        }
        val result = runCatching {
            SherpaBridge.nativeTranscribe(
                modelDir = modelDir,
                pcmPath = pcm.absolutePath,
                modelType = type,
                vadPath = vadPath,
                callback = object : SherpaBridge.ProgressCallback {
                    override fun onProgress(percent: Int) {
                        synchronized(job) {
                            if (job.state == "running") {
                                job.progress = percent.coerceIn(0, 99)
                            }
                        }
                    }
                }
            )
        }.getOrElse { "ERROR:${it.message ?: "识别失败"}" }

        synchronized(job) {
            if (job.state == "cancelled") return
            if (result.startsWith("ERROR:")) {
                job.state = "error"
                job.message = result.removePrefix("ERROR:").trim().ifEmpty { "识别失败" }
                return
            }
            val arr = JSONArray()
            result.lineSequence().forEach { line ->
                if (line.isBlank()) return@forEach
                val parts = line.split('\t', limit = 3)
                if (parts.size == 3) {
                    val start = parts[0].toLongOrNull() ?: return@forEach
                    val end = parts[1].toLongOrNull() ?: start
                    arr.put(JSONArray().apply { put(start); put(end); put(parts[2]) })
                }
            }
            job.segmentsJson = arr
            job.progress = 100
            job.state = "done"
        }
    }
}
