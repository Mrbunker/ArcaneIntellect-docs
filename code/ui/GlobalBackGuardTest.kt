package com.arcaneintellect.app.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 全局返回策略守卫（源码级断言）。
 *
 * 约定（对应三处曾经理不合理的行为）：
 *  1. 顶层页（首页 / 收藏 / 设置）不响应页面返回，手势穿透到系统（返回桌面 / 上一个 app）；
 *  2. 播放器展开时用一次性 BackHandler 收起（用户要求删掉跟手下滑返回）；
 *  3. 播放页 / 文本查看器 / 全局返回处理器集中在 MainActivity，页面里不再各自注册；
 *  4. 二级页（含从播放页打开的作品详情）交给 NavHost 内置预测返回，跟手横滑 pop。
 */
class GlobalBackGuardTest {

    private fun source(relative: String): String =
        File("src/main/java/com/arcaneintellect/app/$relative").readText()

    private val mainActivity by lazy { source("MainActivity.kt") }
    private val playerScreen by lazy { source("ui/screen/player/PlayerScreen.kt") }
    private val textViewer by lazy { source("ui/component/viewer/TextViewerPage.kt") }
    private val navigation by lazy { source("ui/navigation/AppNavigation.kt") }
    private val manifest by lazy { File("src/main/AndroidManifest.xml").readText() }

    @Test
    fun `预测返回总开关已打开`() {
        assertTrue(
            "manifest 必须打开 enableOnBackInvokedCallback，否则手势没有进度事件",
            manifest.contains("android:enableOnBackInvokedCallback=\"true\"")
        )
    }

    @Test
    fun `tab 间返回用一次性 BackHandler 不跟手 首页吞掉返回不跳 tab`() {
        assertTrue(
            "MainActivity 要在顶层页注册返回处理器",
            mainActivity.contains("BackHandler(enabled = atTopLevel")
        )
        assertTrue(
            "tab 返回栈非空时 pop 回上一个 tab（普通动画，不跟手）",
            mainActivity.contains("navController.previousBackStackEntry != null") &&
                mainActivity.contains("navController.popBackStack()")
        )
        assertTrue(
            "首页栈非空时注册空操作处理器吞掉返回，避免横滑误跳到别的 tab",
            mainActivity.contains("currentRoute != Routes.HOME || navController.previousBackStackEntry != null")
        )
        assertTrue(
            "首页分支绝不 pop（只 pop 非首页的 top-level）",
            mainActivity.contains("if (currentRoute != Routes.HOME && navController.previousBackStackEntry != null) {\n                navController.popBackStack()")
        )
        assertFalse(
            "不应再手动 moveTaskToBack（那会破坏系统原生的跟手返回）",
            mainActivity.contains("moveTaskToBack(")
        )
        // 切 tab 必须保留返回栈，否则 tab2 无法返回 tab1。
        // 只检查代码行，排除注释里提到的 popUpTo（注释是在解释"不再用它"）。
        val tabSelect = mainActivity.substringAfter("onSelect = { route ->")
            .substringBefore("// 内容层作为 Backdrop 取样源")
            .lines()
            .filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") }
            .joinToString("\n")
        assertFalse(
            "切 tab 不能 popUpTo(startDestination)，否则 tab 之间没有返回关系",
            tabSelect.contains("popUpTo(")
        )
        assertTrue("切 tab 要用 launchSingleTop 防重复压栈", tabSelect.contains("launchSingleTop = true"))
    }

    @Test
    fun `播放器返回是一次性的不带跟手下滑`() {
        assertFalse(
            "用户要求删掉跟手下滑返回，不能再有 PredictiveBackHandler",
            mainActivity.contains("PredictiveBackHandler")
        )
        assertTrue(
            "播放器展开时用一次性 BackHandler 收起",
            mainActivity.contains("BackHandler(enabled = playerBackHandling && textViewerFile == null) {\n            closePlayerOverlay()")
        )
        assertFalse(
            "播放器覆盖层里不能注册 BackHandler（返回统一在 MainActivity 分发）",
            playerScreen.substringAfter("fun PlayerSlideOverlay(").contains("BackHandler(")
        )
    }

    @Test
    fun `收起播放器时立即交还返回手势`() {
        // 否则从播放页打开的作品详情，侧滑返回会被还没关掉的播放器处理器吞掉
        assertTrue(
            "closePlayerOverlay 要先关掉 playerBackHandling",
            mainActivity.contains("fun closePlayerOverlay() {\n        playerBackHandling = false")
        )
    }

    @Test
    fun `返回处理集中在 MainActivity 页面里不再各自注册`() {
        assertFalse(
            "文本查看器不再自己注册 BackHandler",
            textViewer.contains("BackHandler {")
        )
        assertTrue(
            "文本查看器的返回由 MainActivity 统一分发",
            mainActivity.contains("BackHandler(enabled = textViewerFile != null)")
        )
    }

    @Test
    fun `二级页交给 NavHost 内置预测返回`() {
        // NavHost 上要有返回方向的转场（线性缓动 + 横滑），且没有页面级覆盖
        assertTrue("popExitTransition 必须是横滑", navigation.contains("popExitTransition = {\n            slideOutHorizontally("))
        assertTrue("返回方向用线性缓动跟手", navigation.contains("easing = LinearEasing"))
        assertFalse("转场不带透明度动画", navigation.contains("fadeOut("))
    }
}
