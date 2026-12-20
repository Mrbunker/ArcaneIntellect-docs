package com.arcaneintellect.app.ui.component

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 页内 Tab 的 Pager 双向同步（首页板块 / 收藏页四页签共用）。
 *
 * 跟手滑动、松手吸附、切页动画全部交给官方 `HorizontalPager` —— 不再自己用
 * `pointerInput` 算位移，那是 bug 的根源（每次 move 起协程导致竞态、手势被
 * 父级抢走后仍误切页、切页没有动画）。
 *
 * 这里只做两件事：
 *  - 滑动/动画**停稳后**把页码写回外部状态：用 [PagerState.settledPage] 而不是
 *    `currentPage`，避免滑动途中经过的中间页把选中态改得来回跳；
 *  - 外部状态被程序性改变时（不是点 tab 触发的），动画滚到对应页。
 *
 * Tab 的高亮请直接用 `pagerState.currentPage`（实时跟手），不要用外部状态，
 * 否则滑动时高亮要等松手才跳，手感会"黏"。
 *
 * 点 tab 的写法：`scope.launch { pagerState.animateScrollToPage(index) }` ——
 * 不直接改外部状态，让 Pager 成为唯一的真相源，动画停稳后由本函数回写。
 */
@Composable
fun SyncTabPager(
    pagerState: PagerState,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val currentOnSelect by rememberUpdatedState(onSelect)

    // Pager → 外部状态：等停稳再回写，避免中途页码抖动
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { page -> currentOnSelect(page) }
    }

    // 外部状态 → Pager：程序性切换（点 tab 之外的入口改了选中态）
    LaunchedEffect(selectedIndex) {
        if (pagerState.currentPage != selectedIndex && !pagerState.isScrollInProgress) {
            pagerState.animateScrollToPage(selectedIndex)
        }
    }
}
