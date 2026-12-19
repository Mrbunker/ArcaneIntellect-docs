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

    private var llamaContextSize = 0

    private data class Job(
        var inNative: Boolean = false,
        var finishedAt: Long = 0,
        var state: String = "running",
        var progress: Int = 0,
        var message: String = "",
        var segmentsJson: JSONArray = JSONArray()
    )

    private val jobs = ConcurrentHashMap<Int, Job>()
    private val nextJobId = AtomicInteger(1)

    /**
     * 当前真正在 native 层跑的 ASR job id。
     * sherpa-onnx 的取消信号是全局单例（g_cancel），必须只允许「当前 job」触发，
     * 否则旧任务的取消会把新任务的识别一起干掉（表现为换作品后识别失败）。
     * 仅由 executor 线程写，Binder 线程读，因此用 @Volatile。
     */
    @Volatile
    private var activeNativeJobId: Int = -1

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
            val cutoff = android.os.SystemClock.elapsedRealtime() - 30 * 60_000L
            jobs.forEach { (id, old) ->
                synchronized(old) {
                    if (old.finishedAt in 1..cutoff) jobs.remove(id, old)
                }
            }

            // 同一时刻 native 只能跑一个识别任务。新作品到来时先把旧任务真正取消掉，
            // 否则旧任务会一直占着 executor 线程，新任务只能排队（表现为「第二个识别失败」）。
            // 这里只取消仍在 native 中的旧任务；已结束的任务保持结果供客户端读取。
            jobs.forEach { (id, old) ->
                synchronized(old) {
                    if (old.state == "running") {
                        old.state = "cancelled"
                        old.message = "已取消"
                        // 只有当前 native job 才允许触发全局取消信号；
                        // 旧任务若已排队但还没进 native，不需要碰 native。
                        if (old.inNative && id == activeNativeJobId) {
                            runCatching { SherpaBridge.nativeCancelTranscribe() }
                        }
                    }
                }
            }

            val jobId = nextJobId.getAndIncrement()
            val job = Job()
            jobs[jobId] = job
            executor.submit {
                try {
                    if (synchronized(job) { job.state == "running" }) transcribeInternal(jobId, job, modelId, pcmPath)
                } catch (e: Exception) {
                    synchronized(job) {
                        if (job.state == "running") {
                            job.state = "error"
                            job.message = e.message ?: "识别失败"
                        }
                    }
                } finally {
                    synchronized(job) {
                        job.inNative = false
                        job.finishedAt = android.os.SystemClock.elapsedRealtime()
                    }
                }
            }
            return jobId
        }

        override fun pollTranscribe(jobId: Int): String = poll(jobId, null)

        override fun pollTranscribePage(jobId: Int, offset: Int): String = poll(jobId, offset)

        private fun poll(jobId: Int, offset: Int?): String {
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
                    val all = job.segmentsJson
                    if (offset == null) {
                        put("segments", all)
                    } else {
                        var index = offset.coerceIn(0, all.length())
                        val page = JSONArray()
                        var chars = 0
                        while (index < all.length() && chars < 16_384) {
                            val row = all.getJSONArray(index++)
                            page.put(row)
                            chars += row.getString(2).length + 32
                        }
                        put("segments", page)
                        if (index < all.length()) put("next", index)
                    }
                }.toString()
            }
        }

        override fun cancelTranscribe(jobId: Int) {
            val job = jobs[jobId] ?: return
            synchronized(job) {
                if (job.state == "running") {
                    job.state = "cancelled"
                    job.message = "已取消"
                    // sherpa-onnx 的取消信号是全局单例，只允许当前 native job 触发。
                    // 旧任务 / 已排队还没进 native 的任务不能碰，否则会误杀新作品的识别。
                    if (job.inNative && jobId == activeNativeJobId) {
                        runCatching { SherpaBridge.nativeCancelTranscribe() }
                    }
                } else {
                    jobs.remove(jobId, job)
                }
            }
        }

        override fun release(modelId: String) {
            runCatching {
                executor.submit {
                    if (modelId.isBlank() || modelId == llamaModelId) releaseLlama()
                }.get()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AiModelStore.init(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        jobs.keys.forEach { binder.cancelTranscribe(it) }
        executor.execute { releaseLlama() }
        executor.shutdown()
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

        val ctx = nCtx.coerceIn(1024, 4096)
        if (llamaModelId != modelId || llamaHandle == 0L || llamaContextSize != ctx) {
            releaseLlama()
            val threads = AiSystemGate.inferenceThreads(applicationContext)
            val handle = LlamaBridge.nativeLoad(modelFile.absolutePath, ctx, threads)
            if (handle == 0L) return ""
            llamaHandle = handle
            llamaModelId = modelId
            llamaContextSize = ctx
        }
        // JNI handles the assistant prefix. Keep the source text untouched.
        return runCatching {
            LlamaBridge.nativeGenerate(
                handle = llamaHandle,
                system = system,
                user = user,
                maxTokens = maxTokens.coerceIn(16, 2048),
                temperature = temperature.coerceIn(0f, 1.5f),
                topP = if (modelId == AiModelCatalog.HY_MT3_ID) 0.6f else 0.8f,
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
            // A previously interrupted copy may have left a truncated VAD model.
            val expectedSize = 643_854L
            val expectedSha = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
            if (!AiModelStore.verifyFile(out, expectedSize, expectedSha)) {
                out.parentFile?.mkdirs()
                val tmp = File(out.parentFile, "silero_vad.onnx.part")
                try {
                    assets.open("vad/silero_vad.onnx").use { input ->
                        tmp.outputStream().use { input.copyTo(it) }
                    }
                    check(AiModelStore.verifyFile(tmp, expectedSize, expectedSha) && tmp.renameTo(out))
                } finally {
                    tmp.delete()
                }
            }
            out.absolutePath
        }.getOrDefault("")

        val type = when (spec.asrType) {
            AsrModelType.SENSE_VOICE -> 0
            AsrModelType.DOLPHIN -> 1
        }
        synchronized(job) {
            if (job.state != "running") return
            job.inNative = true
        }
        // 登记当前 native job：只有它有权触发全局取消信号。
        activeNativeJobId = jobId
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
                            } else if (job.state == "cancelled") {
                                // 只有当前 native job 的取消回调才允许再次通知 native，
                                // 避免旧任务的残留回调误杀新任务。
                                if (activeNativeJobId == jobId) {
                                    runCatching { SherpaBridge.nativeCancelTranscribe() }
                                }
                            }
                        }
                    }
                }
            )
        }.getOrElse { "ERROR:${it.message ?: "识别失败"}" }
        // native 已返回，注销登记；仅当仍属于自己的登记才清理，避免极端时序下清掉新任务。
        if (activeNativeJobId == jobId) activeNativeJobId = -1

        synchronized(job) { job.inNative = false }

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
