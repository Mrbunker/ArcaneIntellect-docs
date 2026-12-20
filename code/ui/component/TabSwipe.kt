package com.arcaneintellect.app.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalDragOrCancellation
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Tab 横滑切换的**统一手势阈值**：手指水平位移超过它才算一次切页。
 */
private val TabSwipeThreshold = 56.dp

/** 边界阻尼：已经在第一页还往右滑 / 最后一页还往左滑时，只跟 35% 的位移。 */
private const val EDGE_DAMPING = 0.35f

/**
 * Tab 滑动的共享状态：把手指位移实时写进 [currentOffset]，由内容层用
 * [Modifier.followTabSwipe] 读取，实现**跟手**而不是"松手才跳"。
 *
 * 位移用 `mutableFloatStateOf` 而不是 `Animatable`：`awaitEachGesture` 是受限
 * 协程作用域，不能在其中调用外部对象的 suspend 方法（snapTo）。写成 State 后
 * 拖动帧里直接赋值即可，`graphicsLayer` 的 lambda 读它会随帧更新且不会重组整页。
 * 回弹动画由单独的协程驱动，通过 [animateBack] 把值写回同一个 State。
 */
class TabSwipeState internal constructor() {
    internal var offset by mutableFloatStateOf(0f)

    /** 当前内容层应该平移的像素值（供调试 / 自定义视觉使用）。 */
    val currentOffset: Float get() = offset

    /** 松手回弹：协程里跑 spring，逐帧写回 State。Animatable 会取消上一段未完动画。 */
    internal suspend fun animateBack() {
        Animatable(offset).animateTo(
            targetValue = 0f,
            animationSpec = spring(dampingRatio = 0.8f, stiffness = 420f, visibilityThreshold = 0.5f)
        ) { offset = value }
    }
}

@Composable
fun rememberTabSwipeState(): TabSwipeState = remember { TabSwipeState() }

/** 把内容层绑到手势位移上 —— 手指往哪滑，页面就实时跟到哪。 */
fun Modifier.followTabSwipe(state: TabSwipeState): Modifier = graphicsLayer {
    translationX = state.currentOffset
}

/**
 * 给任意**页内** Tab 挂上"左右滑动切换页签"的手势（跟手版）。
 *
 * ⚠️ 应用底栏主 Tab 与首页 / 收藏页（已改用官方 HorizontalPager）不接入本手势。
 * 本手势只服务**详情页文件区**：它嵌在整页 LazyColumn 里、内容本身是列表项，
 * 无法套有界高度的 Pager，因此用这份修好的共享手势。
 *
 * 跟手原理：
 *  - 拖动时把累计位移直接写进 [TabSwipeState.offset]（无协程、无竞态），内容层
 *    通过 [Modifier.followTabSwipe] 同帧平移；
 *  - 松手后先回调 `onPageChange` 切页，再回弹到 0 —— 新页顺势滑入；
 *  - 到边界用 [EDGE_DAMPING] 阻尼，既有橡皮筋手感也不会误切页。
 *
 * 手势用 `PointerEventPass.Initial` 抢在父级滚动容器（LazyColumn）之前拿事件 ——
 * 详情页文件区嵌在 LazyColumn 里，用默认的 Main pass 会被父级纵向滚动抢走。
 *
 * 修复点（相比旧版）：
 *  - 拖动帧直接写 State，不再 `scope.launch { snapTo }` —— 旧写法每次 move 排一个
 *    协程，乱序写同一个 Animatable，快速滑动会跳、回弹被后续协程覆盖；
 *  - 用 `mutableFloatStateOf` 规避受限协程作用域无法调外部 suspend 的限制。
 *
 * @param state 由 [rememberTabSwipeState] 创建，内容层要用它的 followTabSwipe。
 * @param enabled 是否启用。
 * @param currentIndex 当前页签下标。
 * @param pageCount 页签总数。
 * @param allowStart 手势起点过滤。返回 false 则完全不启动（留给父级/其它组件）。
 * @param onPageChange 切页回调，参数是目标下标。
 */
fun Modifier.tabSwipe(
    state: TabSwipeState,
    enabled: Boolean = true,
    currentIndex: Int,
    pageCount: Int,
    allowStart: (Offset) -> Boolean = { true },
    onPageChange: (Int) -> Unit
): Modifier = composed {
    if (!enabled || pageCount < 2) return@composed this

    val density = LocalDensity.current
    val thresholdPx = with(density) { TabSwipeThreshold.toPx() }
    val haptic = LocalHapticFeedback.current
    val currentOnChange by rememberUpdatedState(onPageChange)
    val currentAllowStart by rememberUpdatedState(allowStart)
    val scope = rememberCoroutineScope()

    pointerInput(currentIndex, pageCount) {
        awaitEachGesture {
            // Initial pass：先于父级 LazyColumn 的滚动检测拿到 down 事件
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!currentAllowStart(down.position)) return@awaitEachGesture

            var totalDrag = 0f
            var lastX = down.position.x
            // 等水平 touch slop；若用户先纵向滑动则返回 null，手势交给父级 LazyColumn
            val slop = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                change.consume()
                // 位移统一在下面用 position 差计算，这里不累加
            } ?: return@awaitEachGesture

            var current: PointerInputChange? = slop
            while (current != null) {
                val dx = current.position.x - lastX
                lastX = current.position.x
                totalDrag += dx
                val atStartEdge = currentIndex == 0 && totalDrag > 0f
                val atEndEdge = currentIndex == pageCount - 1 && totalDrag < 0f
                val damped = if (atStartEdge || atEndEdge) totalDrag * EDGE_DAMPING else totalDrag
                // 实时跟手：拖动帧直接写 State，无协程、无竞态
                state.offset = damped

                current = awaitHorizontalDragOrCancellation(current.id)
            }

            val target = when {
                totalDrag <= -thresholdPx -> currentIndex + 1
                totalDrag >= thresholdPx -> currentIndex - 1
                else -> currentIndex
            }
            if (target in 0 until pageCount && target != currentIndex) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                currentOnChange(target)
            }
            // 回弹只在这里起一次协程；Animatable 会取消上一段未完的动画，
            // 因此下一次手势的位移写入不会被旧回弹拖回去。
            if (kotlin.math.abs(state.offset) > 0.5f) {
                scope.launch { state.animateBack() }
            }
        }
    }
}
