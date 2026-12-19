package com.arcaneintellect.app.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 本地 AI 功能的接线守卫（按工程既有做法：源码级断言）。
 *
 * 这类功能的价值全在「开关拨了之后，每一处该照做的地方都真的接上了」：
 * 少注册一个进程、少接一个显示入口、少一条缓存清理分支，用户就会看到原文或清不掉数据。
 */
class AiFeatureGuardTest {

    private fun source(relative: String): String =
        File("src/main/java/com/arcaneintellect/app/$relative").readText()

    private fun moduleFile(relative: String): String = File(relative).readText()

    private val manifest by lazy { moduleFile("src/main/AndroidManifest.xml") }
    private val gradle by lazy { moduleFile("build.gradle.kts") }
    private val proguard by lazy { moduleFile("proguard-rules.pro") }
    private val application by lazy { source("ArcaneIntellectApplication.kt") }
    private val navigation by lazy { source("ui/navigation/AppNavigation.kt") }
    private val settingsScreen by lazy { source("ui/screen/settings/SettingsScreen.kt") }
    private val aiSettings by lazy { source("ui/screen/settings/AiSettingsScreen.kt") }
    private val cacheManager by lazy { source("data/cache/CacheManager.kt") }
    private val cacheSettings by lazy { source("ui/screen/settings/CacheSettingsScreen.kt") }
    private val detail by lazy { source("ui/screen/detail/DetailScreen.kt") }
    private val playerScreen by lazy { source("ui/screen/player/PlayerScreen.kt") }
    private val lyricsPreview by lazy { source("ui/screen/lyrics/LyricsPreviewScreen.kt") }
    private val lyricsOverlay by lazy { source("player/LyricsOverlay.kt") }
    private val mainActivity by lazy { source("MainActivity.kt") }
    private val workCard by lazy { source("ui/component/WorkCard.kt") }
    private val fileTree by lazy { source("ui/component/FileTree.kt") }
    private val aiTitle by lazy { source("ui/component/AiTitle.kt") }

    // ─────────────────────────── 进程 / 构建 / 混淆 ───────────────────────────

    @Test
    fun `独立推理进程在清单注册且不导出`() {
        val idx = manifest.indexOf(".data.ai.engine.AiEngineService")
        assertTrue("清单缺少 AiEngineService", idx > 0)
        val block = manifest.substring((idx - 200).coerceAtLeast(0), (idx + 300).coerceAtMost(manifest.length))
        assertTrue(block.contains("android:exported=\"false\""))
        assertTrue(block.contains("android:process=\":ai\""))
    }

    @Test
    fun `构建开启 aidl 以生成 IAiEngine 接口`() {
        assertTrue(gradle.contains("aidl = true"))
    }

    @Test
    fun `混淆规则保留 JNI 方法与 AIDL 生成类`() {
        assertTrue(proguard.contains("native <methods>;"))
        listOf(
            "LlamaBridge",
            "SherpaBridge",
            "AiEngineService",
            "AiEngineClient",
            "IAiEngine",
            "IAiEngine\$*",
            "SherpaBridge\$ProgressCallback"
        ).forEach { cls ->
            assertTrue("proguard 未保留 $cls", proguard.contains(cls))
        }
    }

    @Test
    fun `应用启动时初始化全部 AI 模块并绑定引擎`() {
        listOf(
            "AiPrefs.init(this)",
            "AiModelStore.init(this)",
            "AiTextStore.init(this)",
            "AiLyricsTextStore.init(this)",
            "AiLyricsStore.init(this)",
            "AiTranslateScheduler.init(this)",
            "AiAsrCoordinator.init(this)",
            "AiEngineClient.attach(this)"
        ).forEach { call ->
            assertTrue("Application 缺少初始化：$call", application.contains(call))
        }
    }

    // ─────────────────────────── 路由与设置入口 ───────────────────────────

    @Test
    fun `导航注册本地 AI 设置页`() {
        assertTrue(navigation.contains("SETTINGS_AI = \"settings/ai\""))
        assertTrue(navigation.contains("composable(Routes.SETTINGS_AI)"))
        assertTrue(navigation.contains("AiSettingsScreen("))
        assertTrue(navigation.contains("onOpenAi = { navController.navigate(Routes.SETTINGS_AI) }"))
    }

