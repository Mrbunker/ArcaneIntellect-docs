package com.arcaneintellect.app.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** 位移只由当前拖拽或一个弹簧动画更新。关闭时立即释放返回键，动画结束后才隐藏内容。 */
internal class PlayerOverlayMotion(private val scope: CoroutineScope) {
    private enum class Phase { Hidden, Opening, Open, Dragging, Closing }
    private var phase by mutableStateOf(Phase.Hidden)
    private var animation: Job? = null

    var progress by mutableFloatStateOf(0f)
        private set
    val visible get() = phase != Phase.Hidden
    val handlesBack get() = visible && phase != Phase.Closing
    val canDrag get() = phase == Phase.Open

    fun open() {
        if (phase == Phase.Hidden || phase == Phase.Closing) settle(open = true)
    }

    fun close() {
        if (handlesBack) settle(open = false)
    }

    fun beginDrag(): Boolean {
        if (!canDrag) return false
        phase = Phase.Dragging
        return true
    }

    fun drag(distance: Float, height: Int) {
        if (phase != Phase.Dragging || height <= 0) return
        val fraction = (distance / height).coerceIn(0f, 1f)
        progress = 1f - fraction / (1f + 0.45f * fraction)
    }

    fun finishDrag(dismiss: Boolean) {
        if (phase == Phase.Dragging) settle(open = !dismiss)
    }

    private fun settle(open: Boolean) {
        animation?.cancel()
        phase = if (open) Phase.Opening else Phase.Closing
        animation = scope.launch {
            Animatable(progress).animateTo(
                if (open) 1f else 0f,
                spring(dampingRatio = 1f, stiffness = 380f, visibilityThreshold = 0.0002f)
            ) { progress = value }
            phase = if (open) Phase.Open else Phase.Hidden
        }
    }
}

/** 顶部中央 112 × 48 dp 是下拉热区；其余区域以及已经被子控件消费的手势留给页面。 */
internal fun Modifier.playerPullDown(
    motion: PlayerOverlayMotion,
    enabled: Boolean,
    statusBarTopPx: Int
): Modifier = if (!enabled) this else pointerInput(motion, statusBarTopPx) {
    val flingThreshold = 1200.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (!motion.canDrag || abs(down.position.x - size.width / 2f) > 56.dp.toPx() ||
            down.position.y !in statusBarTopPx.toFloat()..(statusBarTopPx + 48.dp.toPx())) return@awaitEachGesture
        val velocity = VelocityTracker()
        velocity.addPosition(down.uptimeMillis, down.position)
        var dragging = false
        var dismiss = false
        try {
            while (true) {
                val change = awaitPointerEvent().changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                val delta = change.position - down.position
                velocity.addPosition(change.uptimeMillis, change.position)
                if (!change.pressed) {
                    if (dragging) {
                        change.consume()
                        dismiss = delta.y >= size.height * 0.25f ||
                            (delta.y > viewConfiguration.touchSlop && velocity.calculateVelocity().y >= flingThreshold)
                    }
                    break
                }
                if (!dragging) {
                    val slop = viewConfiguration.touchSlop
                    if (delta.y < -slop || (abs(delta.x) >= slop && abs(delta.x) >= delta.y)) break
                    if (delta.y <= slop) continue
                    if (!motion.beginDrag()) break
                    dragging = true
                }
                change.consume()
                motion.drag(delta.y, size.height)
            }
        } finally {
            if (dragging) motion.finishDrag(dismiss)
        }
    }
}
