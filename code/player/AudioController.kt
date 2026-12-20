package com.arcaneintellect.app.player

import com.arcaneintellect.app.data.diag.HttpLog
import com.arcaneintellect.app.data.prefs.AppPrefs
import com.arcaneintellect.app.data.prefs.PlaybackSessionStore
import com.arcaneintellect.app.data.audio.LocalAudioProxy
import com.arcaneintellect.app.data.audio.TrackCacheLedger
import com.arcaneintellect.app.data.audio.AudioCacheStore
import com.arcaneintellect.app.data.download.DownloadSources
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import com.arcaneintellect.app.data.model.Track
import com.arcaneintellect.app.data.model.Work
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 播放内核（`android.media.MediaPlayer` 封装）——**音频专用**。
 *
 * ## 关于"零新增依赖"这条约定
 *
 * 原先的说明是"本工程刻意保持零新增依赖（离线可构建）“。这条约定**已经**
 * 因为视频播放被打破过一次：详情页文件树里的 `.mp4` 实测是**真视频**
 * （单个可达 1.8GB、码率 4.5Mbps），必须流式播放，所以引入了 Media3
 * （见 `ui/component/viewer/VideoPlayerDialog`）。
 *
 * 但**音频内核刻意没有跟着改**，理由：
 *  - MediaPlayer 已能满足音声这类「顺序播放 + 后台播放 + 跳转」的全部诉求
 *  - 音频是主场景、播放极其频繁，换内核的回归风险远大于收益
 *  - 两者互不干扰：本类只服务音频，视频走 Media3，各自独立
 *
 * 所以现在是"一处例外"，而不是"约定作废"。后续若要继续加依赖，
 * 应当按同样的标准衡量：**这个能力是否真的无法用平台自带的部件做到**。
 *
 * 说明：MediaPlayer 的流地址直接交给播放器内核，**不走我们在 API 层配置的 HTTP 代理**；
 * 若 <API_HOST> 的媒体域名不可达，需要系统级代理（如 Clash 的 TUN/全局模式）。
 */
object AudioController {

    /** 睡眠定时结束时淡出的总时长 */
    private const val SLEEP_FADE_MS = 6_000L

    /**
     * 暂停淡出的总时长。
     *
     * 400ms 是"听得出渐弱、但不至于让暂停感觉拖沓"的折中：再短（<200ms）在 ASMR
     * 这种安静素材上仍像一刀切断，再长（>700ms）会让人以为没按到。
     */
    private const val PAUSE_FADE_MS = 400L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: MediaPlayer? = null
    private var ticker: Job? = null
    private var sleepJob: Job? = null
    /**
     * "定时到点了，但这一首还没放完" —— 等当前轨自然结束后暂停，不续下一轨。
     *
     * 只在 [AppPrefs.sleepUntilTrackEnd] 打开时会被置起（见 [setSleepTimer]）。
     */
    private var stopAfterTrack = false
    private val volume = PlaybackVolume(scope) { gain ->
        player?.let { runCatching { it.setVolume(gain, gain) } }
    }
    /**
     * 定时到点时置起：这一首放完再停，并且**在最后几秒淡出**。
     *
     * 只由 [stopAfterTrack] 为 true 且用户开了 [AppPrefs.sleepFadeOut] 时置真，
     * 消费点在 ticker 里（见 [maybeFadeBeforeTrackEnd]）。
     */
    private var fadeAtTrackEnd = false
    /** 随机播放用；偏移量交给 PlayQueuePolicy 折算，便于单测 */
    private val random = java.util.Random()
    /** 上次写播放快照的时间（uptimeMillis），避免每 500ms tick 都写盘 */
    private var lastPersistAt = 0L

    /** 应用上下文（`init` 时记下），供前台服务、音频焦点、唤醒锁使用 */
    private var appContext: Context? = null
    private var focus: AudioFocusCoordinator? = null

    /**
     * 音频缓存：存储层 + 本地代理（"边播边缓存"的实现，见 LocalAudioProxy）。
     *
     * 对外可见是为了让「设置 → 数据设置」能显示占用、改上限、手动清理 ——
     * 缓存状态的唯一来源是这里，不该在设置页另开一份。
     */
    val cacheStore = AudioCacheStore()
    private val proxy = LocalAudioProxy(cacheStore)

    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    fun init(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext
        cacheStore.init(app.cacheDir)
        runCatching { proxy.start() }.onFailure { HttpLog.error("音频代理启动失败：${it.message}") }
        appContext = app
    }

