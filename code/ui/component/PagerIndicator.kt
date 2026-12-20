package com.arcaneintellect.app.ui.component

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 图片/封面轮播的进度点 —— **小红书同款省略策略**。
 *
 * ## 为什么自己画，而不是引入 Accompanist
 *
 * 滑动本身用官方 `HorizontalPager`（即 swiper）。指示器方面，
 * Accompanist 的 `pager-indicators` **早已废弃**，Compose 官方在
 * `HorizontalPager` 的开发者文档里明确给出的示例就是 `Row + repeat` 画圆点 ——
 * 这是官方推荐写法，不需要任何新依赖，也就不会和本项目较新的 BOM 冲突。
 *
 * ## 省略策略（对齐小红书）
 *
 * - 视窗只露出 **5 个点**的宽度，全部点都渲染，靠平滑滚动把视窗移到当前页；
 * - 前部 / 尾部时视窗贴合边界（不会留空位），中部时当前页居中；
 * - 缩小规则（来自小红书实现的判断条件，见 [isSmallPagerDot]）：
 *   - 当前页 < 3：`index >= 4` 的点缩小；
 *   - 中部（3 ≤ 当前页 < 总数-3）：`|index - 当前页| >= 2` 的点缩小；
 *   - 当前页 ≥ 总数-3：`index <= 总数-5` 的点缩小；
 * - 当前页始终是 8dp 高亮大点，其余正常 6dp，缩小点 4dp + 更低透明度；
 *   视窗高 12dp（不是 8dp），给 8dp 点与阴影留空间，避免被 clipToBounds 裁掉。
 *
 * 窗口起点、居中偏移、缩小判定都抽成了纯函数（同文件下方），
 * 便于用 JUnit 穷举页数/页码验证边界，不依赖 Compose UI 测试环境。
 *
 * [consumeClicks] 为真时消费点击：用于全屏查看器，点进度点不该穿透到「点空白退出」。
 * 详情页封面轮播与全屏图片查看器共用这一个组件。
 */
@Composable
fun PagerIndicator(
    currentPage: Int,
    pageCount: Int,
    modifier: Modifier = Modifier,
    consumeClicks: Boolean = false
) {
    if (pageCount <= 1) return

    val density = LocalDensity.current
    val slotPx = with(density) { DOT_SLOT.toPx() }
    // 视窗起点与居中偏移由纯函数计算（小红书规则 + 页数不足 5 时居中）。
    val start = pagerIndicatorWindowStart(currentPage, pageCount)
    val targetOffset = (pagerIndicatorCenterOffsetSlots(pageCount) - start) * slotPx
    // 平滑滚动：切换图片时指示器整体滑动，而不是窗口瞬间跳一格。
    val animatedOffset by animateFloatAsState(
        targetValue = targetOffset,
        animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
        label = "pager_dots_scroll"
    )
    // 消费点击但不画水波纹：查看器里点进度点只是防穿透，不该出现一块方形涟漪。
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .padding(bottom = 20.dp)
            .width(DOT_SLOT * MAX_DOTS)
            .height(DOT_SIZE)
            .clipToBounds()
            .then(
                if (consumeClicks) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null
                    ) { }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
            modifier = Modifier.offset { IntOffset(animatedOffset.roundToInt(), 0) },
            verticalAlignment = Alignment.CenterVertically
        ) {
            repeat(pageCount) { index ->
                val selected = index == currentPage
                val small = isSmallPagerDot(index, currentPage, pageCount)
                // 每个点占固定 slot，保证滚动时点距均匀、视窗裁剪准确。
                Box(
                    modifier = Modifier
                        .width(DOT_SLOT)
                        .height(DOT_SIZE),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(
                                when {
                                    selected -> 8.dp
                                    small -> 4.dp
                                    else -> 6.dp
                                }
                            )
                            .shadow(2.dp, CircleShape)
                            .clip(CircleShape)
                            .background(
                                Color.White.copy(
                                    alpha = when {
                                        selected -> 0.95f
                                        small -> 0.35f
                                        else -> 0.6f
                                    }
                                )
                            )
                    )
                }
            }
        }
    }
}

// ─────────────────────── 小红书进度点纯逻辑（可单测） ───────────────────────

