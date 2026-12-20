package com.arcaneintellect.app.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 用户增益、焦点压低与淡出共用一个输出。切换曲目前取消动画，防止它操作下一首。 */
internal class PlaybackVolume(
    private val scope: CoroutineScope,
    private val setVolume: (Float) -> Unit
) {
    private var gain = 1f
    private var duck = 1f
    private var fade = 1f
    private var animation: Job? = null
    var fadingToPause = false
        private set

    val fading: Boolean get() = animation?.isActive == true

    fun setGain(value: Float) {
        gain = value.coerceIn(0f, 2f)
        apply()
    }

    fun setDucked(ducked: Boolean) {
        duck = if (ducked) 0.2f else 1f
        apply()
    }

    fun apply() = setVolume(gain * duck * fade)

    fun fadeOut(durationMs: Long, forUserPause: Boolean = false, onEnd: () -> Unit = {}) {
        animation?.cancel()
        fadingToPause = forUserPause
        val from = fade
        animation = scope.launch {
            var elapsed = 0L
            while (elapsed < durationMs) {
                val step = minOf(100L, durationMs - elapsed)
                delay(step)
                elapsed += step
                fade = from * (1f - elapsed.toFloat() / durationMs)
                apply()
            }
            animation = null
            fadingToPause = false
            onEnd()
        }
    }

    fun cancelFade() {
        animation?.cancel()
        animation = null
        fadingToPause = false
        if (fade != 1f) {
            fade = 1f
            apply()
        }
    }
}
