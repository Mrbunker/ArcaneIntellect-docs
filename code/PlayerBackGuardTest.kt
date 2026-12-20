package com.arcaneintellect.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

internal fun guardSource(relative: String, appOnly: Boolean = false): String {
    val main = File("src/main")
    val handoff = !main.isDirectory && File("code/MainActivity.kt").isFile
    val file = when {
        handoff -> File("code", relative)
        relative == "AndroidManifest.xml" -> File(main, relative)
        else -> File(main, "java/com/arcaneintellect/app/$relative")
    }
    if (handoff && appOnly) assumeTrue("交接仓库缺少 $relative", file.isFile)
    return file.readText().replace("\r\n", "\n")
}

class PlayerBackGuardTest {
    private val activity by lazy { guardSource("MainActivity.kt") }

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
    fun playerGestureAndSystemBackUseTheSameOverlay() {
        assertFalse(activity.contains("PredictiveBackHandler"))
        assertTrue(activity.contains(".playerPullDown("))
        assertTrue(activity.contains("overlay.handlesBack && textViewerFile == null && playerDetailId == null"))
        assertTrue(activity.contains("progress = { overlay.progress }"))
        assertTrue(activity.contains("overlay.handlesBack -> overlay.close()"))
    }

    @Test
    fun detailPopRestoresThePlayerAtItsOriginalEntry() {
        val openDetail = activity.substringAfter("onOpenWork = {").substringBefore("onOpenAiSettings")
        val navigate = openDetail.indexOf("navController.navigate(Routes.detail(workId))")
        val origin = openDetail.indexOf("returnEntryId = navController.currentBackStackEntry?.id")
        assertTrue(origin >= 0 && navigate > origin)
        assertTrue(openDetail.indexOf("playerDetailId = navController.currentBackStackEntry?.id") > navigate)
        val restore = activity.substringAfter("LaunchedEffect(navBackStackEntry, playerDetailId)")
            .substringBefore("LaunchedEffect(playerState.isActive)")
        assertTrue(restore.contains("entry.id == returnEntryId"))
        assertTrue(restore.contains("Lifecycle.State.RESUMED"))
        assertTrue(restore.contains("overlay.open()"))
        assertTrue(restore.contains("playerDetailId = null"))
    }
}
