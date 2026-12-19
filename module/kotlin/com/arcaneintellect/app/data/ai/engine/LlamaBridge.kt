package com.arcaneintellect.app.data.ai.engine

/**
 * llama.cpp JNI 薄封装（设计稿 §10：JNI 边界尽可能窄）。
 *
 * 原生实现见 `tools/native/jni/llama_bridge.cpp`，产物为 `libai_engine.so`
 * （arm64-v8a，随仓库提交，见 `tools/native/README.md`）。
 * 模型未编译 / ABI 不符时 [available] 为 false，所有调用方都必须优雅降级，
 * 不能因加载失败影响 App 启动与其它功能。
 */
object LlamaBridge {

    /** 原生库是否加载成功（懒加载一次） */
    val available: Boolean by lazy {
        runCatching {
            System.loadLibrary("ai_engine")
            true
        }.getOrDefault(false)
    }

    /**
     * 加载 GGUF 模型，返回句柄（>0）；失败返回 0。
     * @param nCtx 上下文长度（短文本 2048 / 字幕批量 3072）
     * @param nThreads 线程数（min(4, 大核数)，热状态 MODERATE 以上降为 2）
     */
    external fun nativeLoad(modelPath: String, nCtx: Int, nThreads: Int): Long

    /**
     * 生成：system / user 两条消息交给 GGUF 内嵌对话模板（不支持时回退 ChatML），
     * 关闭 thinking（模板参数 + 末尾 `/no_think` 双保险），采样后返回纯文本。
     */
    external fun nativeGenerate(
        handle: Long,
        system: String,
        user: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float
    ): String

    external fun nativeFree(handle: Long)
}
