package com.arcaneintellect.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideOutVertically
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.arcaneintellect.app.data.ai.AiAsrCoordinator
import com.arcaneintellect.app.data.auth.AuthManager
import com.arcaneintellect.app.data.links.WorkLink
import com.arcaneintellect.app.data.lyrics.LyricsLoad
import com.arcaneintellect.app.data.lyrics.LyricsLoader
import com.arcaneintellect.app.data.model.OpenableFile
import com.arcaneintellect.app.data.prefs.AccountStore
import com.arcaneintellect.app.data.prefs.AppPrefs
import com.arcaneintellect.app.data.prefs.LibraryStore
import com.arcaneintellect.app.data.prefs.PlaybackSessionStore
import com.arcaneintellect.app.data.repo.AsmrRepository
import com.arcaneintellect.app.data.update.AppVersion
import com.arcaneintellect.app.data.update.UpdateChecker
import com.arcaneintellect.app.player.AudioController
import com.arcaneintellect.app.ui.component.BottomBarState
import com.arcaneintellect.app.ui.component.BottomTabBar
import com.arcaneintellect.app.ui.component.topLevelTabSwipe
import com.arcaneintellect.app.ui.component.BottomTabItem
import com.arcaneintellect.app.ui.component.LocalBottomBarState
import com.arcaneintellect.app.ui.component.LocalStableNavigationBarBottom
import com.arcaneintellect.app.ui.component.LocalStableStatusBarTop
import com.arcaneintellect.app.ui.component.MiniPlayerBar
import com.arcaneintellect.app.ui.component.viewer.TextViewerPage
import com.arcaneintellect.app.ui.component.viewer.TextViewerState
import com.arcaneintellect.app.ui.navigation.AppNavGraph
import com.arcaneintellect.app.ui.navigation.Routes
import com.arcaneintellect.app.ui.screen.home.HomeViewModel
import com.arcaneintellect.app.ui.screen.player.PlayerSlideOverlay
import com.arcaneintellect.app.ui.screen.search.SearchViewModel
import com.arcaneintellect.app.ui.theme.ArcaneIntellectTheme
import com.arcaneintellect.app.ui.theme.ThemeColor
import com.arcaneintellect.app.ui.component.glassBackdropSource
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.launch

/** 底部导航项（3 项：首页 / 收藏（含下载）/ 设置；图标为 Fluent 矢量图资源） */
private fun bottomNavItems(hasUpdate: Boolean) = listOf(
    BottomTabItem(Routes.HOME, "首页", R.drawable.ic_home_fluent, R.drawable.ic_home_outline_fluent),
    // 「搜索」不进底栏：入口在首页顶栏右上角的搜索按钮
    BottomTabItem(
        // 「收藏」：用书库图标（与"作品收藏库"语义一致），选中实心 / 未选线框。
        // 下载已并入这一页的居中文字 Tab，不再单独占底栏入口。
        Routes.LIBRARY, "收藏",
        R.drawable.ic_library_fluent, R.drawable.ic_library_outline_fluent
    ),
    BottomTabItem(
        Routes.SETTINGS, "设置",
        R.drawable.ic_settings_fluent, R.drawable.ic_settings_outline_fluent,
        // 检查更新发现新版本时，在设置图标上点一颗橙黄圆点
        badge = hasUpdate
    )
)

/**
 * 播放器展开/收起动画的**停止阈值**（进度 0..1）。
 *
 * ⚠️ 这是必须显式给的：`spring()` 默认的 `visibilityThreshold` 是 **0.01f**，
 * 而这里的进度是 0..1 的比例 —— 等价于「动画走到离终点还差 1% 就直接补到终点」。
 * 对 2400px 高的屏幕，1% = 24px，于是表现为：
 *
 *  - 展开：快贴到顶部时，最后 24px 会**瞬间跳上去**；
 *  - 收起：快收完时，底部最后一小条内容**瞬间消失**。
 *
 * 压到 0.0002（2400px 上约 0.5px）之后，收尾就是连续的，肉眼看不到跳变。
 * 其它地方若也用 0..1 的进度做 `spring`，同样要给这个参数。
 */
private const val OVERLAY_VISIBILITY_THRESHOLD = 0.0002f

class MainActivity : ComponentActivity() {

