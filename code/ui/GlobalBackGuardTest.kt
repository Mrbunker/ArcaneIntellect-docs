package com.arcaneintellect.app.ui

import com.arcaneintellect.app.guardSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalBackGuardTest {
    private val activity by lazy { guardSource("MainActivity.kt") }

    @Test
    fun backDispatchPrioritizesViewerThenPlayerThenTabHistory() {
        val dispatch = activity.substringAfter("BackHandler(enabled = textViewerFile != null || overlay.handlesBack || tabHandlesBack)")
        val viewer = dispatch.indexOf("textViewerFile != null -> TextViewerState.close()")
        val player = dispatch.indexOf("overlay.handlesBack -> overlay.close()")
        val tab = dispatch.indexOf("tabHandlesBack && currentRoute != Routes.HOME -> navController.popBackStack()")
        assertTrue(viewer >= 0 && player > viewer && tab > player)
        assertTrue(activity.contains("val tabHandlesBack = showBottomBar && navController.previousBackStackEntry != null"))
        assertFalse(activity.contains("moveTaskToBack("))
    }

    @Test
    fun tabSelectionPreservesHistory() {
        val select = activity.substringAfter("fun selectTab(route: String)").substringBefore("val showMiniPlayer")
        assertTrue(select.contains("launchSingleTop = true"))
        assertFalse(select.contains("popUpTo("))
    }

    @Test
    fun playerDelegatesSystemBackToActivity() {
        val screen = guardSource("ui/screen/player/PlayerScreen.kt", appOnly = true)
        assertFalse(screen.substringAfter("fun PlayerSlideOverlay(").contains("BackHandler("))
    }

    @Test
    fun viewerDelegatesSystemBackToActivity() {
        val viewer = guardSource("ui/component/viewer/TextViewerPage.kt", appOnly = true)
        assertFalse(viewer.contains("BackHandler {") || viewer.contains("BackHandler("))
    }
}