    /**
     * 冷启动时恢复上次退出前的播放会话。
     *
     * 只恢复展示与位置，不自动播放；用户点播放时才按 [PlayerState.positionMs] 继续。
     */
    fun restoreSession() {
        if (_state.value.isActive) return
        val saved = PlaybackSessionStore.load() ?: return
        _state.value = PlayerState(
            workId = saved.workId,
            workSourceId = saved.workSourceId,
            workTitle = saved.workTitle,
            coverUrl = saved.coverUrl,
            tracks = saved.tracks,
            index = saved.index,
            isPlaying = false,
            isPrepared = false,
            isBuffering = false,
            durationMs = saved.durationMs,
            positionMs = saved.positionMs
        )
    }

    /** 主动写一次快照（Activity onStop / 用户暂停、拖动进度时调用） */
    fun persistSession(synchronous: Boolean = false) {
        val s = _state.value
        if (!s.isActive || s.workId <= 0) return
        PlaybackSessionStore.save(s, synchronous = synchronous)
        lastPersistAt = SystemClock.uptimeMillis()
    }

    /**
     * 把上游地址换成"经过本地代理"的地址，从而获得边播边缓存。
     *
     * 失败时**回退到直连**：代理只是优化，不该成为播放的必要条件 ——
     * 端口占用、回环被限制等情况下必须还能正常听。
     */
    private fun playbackUrlFor(upstreamUrl: String): String {
        if (!proxy.isRunning) return upstreamUrl
        return runCatching { proxy.localUrlFor(upstreamUrl) }
            .getOrElse {
                HttpLog.error("生成本地代理地址失败，回退直连：${it.message}")
                upstreamUrl
            }
    }

    /**
     * 只把作品装进播放器状态，**不开始播放**。
     *
     * 用于「进入作品自动播放」关闭时点作品卡：播放页照样展开、封面 / 作品信息 /
     * 文件树都有内容，用户点播放键才开始出声。状态里 tracks 非空即 [PlayerState.isActive]，
     * 所以覆盖层能正常展开；但 [isPlaying] / [isPrepared] 保持 false，不占用音频焦点。
     */
    fun prepareWork(work: Work, coverUrl: String?, tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        // ⚠️ 只换状态、不停内核是灾难：上一部作品仍在出声，迷你播放栏却已经
        // 显示新作品 —— "播放的和播放栏展示的不是同一个"。关掉自动播放时
        // 这是主路径，必须先彻底停掉旧声音（含焦点、前台服务与定时器），
        // 再把新作品装进状态，等用户点播放键才出声。
        haltPlayback()
        _state.value = PlayerState(
            workId = work.id,
            workSourceId = work.sourceId,
            workTitle = work.title,
            coverUrl = coverUrl,
            tracks = tracks,
            index = startIndex.coerceIn(0, tracks.lastIndex)
        )
        persistSession()
    }

