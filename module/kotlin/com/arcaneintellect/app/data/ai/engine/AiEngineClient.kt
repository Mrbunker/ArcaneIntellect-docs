package com.arcaneintellect.app.data.ai.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.arcaneintellect.app.data.ai.AiLang
import com.arcaneintellect.app.data.ai.IAiEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** 一次 ASR 识别任务的结果（由 `pollTranscribe` 的 JSON 解析而来） */
data class TranscribeOutcome(
    val ok: Boolean,
    val message: String = "",
    val segments: List<Triple<Long, Long, String>> = emptyList()
)

/**
 * `:ai` 推理服务的客户端封装（主进程唯一入口）。
 *
 * - 懒绑定：应用启动只 [attach] 保存 Context，不拉起 `:ai` 进程、不加载模型；
 * - 首次真正调用时 `bindService`，之后复用；
 * - `:ai` 进程崩溃 / binder 断开时丢弃代理，下次调用自动重绑，主进程与播放不受影响；
 * - `generate` 是同步 Binder 调用，放 IO 线程执行；`transcribe` 以 300ms 轮询进度。
 */
object AiEngineClient {

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var service: IAiEngine? = null

    private val waiters = CopyOnWriteArrayList<(IAiEngine?) -> Unit>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val engine = IAiEngine.Stub.asInterface(binder)
            service = engine
            val pending = waiters.toList()
            waiters.clear()
            pending.forEach { it(engine) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }

        override fun onBindingDied(name: ComponentName?) {
            service = null
        }

        override fun onNullBinding(name: ComponentName?) {
            service = null
            val pending = waiters.toList()
            waiters.clear()
            pending.forEach { it(null) }
        }
    }

    /** 轻量初始化：只保存 applicationContext（不绑定、不加载模型） */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /** 是否已成功绑定到服务（不主动拉起） */
    val isBound: Boolean get() = service != null

    /** 绑定并等待服务就绪；超时或绑定失败返回 null */
    private suspend fun awaitService(timeoutMs: Long = 6_000): IAiEngine? {
        service?.let { return it }
        val ctx = appContext ?: return null
        return suspendCancellableCoroutine { cont ->
            val resumed = AtomicBoolean(false)
            lateinit var waiter: (IAiEngine?) -> Unit
            lateinit var timeout: Runnable

            fun done(engine: IAiEngine?) {
                if (!resumed.compareAndSet(false, true)) return
                waiters.remove(waiter)
                mainHandler.removeCallbacks(timeout)
                runCatching { cont.resume(engine) }
            }

            waiter = { engine -> done(engine) }
            timeout = Runnable {
                val current = service
                done(if (current != null) current else null)
            }
            waiters += waiter
            cont.invokeOnCancellation {
                waiters.remove(waiter)
                mainHandler.removeCallbacks(timeout)
            }
            mainHandler.post {
                val existing = service
                if (existing != null) {
                    done(existing)
                    return@post
                }
                val intent = Intent(ctx, AiEngineService::class.java)
                val ok = runCatching {
                    ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                }.getOrDefault(false)
                if (!ok) done(null)
            }
            mainHandler.postDelayed(timeout, timeoutMs)
        }
    }

    /** 原生引擎是否可用（`libai_engine.so` 已加载且服务可达） */
    suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        val engine = awaitService(4_000) ?: return@withContext false
        runCatching { engine.isAvailable() }.getOrDefault(false)
    }

    /**
     * 同步文本生成（内部在 `:ai` 串行）。
     * @return 生成文本；服务不可用 / 失败返回 null（调用方保留原文）
     */
    suspend fun generate(
        modelId: String,
        system: String,
        user: String,
        maxTokens: Int,
        nCtx: Int = 2048,
        temperature: Float = 0.25f
    ): String? = withContext(Dispatchers.IO) {
        val engine = awaitService() ?: return@withContext null
        val out = runCatching {
            engine.generate(modelId, system, user, maxTokens, nCtx, temperature)
        }.getOrNull() ?: return@withContext null
        if (out.isBlank()) return@withContext null
        AiLang.stripThinking(out).ifBlank { null }
    }

    /**
     * 语音识别：启动任务并轮询到完成 / 失败 / 取消。
     * @param onProgress 进度回调（0..100），在 IO 线程回调
     */
    suspend fun transcribe(
        modelId: String,
        pcmPath: String,
        onProgress: (Int) -> Unit = {}
    ): TranscribeOutcome = withContext(Dispatchers.IO) {
        val engine = awaitService() ?: return@withContext TranscribeOutcome(false, "推理服务不可用")
        val jobId = runCatching { engine.startTranscribe(modelId, pcmPath) }.getOrDefault(-1)
        if (jobId <= 0) return@withContext TranscribeOutcome(false, "无法启动识别任务")
        try {
            val result = withTimeoutOrNull(30L * 60L * 1000L) {
                var outcome: TranscribeOutcome? = null
                while (outcome == null) {
                    delay(300)
                    val raw = runCatching { engine.pollTranscribe(jobId) }.getOrNull()
                    if (raw == null) {
                        outcome = TranscribeOutcome(false, "推理进程已断开")
                        break
                    }
                    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    val state = obj.optString("state")
                    onProgress(obj.optInt("progress", 0))
                    when (state) {
                        "done" -> {
                            val arr = obj.optJSONArray("segments")
                            val segments = ArrayList<Triple<Long, Long, String>>()
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val seg = arr.optJSONArray(i) ?: continue
                                    val start = seg.optLong(0, 0L)
                                    val end = seg.optLong(1, start)
                                    val text = seg.optString(2)
                                    if (text.isNotBlank()) segments += Triple(start, end, text)
                                }
                            }
                            outcome = TranscribeOutcome(true, segments = segments)
                        }
                        "error" -> outcome = TranscribeOutcome(
                            false,
                            obj.optString("message").ifBlank { "识别失败" }
                        )
                        "cancelled" -> outcome = TranscribeOutcome(false, "已取消")
                    }
                }
                outcome
            }
            result ?: TranscribeOutcome(false, "识别超时")
        } finally {
            runCatching { engine.cancelTranscribe(jobId) }
        }
    }

    /** 释放引擎内指定模型；空串释放全部（内存回收） */
    suspend fun release(modelId: String = "") {
        withContext(Dispatchers.IO) {
            val engine = service ?: return@withContext
            runCatching { engine.release(modelId) }
        }
    }
}
