package com.arcaneintellect.app.ui.component

import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp

/** 居中纯文字 Tab 的一项 */
data class TextTabItem(
    val id: String,
    val label: String
)

/** Tab 内容固定高度：文字与短块都在这个高度内排布，短块出现/消失不会让文字跳动。 */
private val TextTabContentHeight = 36.dp

/**
 * 居中纯文字 Tab 栏（首页板块切换 / 收藏页的标记·列表·下载共用）。
 *
 * 选中项用主色 + 半粗体，并在文字下方显示一枚主色高亮短块；
 * **未选中项不渲染短块**（不是透明占位，而是真正不显示）。
 * 短块绝对定位在底部，不参与文字布局，所以所有 Tab 的文字始终对齐、切换时不跳位。
 */
@Composable
fun CenteredTextTabs(
    tabs: List<TextTabItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (tabs.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        tabs.forEach { tab ->
            val selected = tab.id == selectedId
            val color by animateColorAsState(
                targetValue = if (selected) cs.primary else cs.onSurfaceVariant,
                animationSpec = tween(180),
                label = "textTabColor"
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .selectable(
                        selected = selected,
                        onClick = { if (!selected) onSelect(tab.id) },
                        role = Role.Tab,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(color = cs.primary.copy(alpha = 0.12f))
                    )
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .height(TextTabContentHeight),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = tab.label,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        // 关掉字体自带的上下留白，并把行内文字钉在行高正中；
                        // 否则中文字形在行框里会偏下，和同一行的图标/按钮对不齐。
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.None
                        )
                    ),
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = color,
                    maxLines = 1
                )
                // 短块绝对定位在底部，不参与文字布局；只有选中项才渲染，
                // 因此所有 Tab 的文字始终在同一水平线上，切换时也不会跳位。
                if (selected) {
                    Spacer(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .width(20.dp)
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(cs.primary)
                    )
                }
            }
        }
    }
}