    @Test
    fun `设置首页有本地 AI 入口卡且保留原有入口`() {
        assertTrue(settingsScreen.contains("onOpenAi: () -> Unit"))
        assertTrue(settingsScreen.contains("title = \"本地 AI\""))
        assertTrue(settingsScreen.contains("R.drawable.ic_ai_fluent"))
        assertTrue(settingsScreen.contains("onClick = onOpenAi"))
        assertTrue(settingsScreen.contains("未下载模型"))
        assertTrue(settingsScreen.contains("已就绪"))
        // 原来的一行（缓存与本地数据）仍保留
        assertTrue(settingsScreen.contains("缓存与本地数据"))
    }

    @Test
    fun `AI 设置页覆盖全部开关与操作`() {
        listOf(
            "本地 AI",
            "设备评估",
            "翻译模型",
            "语音识别模型",
            "翻译显示",
            "语音识别",
            "存储",
            "开源许可与署名",
            "从文件导入 GGUF",
            "仅 Wi-Fi 下载模型",
            "总是显示原文",
            "标题与文件名",
            "首页卡片标题",
            "自动翻译字幕",
            "自动识别无字幕曲目",
            "仅 Wi-Fi 下自动识别",
            "目标语言",
            "清除译文缓存",
            "清除 AI 字幕",
            "同意并下载"
        ).forEach { text ->
            assertTrue("AI 设置页缺少：$text", aiSettings.contains(text))
        }
        assertTrue(aiSettings.contains("AiModelDownloader.start("))
        assertTrue(aiSettings.contains("AiModelStore.importGguf("))
        assertTrue(aiSettings.contains("AiPrefs.setAutoAsr("))
        assertTrue(aiSettings.contains("AiEngineClient.release("))
        assertTrue(aiSettings.contains("OpenDocument()"))
    }

    // ─────────────────────────── 缓存管理接入 ───────────────────────────

    @Test
    fun `缓存管理器加入 AI 译文与 AI 字幕两类`() {
        assertTrue(cacheManager.contains("AI_TEXT"))
        assertTrue(cacheManager.contains("AI_LYRICS"))
        assertTrue(cacheManager.contains("AiTextStore.sizeBytes()"))
        assertTrue(cacheManager.contains("AiLyricsTextStore.sizeBytes()"))
        assertTrue(cacheManager.contains("AiLyricsStore.sizeBytes()"))
        assertTrue(cacheManager.contains("Kind.AI_TEXT ->"))
        assertTrue(cacheManager.contains("Kind.AI_LYRICS ->"))
        assertTrue(cacheManager.contains("AiLyricsStore.clearAll()"))
        assertTrue(cacheManager.contains("AiTextStore.clearAll()"))
        assertTrue(cacheManager.contains("AiLyricsTextStore.clearAll()"))
    }

    @Test
    fun `缓存设置页列出两项 AI 缓存且顺序清单同步`() {
        assertTrue(cacheSettings.contains("CacheManager.Kind.AI_TEXT"))
        assertTrue(cacheSettings.contains("CacheManager.Kind.AI_LYRICS"))
        assertTrue(cacheSettings.contains("AI 译文缓存"))
        assertTrue(cacheSettings.contains("AI 识别字幕"))
        // CLEAR_ORDER 里两项都在
        val order = cacheSettings.substringAfter("private val CLEAR_ORDER = listOf(").substringBefore(")")
        assertTrue(order.contains("AI_TEXT"))
        assertTrue(order.contains("AI_LYRICS"))
    }

    // ─────────────────────────── 标题 / 文件名显示接入 ───────────────────────────

    @Test
    fun `AiTitle 解析器遵循开关 原文切换 并保留扩展名`() {
        assertTrue(aiTitle.contains("object AiTitleResolver"))
        assertTrue(aiTitle.contains("AiLang.splitSuffix(name).second.orEmpty()"))
        assertTrue(aiTitle.contains("name == \"根目录\""))
        assertTrue(aiTitle.contains("AiPrefs.enabled.collectAsState()"))
        assertTrue(aiTitle.contains("AiPrefs.showOriginalTitles.collectAsState()"))
        assertTrue(aiTitle.contains("AiTextStore.revision.collectAsState()"))
        assertTrue(aiTitle.contains("AiTranslateScheduler.requestTitle(work)"))
        assertTrue(aiTitle.contains("AiTranslateScheduler.requestName(work, node)"))
        assertTrue(aiTitle.contains("AiTranslateScheduler.requestFolder(work, folderPath, folderName)"))
        assertTrue(aiTitle.contains("runCatching { AiTranslateScheduler"))
    }

