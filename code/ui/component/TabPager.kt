package com.arcaneintellect.app.ui.component

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 外部选中项负责初始定位与程序跳转；手势和点击动画停稳后才回写页码。 */
@Composable
fun SyncTabPager(
    pagerState: PagerState,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val select by rememberUpdatedState(onSelect)
    val count = pagerState.pageCount
    LaunchedEffect(pagerState, selectedIndex, count) {
        if (count == 0) return@LaunchedEffect
        val target = selectedIndex.coerceIn(0, count - 1)
        if (pagerState.settledPage != target) {
            snapshotFlow { pagerState.isScrollInProgress }.first { !it }
            // 新手势可以取消定位动画，之后仍要监听最终停留的页面。
            coroutineScope { launch { pagerState.animateScrollToPage(target) }.join() }
        }
        snapshotFlow { if (pagerState.isScrollInProgress) null else pagerState.settledPage }
            .filterNotNull()
            .collect { page -> if (page != selectedIndex && page in 0 until count) select(page) }
    }
}
