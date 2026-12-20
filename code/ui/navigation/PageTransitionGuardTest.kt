package com.arcaneintellect.app.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 页面返回转场守卫（源码级断言）。
 *
 * 统一约定：
 *  - 所有页面共用一套横向滑动转场，不在单个路由上单独覆盖动画；
 *  - 转场里没有任何透明度动画（不出现 fadeIn / fadeOut）；
 *  - manifest 打开预测返回回调，侧滑返回时页面跟着手指拖拽；
 *  - 返回方向用线性缓动，保证位移与手势进度 1:1，不会中途"超车/滞后"。
 */
class PageTransitionGuardTest {

    private val navigation by lazy {
        File("src/main/java/com/arcaneintellect/app/ui/navigation/AppNavigation.kt").readText()
    }
    private val manifest by lazy { File("src/main/AndroidManifest.xml").readText() }

    private fun occurrences(source: String, needle: String): Int =
        source.windowed(needle.length).count { it == needle }

    @Test
    fun `清单开启预测返回回调`() {
        assertTrue(
            "manifest 必须打开 enableOnBackInvokedCallback，否则侧滑返回不会跟手拖拽",
            manifest.contains("android:enableOnBackInvokedCallback=\"true\"")
        )
    }

    @Test
    fun `页面转场不再使用透明度动画`() {
        assertFalse("转场里不应该再出现 fadeIn(", navigation.contains("fadeIn("))
        assertFalse("转场里不应该再出现 fadeOut(", navigation.contains("fadeOut("))
        assertFalse(
            "不应残留 fadeIn 导入",
            navigation.contains("import androidx.compose.animation.fadeIn")
        )
        assertFalse(
            "不应残留 fadeOut 导入",
            navigation.contains("import androidx.compose.animation.fadeOut")
        )
    }

    @Test
    fun `转场只在 NavHost 上统一声明一次`() {
        // 每个方向只允许出现一次（就是 NavHost 根上的那四段）；路由级 composable( 里不允许再覆盖
        assertEquals("enterTransition 只能在 NavHost 声明一次", 1, occurrences(navigation, "enterTransition = {"))
        assertEquals("exitTransition 只能在 NavHost 声明一次", 1, occurrences(navigation, "exitTransition = {"))
        assertEquals("popEnterTransition 只能在 NavHost 声明一次", 1, occurrences(navigation, "popEnterTransition = {"))
        assertEquals("popExitTransition 只能在 NavHost 声明一次", 1, occurrences(navigation, "popExitTransition = {"))
    }

    @Test
    fun `转场全部是横向位移`() {
        // 进/推：新页从右滑入、旧页左移；回/弹：当前页向右滑出、上一页从左侧滑回
        assertEquals("enter / popEnter 都应是横向滑入", 2, occurrences(navigation, "slideInHorizontally("))
        assertEquals("exit / popExit 都应是横向滑出", 2, occurrences(navigation, "slideOutHorizontally("))
        assertFalse("转场不再用 spring（预测返回需要可精确 seek 的线性进度）", navigation.contains("spring("))
    }

    @Test
    fun `返回方向用线性缓动保证跟手`() {
        // 两段返回转场（popEnter / popExit）都要显式用 LinearEasing
        val linearCount = occurrences(navigation, "easing = LinearEasing")
        assertEquals("popEnter 与 popExit 都要用 LinearEasing", 2, linearCount)
    }
}