    /**
     * "请求展开播放器"的计数。
     *
     * 通知栏 / 锁屏点进来时，希望直接看到播放器而不是停在首页。Activity 是
     * `singleTask`，已经在运行时系统走 `onNewIntent` 而**不会**重建 onCreate，
     * 所以两条入口都要处理。用计数而不是 Boolean：连点两次也要能各触发一次。
     */
    private var openPlayerRequest by mutableIntStateOf(0)

    /**
     * 从外部链接带进来的作品线索（`<WORK_ID>` 或数字 id）。
     *
     * 与 [openPlayerRequest] 同一套思路：`singleTask` 下热启动走 `onNewIntent`、
     * 冷启动读启动 Intent，两条路都要接。区别是这里存的是**内容**而不是计数，
     * 因为链接每次都不一样；导航图消费掉之后由 [MainApp] 回调清空。
     */
    private var pendingWorkToken by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AppPrefs.init(this)
        LibraryStore.init(this)
        // 账号表必须在 AuthManager 之前初始化（AuthManager 会读它拿"当前激活账号"）
        AccountStore.init(this)
        AuthManager.init(this)
        PlaybackSessionStore.init(this)
        AudioController.init(this)
        AudioController.restoreSession()

        // 通知 / 锁屏入口：先把"已存在实例被再次唤醒"的情况接住，
        // 再消费本次启动 Intent 里可能带着的同一个标记。
        addOnNewIntentListener { incoming ->
            if (incoming.getBooleanExtra(EXTRA_OPEN_PLAYER, false)) openPlayerRequest++
            acceptWorkLink(incoming)
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true) openPlayerRequest++
        acceptWorkLink(intent)

        setContent {
            val themeMode by AppPrefs.themeMode.collectAsState()
            val themeColor by AppPrefs.themeColor.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (themeMode) {
                1 -> false
                2 -> true
                else -> systemDark
            }

            // 稳定系统栏高度：只增不减，避免沉浸页面进出时整页跳动
            val density = LocalDensity.current
            val liveStatusTop = with(density) {
                WindowInsets.navigationBars.asPaddingValues().calculateTopPadding()
            }
            val liveStatusBarTop = with(density) {
                WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            }
            val liveNavBottom = with(density) {
                WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            }
            var stableStatusTop by remember { mutableStateOf(if (liveStatusBarTop > 0.dp) liveStatusBarTop else liveStatusTop) }
            if (liveStatusBarTop > stableStatusTop) stableStatusTop = liveStatusBarTop
            var stableNavBottom by remember { mutableStateOf(liveNavBottom) }
            if (liveNavBottom > stableNavBottom) stableNavBottom = liveNavBottom

            ArcaneIntellectTheme(
                darkTheme = darkTheme,
                themeColor = ThemeColor.of(themeColor)
            ) {
                CompositionLocalProvider(
                    LocalStableStatusBarTop provides stableStatusTop,
                    LocalStableNavigationBarBottom provides stableNavBottom
                ) {
                    MainApp(
                        openPlayerRequest = openPlayerRequest,
                        pendingWorkToken = pendingWorkToken,
                        onWorkTokenConsumed = { pendingWorkToken = null }
                    )
                }
            }
        }
    }

    /**
     * 记住 Intent 里带的作品链接。
     *
     * 不在这里直接导航：冷启动时导航图还没组合出来，热启动时又得抢在
     * "用户当前所在页面"之上跳转 —— 两种时序都不一样。统一交给
     * `AppNavGraph` 的 `LaunchedEffect` 处理，这里只负责把线索存下来。
     */
    private fun acceptWorkLink(incoming: Intent?) {
        if (incoming == null) return
        WorkLink.tokenFromUri(incoming.data)?.let { pendingWorkToken = it }
        // 消费完把 data 清掉：同一份 Intent 在配置变化后被重新读到时不该再跳一次
        incoming.data = null
    }

    override fun onStop() {
        // 退到后台 / 被系统回收前落一次最终位置，冷启动恢复迷你播放器时用它。
        AudioController.persistSession(synchronous = true)
        super.onStop()
    }

    companion object {
        /**
         * 通知栏 / 锁屏点击进入时带上的标记：[PlaybackService] 用它让 App 直接展开播放器。
         */
        const val EXTRA_OPEN_PLAYER = "com.arcaneintellect.app.extra.OPEN_PLAYER"
    }
}

