package com.arcaneintellect.app.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.arcaneintellect.app.ui.theme.Liquid

/**
 * 主页面（底部标签页）的顶部栏 —— **透明底色 + 顶部渐隐**。
 *
 * 与二级页面的 [GlassTopBar] 是同一套排版：状态栏之下铺一行可自定义的顶部内容，
 * 内容可以是搜索框、居中文字 Tab、右侧操作等任意组合（[ColumnScope]）。
 *
 * 用法：整页套成 `Box { 内容 ; TabTopBar(...) }`，
 * 内容的顶部留白用 `onSizeChanged` 量出来的高度。
 *
 * @param fadeExtension 顶部渐隐向下延伸的高度：让顶栏下方也有一段过渡
 * @param content 顶部栏内容（纵向排布，整体横向 16dp、纵向 6dp 内边距）
 */
@Composable
fun TabTopBar(
    modifier: Modifier = Modifier,
    fadeExtension: Dp = 22.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    Box(modifier = modifier.fillMaxWidth()) {
        // 顶部底色渐隐：位于内容之下
        Box(
            modifier = Modifier
                .matchParentSize()
                .topBarFade()
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = rememberStatusBarTopDp())
                // 与 [GlassTopBar] 对齐：横向 16dp、纵向 6dp；
                // 内容行本身 40dp（[Liquid.ACTION_HEIGHT]），不再额外垫高到 48dp，
                // 否则文字下方会多出一截空白，把顶栏和内容区拉得很开。
                .padding(horizontal = 16.dp, vertical = Liquid.TOP_BAR_VERTICAL_PADDING)
                .heightIn(min = Liquid.ACTION_HEIGHT),
            content = content
        )

        // 让底衬再往下延伸一截（本身不可见，只撑高外层 Box），内容下方才有可见的过渡
        Spacer(Modifier.fillMaxWidth().height(fadeExtension))
    }
}
