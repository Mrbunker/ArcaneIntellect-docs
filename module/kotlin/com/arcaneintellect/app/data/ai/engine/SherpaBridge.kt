package com.arcaneintellect.app.data.ai.engine

/**
 * sherpa-onnx JNI 薄封装（离线语音识别 + VAD）。
 *
 * 原生实现见 `tools/native/jni/sherpa_bridge.cpp`，与 llama.cpp 一起打进
 * `libai_engine.so`。识别在 native 线程里跑：VAD 切段 → SenseVoice / Dolphin
 * 解码 → 通过 [ProgressCallback] 回调进度，最终返回 TSV 段（`startMs\tendMs\ttext` 每行一段）。
 */
object SherpaBridge {

    val available: Boolean get() = LlamaBridge.available

    /** native 回调进度（0..100），用于轮询任务展示 */
    interface ProgressCallback {
        fun onProgress(percent: Int)
    }

    /**
     * @param modelDir 模型目录（含 model.int8.onnx 与 tokens.txt）
     * @param modelType 0 = SenseVoice，1 = Dolphin
     * @param vadPath Silero VAD 模型路径（随包的 assets 解出后传入；为空时跳过 VAD 整段识别）
     * @return TSV 文本（每行 `startMs\tendMs\ttext`）；失败返回以 `ERROR:` 开头的字符串
     */
    external fun nativeTranscribe(
        modelDir: String,
        pcmPath: String,
        modelType: Int,
        vadPath: String,
        callback: ProgressCallback
    ): String

    /** 释放最近一次识别持有的全局引用（取消/结束时调用） */
    external fun nativeCancelTranscribe()
}