    @Test
    fun `Feed 卡片与行统一走译文标题`() {
        assertTrue(workCard.contains("val displayTitle = rememberAiWorkTitle(work)"))
        assertTrue(workCard.contains("text = displayTitle"))
        assertFalse(workCard.contains("text = work.title"))
    }

    @Test
    fun `文件树节点在有作品上下文时显示译文`() {
        assertTrue(fileTree.contains("work: Work? = null"))
        assertTrue(fileTree.contains("val displayName = if (work != null) rememberAiNodeName(work, node) else node.title"))
        assertTrue(fileTree.contains("name = displayName"))
    }

    @Test
    fun `详情页标题 文件夹与文件树都接入译文 且有原译切换`() {
        assertTrue(detail.contains("val aiTitle = rememberAiWorkTitle(work)"))
        assertTrue(detail.contains("title = work.sourceId ?: aiTitle"))
        assertTrue(detail.contains("subtitle = aiTitle.takeIf { work.sourceId != null }"))
        assertTrue(detail.contains("val displayName = rememberAiFolderName(work, playlist.folderPath, playlist.folderName)"))
        assertTrue(detail.contains("work = work,"))
        assertTrue(detail.contains("AiPrefs.setShowOriginalTitles(!showOriginal)"))
        assertTrue(detail.contains("\"显示译文\" else \"显示原文\""))
        assertTrue(detail.contains("if (showOriginal) \"译\" else \"原\""))
    }

    @Test
    fun `播放器 顶栏 曲目列表与队列都接入译文`() {
        assertTrue(playerScreen.contains("AiTitleResolver.fileName(state.trackTitle"))
        assertTrue(playerScreen.contains("AiTitleResolver.workTitle(aiWork"))
        assertTrue(playerScreen.contains("rememberAiNodeName(work, track)"))
        assertTrue(playerScreen.contains("rememberAiFolderName(work, playlist.folderPath, playlist.folderName)"))
        assertTrue(playerScreen.contains("PlayerDetailPage("))
        assertTrue(playerScreen.contains("PlayerQueueSheet("))
        assertTrue(playerScreen.contains("onOpenAiSettings = onOpenAiSettings"))
    }

    // ─────────────────────────── 字幕与 ASR 接入 ───────────────────────────

    @Test
    fun `字幕页有空状态 ASR 按钮与逐行译文合并`() {
        assertTrue(lyricsPreview.contains("AiLyricsEmptyState("))
        assertTrue(lyricsPreview.contains("用本地 AI 识别字幕"))
        assertTrue(lyricsPreview.contains("下载语音识别模型"))
        assertTrue(lyricsPreview.contains("AiAsrCoordinator.startManual(workId, sourceId, track)"))
        assertTrue(lyricsPreview.contains("AiAsrCoordinator.cancel(workId, track.path)"))
        assertTrue(lyricsPreview.contains("AiLyricsTextStore.get("))
        assertTrue(lyricsPreview.contains("AiTranslateScheduler.requestLyricsLines("))
        assertTrue(lyricsPreview.contains("lines = displayLines"))
    }

    @Test
    fun `沉浸字幕浮层读取逐行译文并随存储刷新`() {
        assertTrue(lyricsOverlay.contains("AiLyricsStore.revision"))
        assertTrue(lyricsOverlay.contains("AiLyricsTextStore.revision"))
        assertTrue(lyricsOverlay.contains("AiLyricsTextStore.get("))
        assertTrue(lyricsOverlay.contains("AiTranslateScheduler.requestLyricsLines("))
        assertTrue(lyricsOverlay.contains("AiModelSelection.canAutoTranslateLyrics()"))
    }

    @Test
    fun `主界面在无字幕曲目时触发自动识别 有字幕时取消等待`() {
        assertTrue(mainActivity.contains("AiAsrCoordinator.maybeAutoStart("))
        assertTrue(mainActivity.contains("AiAsrCoordinator.cancelPendingAuto()"))
        assertTrue(mainActivity.contains("LyricsLoad.None"))
        assertTrue(mainActivity.contains("LyricsLoader.prefetch("))
        assertTrue(mainActivity.contains("Routes.SETTINGS_AI"))
    }

    @Test
    fun `字幕加载兜底 AI 字幕`() {
        val loader = source("data/lyrics/LyricsLoader.kt")
        assertTrue(loader.contains("AiLyricsStore"))
        assertTrue(loader.contains("AI_TITLE"))
        assertTrue(loader.contains("forgetTrack"))
        assertTrue(loader.contains("aiLyrics("))
    }
}