    /**
     * 播放整部作品。
     *
     * [tracks] 由调用方给出 —— 详情页会先把文件树按「音质分支」拆开
     * （mp3 / wav / 全部…），只把选中的那条分支交给播放器，
     * 避免同一段音声的 mp3 与 wav 版本被混在一起连播。
     */
    fun playWork(work: Work, coverUrl: String?, tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) {
            _state.value = _state.value.copy(error = "这部作品没有可播放的音轨")
            return
        }
        // 换整部作品 = 一次全新的收听意图，清掉上一轮定时留下的"等这首放完"待办
        stopAfterTrack = false
        startCurrent(PlayerState(
            workId = work.id,
            workSourceId = work.sourceId,
            workTitle = work.title,
            coverUrl = coverUrl,
            tracks = tracks,
            index = startIndex.coerceIn(0, tracks.lastIndex)
        ))
    }

    fun playTrackAt(index: Int) {
        val s = _state.value
        if (index in s.tracks.indices) startCurrent(s.preparingTrack(index))
    }

    /**
     * 播放 / 暂停的开关。
     *
     * 真正的实现拆在 [pause] 与 [resume] 里：系统媒体控件（通知、锁屏、耳机线控、
     * 蓝牙）需要的是"明确暂停"和"明确播放"两个动作，而不是"切换"—— 用切换的话，
     * 系统连点两次会得到相反的状态。
     */
    fun togglePlayPause() {
        if (_state.value.playbackRequested) pause() else resume()
    }

    /** 暂停（界面、通知、锁屏、焦点丢失都走这里） */
    fun pause() {
        pauseInternal(fromFocusLoss = false)
    }

    /** 播放 / 从暂停恢复（界面、通知、锁屏、焦点恢复都走这里） */
    fun resume() {
        val s = _state.value
        // 暂停淡出还没走完就点播放 = 反悔：撤掉淡出，接着放
        //
        // 必须在这里拦：淡出期间 isPlaying 仍是 true，走到下面那句
        // `if (s.isPlaying) return` 会直接返回，然后 400ms 后照样暂停 ——
        // 用户点了播放却停下来，是最难解释的那种 bug。
        if (volume.fadingToPause) {
            volume.cancelFade()
            return
        }
        if (s.isPlaying) return
        if (!s.isPrepared) {
            // 冷启动恢复会话后还没 prepare：这就是"点播放，从上次的位置继续"
            if (s.isBuffering) return
            if (s.tracks.isNotEmpty()) {
                startCurrent(s)
            }
            return
        }
        val p = player ?: return
        // 用户主动点播放 = 不想睡了：把没走完的淡出撤掉
        volume.cancelFade()
        ensureFocus()?.request()
        // 服务可能已被系统回收（暂停态不是前台服务），从通知/锁屏续播时要重新拉起
        appContext?.let { PlaybackService.start(it) }
        try {
            p.start()
        } catch (e: IllegalStateException) {
            failPlayback("无法继续播放：${e.message}")
            return
        }
        volume.apply()
        _state.value = _state.value.copy(isPlaying = true)
        applySpeed(AppPrefs.playbackSpeed.value)
        startTicker()
        persistSession()
    }

    /**
     * @param fromFocusLoss 焦点丢失导致的暂停。此时**不能**让出焦点 ——
     *   让出之后的焦点恢复事件就收不到了，"临时丢失（导航播报）结束后自动续播"会失效。
     * @param fade 是否允许先淡出再暂停（见 [AppPrefs.pauseFadeOut]）。淡出链路自己
     *   收尾时传 false，否则会再起一次淡出、无限递归。
     */
    private fun pauseInternal(fromFocusLoss: Boolean, fade: Boolean = true) {
        val s = _state.value
        // 正在播 + 用户开了淡出 + 没有别的淡出在跑 → 先降音量，降完再真的停
        if (fade && s.isPlaying && AppPrefs.pauseFadeOut.value && !volume.fadingToPause) {
            volume.fadeOut(PAUSE_FADE_MS, forUserPause = true) {
                pauseInternal(fromFocusLoss, fade = false)
            }
            return
        }
        if (s.isBuffering && !s.isPrepared) discardPlayer()
        else if (s.isPlaying) player?.let { runCatching { it.pause() } }
        volume.cancelFade()
        stopTicker()
        _state.value = s.copy(isPlaying = false, isBuffering = false)
        if (!fromFocusLoss) ensureFocus()?.abandon()
        persistSession()
    }

    fun next() {
        val s = _state.value
        val target = PlayQueuePolicy.manualNextIndex(
            mode = AppPrefs.playMode.value,
            index = s.index,
            size = s.tracks.size,
            randomOffset = random.nextInt(Int.MAX_VALUE)
        )
        if (target >= 0) playTrackAt(target)
    }

    fun prev() {
        val s = _state.value
        val target = PlayQueuePolicy.manualPrevIndex(
            mode = AppPrefs.playMode.value,
            index = s.index,
            size = s.tracks.size,
            randomOffset = random.nextInt(Int.MAX_VALUE)
        )
        if (target >= 0) playTrackAt(target) else seekTo(0)
    }

    fun seekTo(positionMs: Int) {
        val s = _state.value
        val clamped = positionMs.coerceIn(0, s.durationMs.coerceAtLeast(0))
        if (!s.isPrepared) {
            // 冷启动恢复后还没 prepare：允许先拖动进度，点播放时从这个位置开始。
            _state.value = s.copy(positionMs = clamped, bufferedMs = clamped)
            persistSession()
            return
        }
        val p = player ?: return
        p.seekTo(clamped)
        // 缓冲位置是「绝对时间轴上的点」：seek 后旧值已经失效（往回跳时它甚至会
        // 跑到播放进度前面），必须先重置到目标位置，等内核的新缓冲回调覆盖。
        // 否则拖动瞬间会画出一段与真实缓冲无关的浅色条，看起来像"缓冲条错乱"。
        _state.value = s.copy(positionMs = clamped, bufferedMs = clamped)
        persistSession()
    }

    fun seekToFraction(fraction: Float) {
        val s = _state.value
        if (s.durationMs <= 0) return
        seekTo((s.durationMs * fraction.coerceIn(0f, 1f)).toInt())
    }

    /** 快进 / 快退（秒） */
    fun skipBy(seconds: Int) {
        val s = _state.value
        seekTo(s.positionMs + seconds * 1000)
    }

    fun setGain(value: Float) {
        volume.setGain(value)
    }

    /**
     * 设置播放速度并**落盘**（0.5×–2.0×）。
     *
     * 拖动滑杆的过程中不要调这个 —— 每一帧都写一次 SharedPreferences 是浪费，
     * 中途用 [previewPlaybackSpeed]，松手时再调这里。
     */
    fun setPlaybackSpeed(speed: Float) {
        AppPrefs.setPlaybackSpeed(speed)
        applySpeed(AppPrefs.playbackSpeed.value)
    }

    /** 只改当前内核的速度，不落盘（滑杆拖动中用） */
    fun previewPlaybackSpeed(speed: Float) {
        applySpeed(speed)
    }

    /**
     * 把速度套到内核上。
     *
     * 用 `PlaybackParams()` 新建而不是读 `player.playbackParams` —— 后者在
     * 未 prepare 时会抛 `IllegalStateException`，我们这里是"能套就套、不能就等
     * prepare 完成后再套"，不该因为时序问题炸掉。
     *
     * `setPitch(1f)`：**保持音高**。变速不变调对耳语素材很关键，
     * 不然 0.75× 会听成低沉的老头。
     */
    private fun applySpeed(speed: Float) {
        val p = player ?: return
        // 在 Paused 状态设置非零 PlaybackParams 会让 Android 自动开始播放。
        if (!_state.value.isPlaying) return
        val v = speed.coerceIn(AppPrefs.MIN_PLAYBACK_SPEED, AppPrefs.MAX_PLAYBACK_SPEED)
        val actualSpeed = runCatching {
            p.playbackParams = PlaybackParams().setSpeed(v).setPitch(1f)
            v
        }.getOrElse {
            // 个别解码器不支持变速：降级成原速，不要打断播放
            HttpLog.error("设置播放速度失败：${it.message}")
            _state.value.playbackSpeed
        }
        // 报给系统媒体卡片的是"实际生效的速度"，所以放在设置成功之后写；
        // 失败时退回 1f，锁屏进度才不会按错误倍速外推。
        _state.value = _state.value.copy(playbackSpeed = actualSpeed)
    }

    /** 在当前进度上快进 / 快退，供播放器两侧的 "+30s" "−5s" 使用 */
    fun skipForward(seconds: Int) = skipBy(seconds)

    fun skipBack(seconds: Int) = skipBy(-seconds)

    /** 睡眠定时器：到点自动暂停（可选淡出、可选"等这首放完"） */
    fun setSleepTimer(minutes: Int) {
        sleepJob?.cancel()
        // 重新设定 / 取消定时都清掉上一轮留下的淡出与"等这首放完"待办，
        // 否则旧待办会掐掉刚设好的新定时。
        stopAfterTrack = false
        fadeAtTrackEnd = false
        volume.cancelFade()
        if (minutes <= 0) {
            _state.value = _state.value.copy(sleepTimerRemainingMs = 0L)
            return
        }
        sleepJob = scope.launch {
            var remaining = minutes * 60_000L
            while (remaining > 0) {
                _state.value = _state.value.copy(sleepTimerRemainingMs = remaining)
                delay(1_000)
                remaining -= 1_000
            }
            _state.value = _state.value.copy(sleepTimerRemainingMs = 0L)
            val fade = AppPrefs.sleepFadeOut.value
            val playing = _state.value.isPlaying
            when {
                // ① 到点但还在放，且用户要"等这首放完"：把淡出交给这一首的最后几秒，
                //    免得刚过点就提前静音、也免得放完时突然断掉
                AppPrefs.sleepUntilTrackEnd.value && playing -> {
                    stopAfterTrack = true
                    fadeAtTrackEnd = fade
                }
                // ② 要淡出：立刻开始，淡完暂停
                fade && playing -> volume.fadeOut(SLEEP_FADE_MS) {
                    pauseInternal(fromFocusLoss = false, fade = false)
                }
                // ③ 不淡出：直接暂停（用户明确关掉了睡眠淡出，别自作主张再来 0.4 秒）
                else -> pauseInternal(fromFocusLoss = false, fade = false)
            }
            persistSession()
        }
    }

    /** 停止并清空（退出播放页 / 切换作品时调用） */
    fun stop() {
        haltPlayback()
        PlaybackSessionStore.clear()
        _state.value = PlayerState()
    }

    fun release() {
        stop()
        proxy.stop()
        appContext = null
        focus = null
    }

    // ─────────────────────────── 内部实现 ───────────────────────────

    /**
     * 停掉内核侧的一切，但**不碰 [PlayerState]**。
     *
     * `stop()` 会在它之后清空状态与落盘会话；`prepareWork()` 会在它之后
     * 装入新作品。两条路径共用这一份，避免"界面换了作品、旧声音还在"。
     */
    private fun haltPlayback() {
        discardPlayer()
        TrackCacheLedger.clear()
        sleepJob?.cancel()
        sleepJob = null
        stopAfterTrack = false
        fadeAtTrackEnd = false
        volume.cancelFade()
        ensureFocus()?.abandon()
        appContext?.let { PlaybackService.stop(it) }
    }

    private fun discardPlayer() {
        stopTicker()
        val old = player
        player = null
        old?.release()
    }

    private fun failPlayback(message: String) {
        discardPlayer()
        volume.cancelFade()
        ensureFocus()?.abandon()
        _state.value = _state.value.copy(
            isPlaying = false, isPrepared = false, isBuffering = false, error = message
        )
        HttpLog.error(message)
        persistSession()
    }

    private fun startCurrent(selection: PlayerState, direct: Boolean = false) {
        val track = selection.currentTrack ?: return
        discardPlayer()
        volume.cancelFade()
        _state.value = selection.copy(isPrepared = false, isPlaying = false, isBuffering = true, error = null)
        persistSession()
        val context = appContext
        if (context == null) {
            failPlayback("播放器尚未初始化")
            return
        }
        try {
            val url = track.mediaStreamUrl.orEmpty()
            val source = PlaybackSource.resolve(
                downloaded = runCatching { DownloadSources.localFileFor(selection.workId, track.path) }.getOrNull(),
                url = url,
                completeCache = { cacheStore.completeFile(AudioCacheStore.idFor(it)) },
                streamingUrl = { if (direct) it else playbackUrlFor(it) }
            )
            if (source == null) {
                failPlayback("该音轨没有可用的播放地址（可能需要登录或更换主机）")
                return
            }
            ensureFocus()?.request()
            PlaybackService.start(context)
            val p = MediaPlayer()
            player = p
            p.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            runCatching { p.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK) }
            TrackCacheLedger.startFor(AudioCacheStore.idFor(url.ifBlank { track.path }),
                AppPrefs.perTrackCacheLimitMb.value.toLong() * 1024L * 1024L)
            HttpLog.request("开始播放：${track.title}  地址=${source.description}")
            if (source.address.startsWith("content://", ignoreCase = true)) {
                p.setDataSource(context, Uri.parse(source.address))
            } else {
                p.setDataSource(source.address)
            }
            listen(p, source)
            p.prepareAsync()
        } catch (e: Exception) {
            failPlayback("无法打开音频流：${e.message ?: "未知错误"}")
        }
    }

    private fun listen(p: MediaPlayer, source: PlaybackSource) {
        p.setOnBufferingUpdateListener { _, percent ->
            if (p !== player) return@setOnBufferingUpdateListener
            val cur = _state.value
            val dur = cur.durationMs
            val ms = if (dur > 0) {
                (percent.coerceIn(0, 100).toLong() * dur / 100L).toInt().coerceAtMost(dur)
            } else {
                0
            }
            // 缓冲只能向前推进：seek / 换曲时我们已经主动把 bufferedMs 重置到目标位置，
            // 此时若内核迟到的旧回调报告一个更小的百分比，直接忽略——
            // 否则缓冲条会"倒退"到旧位置，看起来就像进度条自己回跳了。
            if (ms > cur.bufferedMs) _state.value = cur.copy(bufferedMs = ms)
        }
        p.setOnPreparedListener { mp ->
            if (mp !== player) return@setOnPreparedListener
            val duration = mp.duration.coerceAtLeast(0)
            // 用「当前 state 的位置」而不是调用 startCurrent 时的旧值：
            // 冷启动恢复后用户可能在 prepare 完成前先拖了进度条。
            val start = if (duration > 0) {
                _state.value.positionMs.coerceAtMost(duration)
            } else {
                0
            }
            if (start > 0) runCatching { mp.seekTo(start) }
            volume.apply()
            try {
                mp.start()
            } catch (e: IllegalStateException) {
                failPlayback("无法开始播放：${e.message}")
                return@setOnPreparedListener
            }
            _state.value = _state.value.copy(
                isPrepared = true,
                playbackSpeed = 1f,
                isBuffering = false,
                isPlaying = true,
                durationMs = duration,
                positionMs = start,
                bufferedMs = 0,
                error = null
            )
            // 速度是持久化设置：换曲、冷启动恢复之后都要重新套一遍
            applySpeed(AppPrefs.playbackSpeed.value)
            startTicker()
            persistSession()
        }
        p.setOnCompletionListener {
            if (p !== player) return@setOnCompletionListener
            val cur = _state.value
            // 上一首的淡出绝不能带到下一首：先还原音量再决定去处
            volume.cancelFade()
            if (stopAfterTrack) {
                // 定时到点后的"自然收尾"：停在这里，不续下一轨
                stopAfterTrack = false
                fadeAtTrackEnd = false
                finishPlayback(cur)
            } else {
                val target = PlayQueuePolicy.completionIndex(
                    mode = AppPrefs.playMode.value,
                    index = cur.index,
                    size = cur.tracks.size,
                    autoNext = AppPrefs.autoNext.value,
                    randomOffset = random.nextInt(Int.MAX_VALUE)
                )
                if (target >= 0) playTrackAt(target) else finishPlayback(cur)
            }
        }
        p.setOnErrorListener { _, what, extra ->
            if (p !== player) return@setOnErrorListener true
            if (source.proxied && extra in setOf(MediaPlayer.MEDIA_ERROR_IO, MediaPlayer.MEDIA_ERROR_TIMED_OUT)) {
                HttpLog.error("代理播放失败（$what/$extra），直连重试当前曲目")
                startCurrent(_state.value, direct = true)
            } else {
                failPlayback("播放失败（$what/$extra，${source.description}）")
            }
            true
        }
    }

    /**
     * 在这一首的**最后几秒**开始淡出 —— 供"定时到点 + 等这首放完"使用。
     *
     * 之所以放在 ticker 里判断：位置本来就在轮询，顺带比较一下剩余时长
     * 的成本可以忽略；换成别的手段（延迟到"预计结束时间 - 4s"再触发）
     * 会在用户拖动进度条之后算错。
     */
    private fun maybeFadeBeforeTrackEnd(positionMs: Int, durationMs: Int) {
        if (!fadeAtTrackEnd) return
        if (durationMs <= 0) return
        if (volume.fading) return
        val remain = durationMs - positionMs
        if (remain in 1..SLEEP_FADE_MS) {
            volume.fadeOut(remain.toLong())
        }
    }

    /** 一首放完就停在这里（播完即停 / 队列末尾 / 定时收尾共用的收尾动作） */
    private fun finishPlayback(cur: PlayerState) {
        stopTicker()
        _state.value = cur.copy(isPlaying = false, positionMs = cur.durationMs)
        persistSession()
    }

    /** 音频焦点协调器：懒建，因为要等 `init` 拿到 Context */
    private fun ensureFocus(): AudioFocusCoordinator? {
        focus?.let { return it }
        val ctx = appContext ?: return null
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return null
        return AudioFocusCoordinator(
            audioManager = audioManager,
            onPause = { pauseInternal(fromFocusLoss = true) },
            onResume = { resume() },
            onDuck = volume::setDucked
        ).also { focus = it }
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (true) {
                val p = player ?: break
                val s = _state.value
                if (s.isPrepared) {
                    val pos = runCatching { p.currentPosition }.getOrDefault(s.positionMs)
                    val dur = runCatching { p.duration }.getOrDefault(s.durationMs)
                    _state.value = s.copy(
                        positionMs = pos,
                        durationMs = if (dur > 0) dur else s.durationMs
                    )
                    maybeFadeBeforeTrackEnd(pos, if (dur > 0) dur else s.durationMs)
                    // 播放中每 2 秒落一次快照；被杀进程也能最多丢 2 秒。
                    if (SystemClock.uptimeMillis() - lastPersistAt >= 2_000L) {
                        persistSession()
                    }
                }
                delay(500)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }
}
