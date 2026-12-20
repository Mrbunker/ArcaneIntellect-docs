package com.arcaneintellect.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 播放页返回体验守卫（源码级断言）。
 *
 * 用户明确要求：删掉播放器的跟手下滑返回，改为一次性返回。
 * 防止两类回归：
 *  1. 又给播放器加回 PredictiveBackHandler / 跟手进度逻辑；
 *  2. 从播放页右上角进入作品详情后，返回不再回到播放器。
 */
class PlayerBackGuardTest {

    private val activity by lazy { File("src/main/java/com/arcaneintellect/app/MainActivity.kt").readText() }

    @Test
    fun `收藏底栏图标用书库而非书签`() {
        val items = activity.substringAfter("private fun bottomNavItems(")
            .substringBefore("\n)\n")
        assertTrue("收藏 tab 选中图标用书库", items.contains("R.drawable.ic_library_fluent"))
        assertTrue("收藏 tab 未选图标用书库线框", items.contains("R.drawable.ic_library_outline_fluent"))
        assertFalse("底栏不该再用书签图标", items.contains("ic_bookmark_"))
        assertTrue("底栏标签已改为首页", items.contains("\"首页\""))
    }

    @Test
    fun `播放器返回是一次性的不带跟手下滑`() {
        assertFalse(
            "不能再给播放器注册 PredictiveBackHandler 做跟手拖拽",
            activity.contains("PredictiveBackHandler")
        )
        assertFalse(
            "不能再保留跟手提交阈值常量",
            activity.contains("PLAYER_BACK_COMMIT_PROGRESS")
        )
        assertFalse(
            "不能把返回进度喂给 overlayProgress 做跟手移动",
            activity.contains("overlayProgress.snapTo(start * (1f - p))")
        )
        assertTrue(
            "播放器展开时用一次性 BackHandler 收起",
            activity.contains("BackHandler(enabled = playerBackHandling && textViewerFile == null) {\n            closePlayerOverlay()")
        )
    }

    @Test
    fun `从播放页进详情返回时恢复播放器`() {
        assertTrue(
            "要记录来源详情路由",
            activity.contains("var detailFromPlayerRoute by remember { mutableStateOf<String?>(null) }")
        )
        assertTrue(
            "打开详情时写入来源路由",
            activity.contains("detailFromPlayerRoute = Routes.detail(workId)")
        )
        assertTrue(
            "返回时先 pop 详情",
            activity.contains("navController.popBackStack()\n            openPlayerOverlay()")
        )
        assertTrue(
            "返回处理器只在当前路由等于来源路由时启用",
            activity.contains("currentRoute == detailFromPlayerRoute")
        )
        assertTrue(
            "离开该详情后清除标记",
            activity.contains("detailFromPlayerRoute = null")
        )
    }
}
