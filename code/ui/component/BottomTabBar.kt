package com.arcaneintellect.app.ui.component

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arcaneintellect.app.ui.theme.Liquid

/** 标准底部导航栏的一个标签项 */
data class BottomTabItem(
    val route: String,
    val label: String,
    @param:DrawableRes val selectedIcon: Int,
    @param:DrawableRes val unselectedIcon: Int,
    /** 图标右上角的「有新版本」圆点（目前只有「设置」会用到） */
    val badge: Boolean = false
)

/**
 * 标准底部导航栏（扁平无边框）。
 *
 * 常见底部 Tab 布局：
 *  - 整条栏贴底、纯色表面铺满宽度，无悬浮胶囊、无描边、无投影；
 *  - 每个 Tab 等宽，图标在上、文字在下；
 *  - 点击选中：图标切换为实心选中图标、图标与文字高亮为主色；
 *    **不画选中底色/胶囊或投影**，只用图标高亮表达选中态；
 *    未选中为次要文字色；
 *  - 按压反馈：不用会扩散到整列的无边界涟漪，只做图标级轻反馈 ——
 *    图标轻微回弹缩放 + 图标背后淡色圆高亮；
 *  - 支持图标右上角版本更新小红点；
 *  - 自动避让系统导航栏高度（与宿主提供的稳定值保持一致，避免播放器显隐时跳位）。
 */
@Composable
fun BottomTabBar(
    tabs: List<BottomTabItem>,
    currentRoute: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (tabs.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    val stableNavBottom = LocalStableNavigationBarBottom.current

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(cs.surface)
            .then(
                if (stableNavBottom != null) {
                    Modifier.padding(bottom = stableNavBottom)
                } else {
                    Modifier.navigationBarsPadding()
                }
            )
            .height(Liquid.BOTTOM_BAR_HEIGHT),
        verticalAlignment = Alignment.CenterVertically
    ) {
        tabs.forEach { tab ->
            val selected = tab.route == currentRoute
            BottomTab(
                tab = tab,
                selected = selected,
                onClick = { if (!selected) onSelect(tab.route) }
            )
        }
    }
}

@Composable
private fun RowScope.BottomTab(
    tab: BottomTabItem,
    selected: Boolean,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val contentColor by animateColorAsState(
        targetValue = if (selected) cs.primary else cs.onSurfaceVariant,
        animationSpec = tween(180),
        label = "bottomTabColor"
    )
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    // 按压反馈比旧的无边界涟漪克制得多：图标轻微回弹缩放，文字不跟着动
    val iconScale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = 650f),
        label = "bottomTabScale"
    )
    // 图标背后的淡色圆高亮，按压时快速淡入、松开后平滑淡出
    val highlightAlpha by animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = tween(durationMillis = if (pressed) 90 else 180),
        label = "bottomTabHighlight"
    )

    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.Tab,
                interactionSource = interactionSource,
                // 关掉 Material 默认涟漪（会铺满整列或向外扩散），改用下方图标级按压反馈
                indication = null
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        // 选中态只高亮图标：没有胶囊底色、没有投影。外层仍占 56×30 保持各 Tab 排版一致。
        Box(
            modifier = Modifier
                .width(56.dp)
                .height(30.dp),
            contentAlignment = Alignment.Center
        ) {
            // 按压高亮圆：直径 36dp，只覆盖图标周围，不压到下方文字
            Box(
                modifier = Modifier
                    .requiredSize(36.dp)
                    .graphicsLayer { alpha = highlightAlpha }
                    .background(cs.primary.copy(alpha = 0.10f), CircleShape)
            )
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .graphicsLayer {
                        scaleX = iconScale
                        scaleY = iconScale
                    },
                contentAlignment = Alignment.Center
            ) {
                FluentIcon(
                    res = if (selected) tab.selectedIcon else tab.unselectedIcon,
                    contentDescription = null,
                    tint = contentColor,
                    size = 22.dp
                )
                if (tab.badge) {
                    UpdateBadgeDot(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 4.dp, y = (-2).dp),
                        size = 7.dp,
                        ring = true
                    )
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = tab.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = contentColor,
            maxLines = 1
        )
    }
}
