package com.arcaneintellect.app.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

class TabSwipeState internal constructor() {
    internal var offset by mutableFloatStateOf(0f)
    internal var rebound: Job? = null
    val currentOffset: Float get() = offset

    internal suspend fun animateBack() {
        Animatable(offset).animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 420f)) {
            offset = value
        }
    }
}

@Composable
fun rememberTabSwipeState(): TabSwipeState = remember { TabSwipeState() }

fun Modifier.followTabSwipe(state: TabSwipeState): Modifier = graphicsLayer {
    translationX = state.currentOffset
}

/** 详情页文件区用同一份位移驱动跟手效果。 */
fun Modifier.tabSwipe(
    state: TabSwipeState,
    enabled: Boolean = true,
    currentIndex: Int,
    pageCount: Int,
    allowStart: (Offset) -> Boolean = { true },
    onPageChange: (Int) -> Unit
): Modifier = detectTabSwipe(state, enabled, currentIndex, pageCount, allowStart, onPageChange)

/** 顶层页在松手后由 NavHost 播放页面转场。 */
internal fun Modifier.topLevelTabSwipe(
    currentIndex: Int,
    pageCount: Int,
    enabled: Boolean,
    leftInset: Int,
    rightInset: Int,
    onPageChange: (Int) -> Unit
): Modifier = detectTabSwipe(null, enabled, currentIndex, pageCount, { true }, onPageChange, leftInset, rightInset)

private fun Modifier.detectTabSwipe(
    state: TabSwipeState?,
    enabled: Boolean,
    currentIndex: Int,
    pageCount: Int,
    allowStart: (Offset) -> Boolean,
    onPageChange: (Int) -> Unit,
    leftInset: Int = 0,
    rightInset: Int = 0
): Modifier = composed {
    if (!enabled || pageCount < 2 || currentIndex !in 0 until pageCount) return@composed this
    val acceptStart by rememberUpdatedState(allowStart)
    val select by rememberUpdatedState(onPageChange)
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    pointerInput(state, currentIndex, pageCount, leftInset, rightInset, rtl) {
        val threshold = 56.dp.toPx()
        try {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (down.position.x < leftInset || down.position.x >= size.width - rightInset ||
                    !acceptStart(down.position)) return@awaitEachGesture

                var dragging = false
                var released = false
                try {
                    while (true) {
                        // Main pass 从子到父。内层 Pager、滑块或列表已消费的移动直接交还给它。
                        val change = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        val delta = change.position - down.position
                        val step = tabSwipeStep(delta.x, rtl)
                        if (!change.pressed) {
                            released = true
                            if (dragging) {
                                change.consume()
                                val target = currentIndex + step
                                if (abs(delta.x) >= threshold && target in 0 until pageCount) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    select(target)
                                }
                            }
                            break
                        }
                        if (!dragging) {
                            val slop = viewConfiguration.touchSlop
                            if (abs(delta.y) >= slop && abs(delta.y) >= abs(delta.x)) break
                            if (abs(delta.x) <= slop) continue
                            if (state == null && currentIndex + step !in 0 until pageCount) break
                            state?.rebound?.cancel()
                            dragging = true
                        }
                        change.consume()
                        if (state != null) {
                            state.offset = if (currentIndex + step in 0 until pageCount) delta.x else delta.x * 0.35f
                        }
                    }
                } finally {
                    if (dragging && state != null) {
                        if (released && state.offset != 0f) {
                            state.rebound = scope.launch { state.animateBack() }
                        } else {
                            state.offset = 0f
                        }
                    }
                }
            }
        } finally {
            state?.rebound?.cancel()
            if (state != null) state.offset = 0f
        }
    }
}

private fun tabSwipeStep(dx: Float, rtl: Boolean): Int = when {
    dx == 0f -> 0
    (dx < 0f) != rtl -> 1
    else -> -1
}
