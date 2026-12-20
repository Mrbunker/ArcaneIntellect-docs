package com.arcaneintellect.app.player

import com.arcaneintellect.app.data.model.Track

/** 播放器对外暴露的状态（供迷你播放器与全屏播放器共同消费） */
data class PlayerState(
    val workId: Int = 0,
    /**
     * 作品的 RJ 号（DLsite 作品号，如 `<WORK_ID>`）。
     *
     * 与 [workId] 一起带在状态里，是为了让**文件树与字幕**能用它做本地缓存的键：
     * 冷启动恢复会话后内存里没有作品元数据，只有这个快照，拿不到 RJ 号就只能
     * 退回按 workId 找缓存（可能落空）。详见 `TrackTreeStore`。
     */
    val workSourceId: String? = null,
    val workTitle: String = "",
    val coverUrl: String? = null,
    val tracks: List<Track> = emptyList(),
    val index: Int = -1,
    val isPlaying: Boolean = false,
    val isPrepared: Boolean = false,
    val isBuffering: Boolean = false,
    val durationMs: Int = 0,
    val positionMs: Int = 0,
    /**
     * 已缓冲到的位置（毫秒）。0 = 尚未开始缓冲 / 未知。
     *
     * 由 MediaPlayer 的 OnBufferingUpdateListener 回调写入，供播放页进度条画出
     * "已缓冲"区段：用户一眼就能区分「卡住了」和「还在加载后面」。
     */
    val bufferedMs: Int = 0,
    val error: String? = null,
    /** 睡眠定时器剩余毫秒；0 表示未启用 */
    val sleepTimerRemainingMs: Long = 0L,
    /**
     * 当前播放倍速（0.5–2.0）。
     *
     * 放在状态里是给**系统媒体卡片**用的：`PlaybackState.setPlaybackSpeed`
     * 靠它外推进度，报错的话锁屏进度会与声音对不上。
     */
    val playbackSpeed: Float = 1f
) {
    internal fun preparingTrack(target: Int) = copy(
        index = target, isPrepared = false, isPlaying = false, isBuffering = true,
        positionMs = 0, durationMs = 0, bufferedMs = 0, error = null
    )

    internal val playbackRequested: Boolean get() = isPlaying || isBuffering

    val currentTrack: Track? get() = tracks.getOrNull(index)
    val trackTitle: String get() = currentTrack?.title.orEmpty()
    val hasNext: Boolean get() = index in 0 until tracks.lastIndex
    val hasPrev: Boolean get() = index > 0

    /**
     * 手动「下一首」是否可用。
     *
     * 与 [hasNext] 的区别：三种播放模式**都会绕回**（列表循环回到第一首、
     * 随机挑一首别的），所以只要不止一首就永远可用；[hasNext] 只表示
     * "后面还有"，仍然被系统媒体控件与队列面板用来判断方向。
     */
    val canSkipNext: Boolean get() = tracks.size > 1

    /** 手动「上一首」是否可用，理由同 [canSkipNext] */
    val canSkipPrev: Boolean get() = tracks.size > 1
    val progress: Float
        get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    /** 缓冲进度（0f–1f）；未知时长或尚未缓冲时为 0f */
    val bufferedProgress: Float
        get() = if (durationMs > 0) (bufferedMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val isActive: Boolean get() = tracks.isNotEmpty()
}
