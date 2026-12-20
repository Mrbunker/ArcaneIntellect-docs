package com.arcaneintellect.app.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class TabSwipeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun swipesSelectOneNeighbourAndStopAtBothEnds() {
        val selections = mutableListOf<Int>()
        compose.setContent {
            var page by remember { mutableIntStateOf(0) }
            Box(Modifier.size(320.dp).testTag("tabs").topLevelTabSwipe(page, 3, true, 0, 0) {
                page = it
                selections.add(it)
            })
        }
        val tabs = compose.onNodeWithTag("tabs")
        tabs.performTouchInput { swipeRight() }
        repeat(3) { tabs.performTouchInput { swipeLeft() } }
        tabs.performTouchInput { swipeRight() }
        compose.runOnIdle { assertEquals(listOf(1, 2, 1), selections) }
    }

    @Test fun tapsVerticalDragsSystemEdgesAndCancellationDoNotSwitch() {
        var changes = 0
        var clicks = 0
        compose.setContent {
            Box(Modifier.size(320.dp).testTag("tabs").topLevelTabSwipe(1, 3, true, 16, 16) { changes++ }) {
                Box(Modifier.fillMaxSize().clickable { clicks++ })
            }
        }
        val tabs = compose.onNodeWithTag("tabs")
        tabs.performTouchInput { down(center); up() }
        compose.runOnIdle { assertEquals(1, clicks) }
        tabs.performTouchInput { swipeDown() }
        tabs.performTouchInput { down(Offset(4f, center.y)); moveTo(center); up() }
        tabs.performTouchInput { down(center); moveBy(Offset(8f, 0f)); up() }
        tabs.performTouchInput { down(center); moveTo(Offset(4f, center.y)); cancel() }
        compose.runOnIdle {
            assertEquals(0, changes)
        }
        tabs.performTouchInput { swipeLeft(startX = center.x, endX = 1f) }
        compose.runOnIdle { assertEquals(1, changes) }
    }

    @Test fun nestedPagerConsumesItsOwnSwipe() {
        var outerChanges = 0
        var innerPage = 0
        compose.setContent {
            Box(Modifier.size(320.dp).topLevelTabSwipe(0, 3, true, 0, 0) { outerChanges++ }) {
                val pager = rememberPagerState { 3 }
                SyncTabPager(pager, 0) { innerPage = it }
                HorizontalPager(pager, Modifier.fillMaxSize().testTag("inner")) {
                    Box(Modifier.fillMaxSize())
                }
            }
        }
        compose.onNodeWithTag("inner").performTouchInput { swipeLeft() }
        compose.runOnIdle {
            assertEquals(1, innerPage)
            assertEquals(0, outerChanges)
        }
    }

    @Test fun detailDragResetsAfterCancellationAndCanSwitchOnTheNextGesture() {
        var page by mutableIntStateOf(0)
        lateinit var swipe: TabSwipeState
        compose.setContent {
            swipe = rememberTabSwipeState()
            Box(Modifier.size(320.dp).testTag("detail").tabSwipe(swipe, currentIndex = page, pageCount = 2,
                onPageChange = { page = it })) {
                Box(Modifier.fillMaxSize().followTabSwipe(swipe))
            }
        }
        val detail = compose.onNodeWithTag("detail")
        detail.performTouchInput {
            down(center)
            moveTo(Offset(4f, center.y))
            down(1, center)
            up(1)
            up()
        }
        compose.runOnIdle {
            assertEquals(0, page)
            assertEquals(0f, swipe.currentOffset, 0.01f)
        }
        detail.performTouchInput { swipeLeft() }
        compose.runOnIdle {
            assertEquals(1, page)
            assertEquals(0f, swipe.currentOffset, 0.01f)
        }
    }

    @Test fun restoredSelectionAndChangingPageCountStayInSync() {
        var selected by mutableIntStateOf(2)
        var count by mutableIntStateOf(4)
        val writes = mutableListOf<Int>()
        lateinit var pager: PagerState
        compose.setContent {
            pager = rememberPagerState { count }
            SyncTabPager(pager, selected) {
                writes.add(it)
                selected = it
            }
            HorizontalPager(pager, Modifier.size(320.dp)) { Box(Modifier.fillMaxSize()) }
        }
        compose.runOnIdle {
            assertEquals(2, pager.settledPage)
            assertEquals(emptyList<Int>(), writes)
            selected = 3
        }
        compose.runOnIdle {
            assertEquals(3, pager.settledPage)
            count = 1
        }
        compose.runOnIdle {
            assertEquals(0, pager.settledPage)
            assertEquals(listOf(0), writes)
        }
    }

    @Test fun externalSelectionDuringDragIsAppliedAfterRelease() {
        var selected by mutableIntStateOf(0)
        lateinit var pager: PagerState
        compose.setContent {
            pager = rememberPagerState { 4 }
            SyncTabPager(pager, selected) { selected = it }
            HorizontalPager(pager, Modifier.size(320.dp).testTag("pager")) { Box(Modifier.fillMaxSize()) }
        }
        val page = compose.onNodeWithTag("pager")
        page.performTouchInput { down(center); moveTo(Offset(8f, center.y)) }
        compose.runOnIdle { selected = 3 }
        page.performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(3, selected)
            assertEquals(3, pager.settledPage)
        }
    }

    @Test fun rtlUsesLogicalTabOrder() {
        var selected = 0
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Box(Modifier.size(320.dp).testTag("tabs").topLevelTabSwipe(0, 3, true, 0, 0) { selected = it })
            }
        }
        compose.onNodeWithTag("tabs").performTouchInput { swipeRight() }
        compose.runOnIdle { assertEquals(1, selected) }
    }
}
