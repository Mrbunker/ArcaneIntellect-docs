package com.arcaneintellect.app.data.ai;

/**
 * 主进程 ↔ `:ai` 推理进程的 AIDL 接口（设计稿 §3.2）。
 *
 * 只传路径、字符串与基本类型：音频文件由主进程解码成 PCM 写到
 * `cacheDir/ai/pcm/<hash>.pcm`，把路径交给 `:ai` 读取，避免跨进程大数组拷贝。
 * 所有推理在 `:ai` 内串行执行，Binder 线程并发进来也只是排队。
 */
interface IAiEngine {
    /** 原生引擎（libai_engine.so）是否可用；不可用时调用方显示「当前设备不支持」 */
    boolean isAvailable();

    /**
     * 文本生成：首次调用自动加载 modelId（切换模型时先释放旧模型），同步返回输出文本。
     * 失败 / 引擎不可用返回空串（调用方保留原文）。线程安全（内部串行）。
     */
    String generate(String modelId, String system, String user, int maxTokens, int nCtx, float temperature);

    /**
     * 语音识别：异步。pcmPath 为 16kHz / 16bit / mono 原始 PCM（小端）。
     * 返回 jobId（> 0）；失败返回 -1。
     */
    int startTranscribe(String modelId, String pcmPath);

    /**
     * 轮询识别任务，返回 JSON：
     * `{"state":"running|done|error","progress":0..100,"message":"",
     *   "segments":[[startMs,endMs,"text"],...]}`；segments 在 done 后为全量。
     */
    String pollTranscribe(int jobId);

    void cancelTranscribe(int jobId);

    /** 释放指定模型；空串释放全部（内存回收） */
    void release(String modelId);
    /** 分页读取字幕，避免长音频的识别结果超过 Binder 单次传输限制。 */
    String pollTranscribePage(int jobId, int offset);
}