@Composable
fun MainApp(
    openPlayerRequest: Int = 0,
    pendingWorkToken: String? = null,
    onWorkTokenConsumed: () -> Unit = {}
) {
    val navController = rememberNavController()
    val homeViewModel: HomeViewModel = viewModel()
    val searchViewModel: SearchViewModel = viewModel()

    // 字典准备已改为「首次点高级搜索里的字典筛选时」触发，不再拦截冷启动。
    // 老用户一进 App 就是主界面；需要字典时搜索页会自行弹出准备页。

    // 悬浮玻璃元素的统一取样源：内容层挂 layerBackdrop，底栏/迷你播放器挂 drawBackdrop
    val backdrop = rememberLayerBackdrop()
    val bottomBarState = remember { BottomBarState() }
    val collapseBottomBar by AppPrefs.collapseBottomBar.collectAsState()
    val playerState by AudioController.state.collectAsState()

    /**
     * 通知权限（Android 13+）。
     *
     * 放在"第一次真的开始播放"这一刻问，而不是一打开 App 就弹：那时用户还不知道
     * 这个权限是干嘛用的。没有它的话前台服务仍然在跑、声音照旧，但通知与系统
     * 媒体卡片不显示 —— 等于白接了一套媒体会话。
     */
    val context = LocalContext.current

    // 「有新版本」圆点：底栏的「设置」图标与设置页的「关于」行共用这一份判断。
    // 存的是上次检查到的版本号，和当前安装版本比一次 —— 装上新版本后圆点自己消失。
    val pendingUpdate by AppPrefs.updateAvailableVersion.collectAsState()
    val installedVersion = remember(context) { AppVersion.installedName(context) }
    val hasUpdate = remember(pendingUpdate, installedVersion) {
        pendingUpdate.isNotBlank() && UpdateChecker.isNewer(pendingUpdate, installedVersion)
    }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(playerState.isPlaying) {
        if (!playerState.isPlaying) return@LaunchedEffect
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@LaunchedEffect
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val tabs = remember(hasUpdate) { bottomNavItems(hasUpdate) }
    val tabIndex = tabs.indexOfFirst { it.route == currentRoute }
    val showBottomBar = tabIndex >= 0
    fun selectTab(route: String) {
        val from = navController.currentDestination?.route
        if (from != currentRoute || from !in Routes.topLevel || route == from) return
        navController.navigate(route) {
            launchSingleTop = true
            restoreState = true
        }
    }
    // 播放器是覆盖层，不占路由 —— 只要在播就有迷你栏（展开时被覆盖层盖住）。
    val showMiniPlayer = playerState.isActive

    // ── 迷你播放器 → 全屏播放器的展开动画 ──
    // 播放器不占路由：作为覆盖层从底部滑入（点迷你栏、点详情页的音频都走这里），
    // 收起时原路滑回去，而不是 NavHost 的整页 scale/fade。
    val overlayScope = rememberCoroutineScope()
    val overlayProgress = remember { Animatable(0f) }
    var playerOverlayVisible by remember { mutableStateOf(false) }
    // 作品卡进入时自增：PlayerScreen 收到后把 pager 复位到左页。
    // 迷你播放器 / 通知进入不增，恢复上次停留的页。
    var playerPageResetToken by remember { mutableIntStateOf(0) }

    /**
     * 「从播放器右上角进入的那个作品详情」的路由。
     *
     * 播放器是覆盖层、不占返回栈：从播放页点「打开作品详情」时关掉覆盖层再 navigate，
     * 此时按返回只会 pop 回"打开播放器之前"的页面，而不是回到播放页 —— 用户会觉得返回错了。
     * 记住这条路由，在这个详情页返回时重新展开播放器即可。
     *
     * 只在**当前路由恰好等于它**时生效，其它详情页 / 从别处进入的同一详情页不受影响。
     */
    var detailFromPlayerRoute by remember { mutableStateOf<String?>(null) }

    // 一旦离开这条路由（例如从该详情又跳到别的页面），标记就失效，
    // 避免之后在无关页面按返回时莫名弹出播放器。
    LaunchedEffect(currentRoute) {
        if (detailFromPlayerRoute != null && currentRoute != detailFromPlayerRoute) {
            detailFromPlayerRoute = null
        }
    }

    /**
     * 播放器覆盖层是否已经"预热挂载"过。
     *
     * 常驻组合要花一次组合 + 测量（含 44 行字幕），如果放在**冷启动第一帧**里，
     * 会把首页的首帧推后 —— 那就把卡顿从"点播放器"搬到了"打开 App"。
     *
     * 所以等首帧画完、再等一小会儿（让首页的卡片入场动画先跑），才真正挂上去。
     * 用户从看到首页到去点迷你播放器，远不止 500ms，所以正常情况下等他点的时候
     * 早就预热完了。
     */
    var playerOverlayWarm by remember { mutableStateOf(false) }

    /**
     * 播放器是否接管返回（展开时吞掉返回用于收起自己）。
     *
     * 与 [playerOverlayVisible] 分开：覆盖层收起动画还在跑时，它仍然可见，
     * 但返回处理必须**立即**交还给 NavHost —— 否则从播放页点「打开作品详情」
     * 后进入的详情页，侧滑返回会被这个还没关掉的处理器吞掉。
     *
     * 用户要求删掉播放器的跟手下滑返回，改为一次性返回（见下方返回策略 ③）。
     */
    var playerBackHandling by remember { mutableStateOf(false) }

    fun openPlayerOverlay() {
        if (playerOverlayVisible) return
        playerOverlayVisible = true
        playerBackHandling = true
        overlayScope.launch {
            overlayProgress.snapTo(0f)
            overlayProgress.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = 1f,
                    stiffness = 320f,
                    visibilityThreshold = OVERLAY_VISIBILITY_THRESHOLD
                )
            )
        }
    }

    /** 从作品详情 / 作品卡进入播放页：复位到左页后展开。 */
    fun openPlayerFromWork() {
        playerPageResetToken++
        openPlayerOverlay()
    }

    /** 立即交还返回处理，再播收起动画（动画期间覆盖层仍可见，但不再吃返回）。 */
    fun closePlayerOverlay() {
        playerBackHandling = false
        overlayScope.launch {
            overlayProgress.animateTo(
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = 1f,
                    stiffness = 380f,
                    visibilityThreshold = OVERLAY_VISIBILITY_THRESHOLD
                )
            )
            playerOverlayVisible = false
        }
    }

    // 从通知 / 锁屏点进来：直接展开播放器，而不是停在首页让用户自己点迷你栏
    LaunchedEffect(openPlayerRequest) {
        if (openPlayerRequest > 0 && playerState.isActive) openPlayerOverlay()
    }

    // 注意：返回键处理放在 PlayerSlideOverlay 内部。
    // 这里注册会早于 NavHost，返回手势会先被底层导航消费，导致播放页不关闭、
    // 反而把播放页下面的页面 pop 掉。覆盖层在 NavHost 之后组合，才能拿到更高优先级。

    /**
     * 预热：首帧画完之后再挂播放器覆盖层。
     *
     * `withFrameNanos` 会等到下一帧的时间点 —— 也就是首帧真的画完了，
     * 这样挂载成本不会计入冷启动的首帧。随后再等 500ms，让首页的卡片入场
     * 动画（400ms + 错峰）先跑完，避免这次挂载抢帧。
     */
    LaunchedEffect(Unit) {
        withFrameNanos { }
        kotlinx.coroutines.delay(500)
        playerOverlayWarm = true
    }

    // 启动时恢复登录会话：先用本地令牌铺出已登录态，再在后台校验/静默重登。
    // 放在 Compose 里而不是 Application 中，是为了不拖慢首帧 —— 未登录也完全不阻塞浏览。
    LaunchedEffect(Unit) {
        AuthManager.restoreSession()
    }

    // 播放开始时写入收听历史；进度节流写盘（每变化 2% 才落一次）
    LaunchedEffect(playerState.workId) {
        if (playerState.workId != 0) {
            AsmrRepository.peekWork(playerState.workId)?.let { work ->
                LibraryStore.pushHistory(work, work.coverUrl(AsmrRepository.host))
            }
        }
    }
    var lastSavedProgress by remember { mutableStateOf(0f) }
    LaunchedEffect(playerState.progress, playerState.workId) {
        if (playerState.workId != 0 && playerState.durationMs > 0) {
            if (kotlin.math.abs(playerState.progress - lastSavedProgress) >= 0.02f) {
                lastSavedProgress = playerState.progress
                LibraryStore.setProgress(playerState.workId, playerState.progress)
            }
        }
    }

    /**
     * 字幕预热 —— **播放开始时就准备**，而不是等播放器打开。
     *
     * 这是"点迷你播放器卡顿"的修法：旧实现把"取文件树 → 找字幕 → 下载 → 解析"
     * 全塞在播放器组合期间的 LaunchedEffect 里，冷启动时还要拉最大 6MB 的树。
     *
     * 这里监听「作品 + 当前曲目」的变化，在后台把结果算好放进 LyricsLoader 的内存缓存；
     * 播放器的字幕页首帧直接读缓存，组合期间零网络、零解析。
     *
     * 注意 key 用 `index` 而不是 `trackTitle`：同一作品连续两首同名文件时，
     * 只按标题变化会漏掉预热。`workSourceId` 也进 key，因为它决定能不能命中
     * 按 RJ 号落盘的文件树与字幕缓存。
     */
    LaunchedEffect(playerState.workId, playerState.index, playerState.workSourceId) {
        val track = playerState.currentTrack
        if (track == null) {
            AiAsrCoordinator.cancelPendingAuto()
            return@LaunchedEffect
        }
        LyricsLoader.prefetch(
            workId = playerState.workId,
            sourceId = playerState.workSourceId,
            trackPath = track.path,
            trackTitle = track.title
        )
        // 自动语音识别：只有确认「这一首没有文件字幕」且 AI 设置允许时才尝试
        // （开关、模型、电量、Wi-Fi、温控的门槛都在协调器里判断）
        val load = LyricsLoader.cached(playerState.workId, track.path)
        if (load == LyricsLoad.None) {
            AiAsrCoordinator.maybeAutoStart(
                workId = playerState.workId,
                sourceId = playerState.workSourceId,
                track = track
            )
        } else {
            AiAsrCoordinator.cancelPendingAuto()
        }
    }

    /**
     * 封面加载不需要在这里预热。
     *
     * 播放器覆盖层现在**常驻组合**（见下方 `playerOverlayWarm`），它的
     * `AsyncImage` 在挂载那一刻就自己发起加载了 —— 比手动 enqueue 更准，
     * 因为它用的是真实的请求尺寸（底图只要 96px 的小图，大封面才要原尺寸）。
     * 手动再 enqueue 一份反而会多解码一次、多占一份缓存。
     */

    val textViewerFile by TextViewerState.file.collectAsState()
    val density = LocalDensity.current
    val layout = LocalLayoutDirection.current
    val systemGestures = WindowInsets.systemGestures
    val tabSwipe = Modifier.topLevelTabSwipe(
        currentIndex = tabIndex,
        pageCount = tabs.size,
        enabled = showBottomBar && !playerOverlayVisible && textViewerFile == null,
        leftInset = systemGestures.getLeft(density, layout),
        rightInset = systemGestures.getRight(density, layout),
        onPageChange = { selectTab(tabs[it].route) }
    )

    Box(modifier = Modifier.fillMaxSize()) {
        val navInsetModifier = LocalStableNavigationBarBottom.current?.let { stable ->
            Modifier.padding(bottom = stable)
        } ?: Modifier.navigationBarsPadding()
        val bottomBarVisible = showBottomBar && (!collapseBottomBar || !bottomBarState.collapsed)
        // 标准底部导航栏：整条贴底铺满宽度，迷你播放器浮在其上方（带左右边距）
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            bottomBar = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // ── 迷你播放器（扁平表面，位于底栏上方）──
                    AnimatedVisibility(
                        visible = showMiniPlayer,
                        enter = slideInVertically(
                            initialOffsetY = { it },
                            animationSpec = spring(dampingRatio = 0.8f, stiffness = 300f)
                        ) + fadeIn(),
                        exit = slideOutVertically(
                            targetOffsetY = { it },
                            animationSpec = spring(dampingRatio = 0.8f, stiffness = 300f)
                        ) + fadeOut()
                    ) {
                        MiniPlayerBar(
                            title = playerState.trackTitle,
                            subtitle = playerState.workTitle,
                            // 迷你栏跟随播放页同一套 AI 译文开关：打开翻译时显示译文标题
                            playerState = playerState,
                            playerWork = remember(playerState.workId) {
                                AsmrRepository.peekWork(playerState.workId)
                            },
                            coverUrl = playerState.coverUrl,
                            isPlaying = playerState.isPlaying,
                            progress = playerState.progress,
                            hasNext = playerState.hasNext,
                            onClick = { openPlayerOverlay() },
                            onToggle = { AudioController.togglePlayPause() },
                            onNext = { AudioController.next() },
                            modifier = Modifier
                                // 底栏不可见时（如二级页）由迷你播放器自己避让系统导航栏
                                .then(if (!bottomBarVisible) navInsetModifier else Modifier)
                                .padding(horizontal = 16.dp)
                                .padding(bottom = 8.dp),
                            backdrop = backdrop
                        )
                    }
                    // ── 标准底部导航栏 ──
                    AnimatedVisibility(
                        visible = bottomBarVisible,
                        // ⚠️ 必须带 expandVertically / shrinkVertically：
                        // 只有 slide + fade 时，底栏在动画期间仍占满 64dp，动画结束才从 Column 里
                        // 移除 —— 于是迷你播放器**瞬间**下移 64dp（就是那个"闪现换位置"）。
                        // 加上尺寸过渡后，Column 每帧都在改高度，迷你播放器会平滑跟随。
                        enter = slideInVertically(
                            initialOffsetY = { it },
                            animationSpec = spring(dampingRatio = 0.8f, stiffness = 300f)
                        ) + fadeIn() + expandVertically(
                            animationSpec = tween(260),
                            expandFrom = Alignment.Top
                        ),
                        exit = slideOutVertically(
                            targetOffsetY = { it },
                            animationSpec = spring(dampingRatio = 0.8f, stiffness = 300f)
                        ) + fadeOut() + shrinkVertically(
                            animationSpec = tween(260),
                            shrinkTowards = Alignment.Top
                        )
                    ) {
                        BottomTabBar(
                            tabs = tabs,
                            currentRoute = currentRoute,
                            onSelect = ::selectTab,
                            modifier = tabSwipe
                        )
                    }
                }
            }
        ) {
            // 内容层作为 Backdrop 取样源，供悬浮底栏/迷你播放器实时取下方内容做折射
            Box(modifier = Modifier.fillMaxSize().then(tabSwipe).glassBackdropSource(backdrop)) {
                CompositionLocalProvider(LocalBottomBarState provides bottomBarState) {
                    AppNavGraph(
                        navController = navController,
                        homeViewModel = homeViewModel,
                        searchViewModel = searchViewModel,
                        pendingWorkToken = pendingWorkToken,
                        onWorkTokenConsumed = onWorkTokenConsumed,
                        // 作品卡 / 外链进入：强制播放页回左页；迷你播放器 / 通知进入恢复上次页
                        onOpenPlayer = ::openPlayerFromWork
                    )
                }
            }
        }

        // ── 播放器覆盖层（**常驻组合**）──
        //
        // 只要"有播放内容"就挂上它，而不是等第一次点迷你播放器。
        // 展开时它整块在屏幕下方（progress = 0）、不绘制、不接收触摸，
        // 所以挂着的代价几乎为零；换来的是第一次展开只跑位移动画，
        // 不再在点击那一帧组合"全屏模糊底图 + Pager + 44 行字幕"。
        //
        // 这也是"首次点迷你播放器卡顿"的正解：数据预取（LyricsLoader.prefetch）
        // 只解决了网络与解析，组件本身的组合/测量得靠常驻组合来预热。
        //
        // `|| playerOverlayVisible` 是兜底：万一下手很快，预热还没完成就点了，
        // 也要能正常展开（此时按老路径付一次组合成本，行为与改动前一致）。
        if (playerState.isActive && (playerOverlayWarm || playerOverlayVisible)) {
            PlayerSlideOverlay(
                progress = { overlayProgress.value },
                visible = playerOverlayVisible,
                onBack = { closePlayerOverlay() },
                // 从播放器回到当前作品详情：收起覆盖层后导航到详情页。
                onOpenWork = {
                    val workId = AudioController.state.value.workId
                    if (workId > 0) {
                        // 记住来源：从这条详情返回时要重新展开播放器（播放器不占返回栈）。
                        detailFromPlayerRoute = Routes.detail(workId)
                        closePlayerOverlay()
                        navController.navigate(detailFromPlayerRoute!!)
                    }
                },
                // 从播放页字幕空态跳到 AI 设置页下载语音识别模型
                onOpenAiSettings = {
                    closePlayerOverlay()
                    navController.navigate(Routes.SETTINGS_AI)
                },
                pageResetToken = playerPageResetToken
            )
        }

        // ── 文本查看器覆盖层 ──
        //
        // 挂在最外层、与播放器覆盖层并列：它要盖住迷你播放器与底栏，
        // 而且**不能**再用 Dialog —— 对话框窗口会在退出动画期间留一层
        // 系统遮罩，表现为"关闭后约一秒的灰色、点不动的界面"。
        //
        // 退出动画期间状态已经变回 null，所以要多留一份 lastFile 给
        // AnimatedVisibility 播完再走。
        var lastTextViewerFile by remember { mutableStateOf<OpenableFile?>(null) }
        LaunchedEffect(textViewerFile) {
            if (textViewerFile != null) lastTextViewerFile = textViewerFile
        }
        AnimatedVisibility(
            visible = textViewerFile != null,
            // 与播放器覆盖层同一套弹簧：从底部推上来、原路滑下去
            enter = slideInVertically(
                initialOffsetY = { it },
                animationSpec = spring(dampingRatio = 1f, stiffness = 320f)
            ) + fadeIn(tween(200)),
            exit = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = spring(dampingRatio = 1f, stiffness = 380f)
            ) + fadeOut(tween(180))
        ) {
            lastTextViewerFile?.let { file ->
                TextViewerPage(file = file, onClose = { TextViewerState.close() })
            }
        }

        // ── 全局返回策略 ──
        //
        // 所有返回处理集中在这里，按优先级分发。它组合在 NavHost 与覆盖层**之后**，
        // 注册的 OnBackPressedCallback 优先级高于 NavHost 内置的处理器，因此能覆盖它。
        // 三个场景（对应之前的三处不合理）：
        //
        //  1. 顶层页（首页 / 收藏 / 设置）：返回栈非空时才注册 BackHandler，
        //     popBackStack 回上一个 tab（普通动画，不跟手）。返回栈空（首页）时
        //     **不注册**任何处理器 —— 让 Android 14+ 系统原生预测返回接管，
        //     保留跟手返回桌面的效果。
        //  2. 播放器展开：一次性 BackHandler 收起播放器（用户明确要求删掉跟手下滑返回）。
        //  3. 二级页（含从播放页打开的作品详情）：不在此注册任何处理器，
        //     交给 NavHost 内置的预测返回，横滑跟手 pop。
        //
        // 注意：文本查看器的返回也在这里统一分发（优先级最高），
        // TextViewerPage 内部不再注册自己的 BackHandler，避免两处处理器打架。
        val atTopLevel = currentRoute in Routes.topLevel

        // ① 文本查看器打开：关闭它（一次性回调，无跟手 —— 查看器是弹层，不需要拖拽）
        BackHandler(enabled = textViewerFile != null) {
            TextViewerState.close()
        }

        // ①b 从播放器右上角进入的作品详情：返回时先 pop 掉详情，再重新展开播放器。
        // 播放器是覆盖层、不占返回栈，光靠 NavHost 的 pop 会回到"打开播放器之前"的页面。
        // 仅当前路由恰好是那条详情时生效，不影响其它详情页的返回。
        BackHandler(enabled = detailFromPlayerRoute != null &&
            currentRoute == detailFromPlayerRoute && textViewerFile == null) {
            detailFromPlayerRoute = null
            navController.popBackStack()
            openPlayerOverlay()
        }

        // ② tab 间返回（tab2 → tab1）：注册 BackHandler 覆盖 NavHost，popBackStack 走
        // 普通横滑转场，**不跟手**（用户明确要求）。
        // ⚠️ 首页（Routes.HOME）**不 pop**：底栏切 tab 会在栈里留下
        // HOME → SETTINGS → HOME 这样的记录，如果首页返回也 pop，就会从首页
        // 莫名其妙回到设置页 —— 而且首页内容区横滑时会被系统预测返回误判成
        // 返回手势，于是"滑板块"变成了"跳到设置 tab"。
        // 所以首页栈非空时注册一个**空操作**处理器吞掉返回；栈空时**不注册**，
        // 让 Android 14+ 系统原生预测返回接管，保留跟手返回桌面的效果。
        BackHandler(enabled = atTopLevel && !playerBackHandling && textViewerFile == null &&
            (currentRoute != Routes.HOME || navController.previousBackStackEntry != null)) {
            // 首页：吞掉返回，什么都不做（绝不 pop 到别的 top-level tab）
            if (currentRoute != Routes.HOME && navController.previousBackStackEntry != null) {
                navController.popBackStack()
            }
        }

        // ③ 播放器展开：一次性收起（用户明确要求删掉跟手下滑返回）。
        // 下方 ④ 二级页交给 NavHost 内置预测返回横滑 pop。
        BackHandler(enabled = playerBackHandling && textViewerFile == null) {
            closePlayerOverlay()
        }
    }
}