/**
 * 视窗起点（当前页尽量居中，靠近首尾时贴边）。
 *
 * 规则与小红书实现一致：
 * - `currentPage <= 2`：贴住左边界（显示第 0~4 个）；
 * - `currentPage >= total - 3`：贴住右边界（显示最后 5 个）；
 * - 其它：当前页放在第 3 位（`currentPage - 2`）。
 *
 * 返回值始终夹在 `[0, pageCount - min(pageCount, 5)]`：
 * 页数少于 5 时 `pageCount - 5` 为负，不夹的话点会被裁到视窗外直接消失。
 */
internal fun pagerIndicatorWindowStart(currentPage: Int, pageCount: Int): Int {
    if (pageCount <= 0) return 0
    val page = currentPage.coerceIn(0, pageCount - 1)
    val maxStart = pageCount - minOf(pageCount, MAX_DOTS)
    return when {
        page <= MAX_DOTS / 2 -> 0
        page >= pageCount - MAX_DOTS / 2 - 1 -> maxStart
        else -> page - MAX_DOTS / 2
    }.coerceIn(0, maxStart)
}

/**
 * 总数不足 5 时整体居中需要补的偏移（单位：slot）。
 *
 * 视窗宽度固定为 5 个 slot，点数少时都在左侧会让 Row 贴左留一大块空；
 * 补一半剩余 slot 才能居中。返回 slot 数而非 px，方便单测。
 */
internal fun pagerIndicatorCenterOffsetSlots(pageCount: Int): Float {
    if (pageCount <= 0 || pageCount >= MAX_DOTS) return 0f
    return (MAX_DOTS - pageCount) / 2f
}

/** 指示器 Row 的最终横向偏移（单位：slot；向右为正、向左为负）。 */
internal fun pagerIndicatorOffsetSlots(currentPage: Int, pageCount: Int): Float =
    pagerIndicatorCenterOffsetSlots(pageCount) - pagerIndicatorWindowStart(currentPage, pageCount)

/** 当前视窗实际露出的页码闭区间；页数为 0 时返回空区间。 */
internal fun pagerIndicatorVisibleRange(currentPage: Int, pageCount: Int): IntRange {
    if (pageCount <= 0) return IntRange.EMPTY
    val start = pagerIndicatorWindowStart(currentPage, pageCount)
    val visible = minOf(pageCount, MAX_DOTS)
    return start..(start + visible - 1)
}

/**
 * 某个点是否应该缩小 —— 小红书判断条件。
 *
 * - 总数不超过 5：不缩；
 * - 前部（当前页 < 3）：第 5 个及之后的点缩小；
 * - 中部（3 ≤ 当前页 < 总数-3）：距离当前页 ≥ 2 的点缩小；
 * - 尾部（当前页 ≥ 总数-3）：倒数第 5 个及之前的点缩小。
 *
 * 当前页自身永远不会满足任一分支。
 */
internal fun isSmallPagerDot(index: Int, currentPage: Int, pageCount: Int): Boolean {
    if (index !in 0 until pageCount) return false
    return pageCount > MAX_DOTS && (
        // 前部：index >= 4 缩小
        (currentPage < 3 && index >= 4) ||
            // 中部：距离 >= 2 缩小
            (currentPage >= 3 && currentPage < pageCount - 3 && abs(index - currentPage) >= 2) ||
            // 尾部：index <= 总数 - 5 缩小
            (currentPage >= pageCount - 3 && index <= pageCount - 5)
        )
}

/** 右上角位置文本 `当前/总数`；仅 1 张或页码非法时返回 null（不显示）。 */
internal fun pagePositionText(currentPage: Int, pageCount: Int): String? {
    if (pageCount <= 1 || currentPage !in 0 until pageCount) return null
    return "${currentPage + 1}/$pageCount"
}

/**
 * 图片右上角的位置标记：`当前/总数`，如 `1/3`、`3/4`（按真实数量）。
 *
 * 与底部的 [PagerIndicator] 配合：圆点看"大概在第几张"，数字看"精确位置 / 总共几张"。
 * 仅 1 张时不显示。调用方传 [modifier] 决定贴哪个角（封面 / 全屏查看器各有各的边距）。
 */
@Composable
fun PagePositionBadge(
    currentPage: Int,
    pageCount: Int,
    modifier: Modifier = Modifier
) {
    if (pageCount <= 1) return
    val text = pagePositionText(currentPage, pageCount) ?: return
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = Color.White.copy(alpha = 0.9f),
        modifier = modifier
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.4f))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    )
}

private val DOT_SLOT: Dp = 12.dp
private val DOT_SIZE: Dp = 12.dp
private const val MAX_DOTS = 5
