package com.arcaneintellect.app.ui.navigation

import com.arcaneintellect.app.data.prefs.AppPrefs
import com.arcaneintellect.app.data.repo.DictionaryQuery
import com.arcaneintellect.app.data.repo.AsmrRepository
import com.arcaneintellect.app.data.model.SearchNamespaces
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.arcaneintellect.app.ui.screen.auth.AccountSettingsScreen
import com.arcaneintellect.app.ui.screen.auth.LoginScreen
import com.arcaneintellect.app.ui.screen.detail.DetailScreen
import com.arcaneintellect.app.ui.screen.detail.DetailViewModel
import com.arcaneintellect.app.ui.screen.home.HomeScreen
import com.arcaneintellect.app.ui.screen.home.HomeViewModel
import com.arcaneintellect.app.ui.screen.library.LibraryScreen
import com.arcaneintellect.app.ui.screen.library.PlaylistDetailScreen
import com.arcaneintellect.app.ui.screen.link.WorkLinkScreen
import com.arcaneintellect.app.ui.screen.search.SearchScreen
import com.arcaneintellect.app.ui.screen.search.SearchViewModel
import com.arcaneintellect.app.ui.screen.settings.AboutSettingsScreen
import com.arcaneintellect.app.ui.screen.settings.AppearanceSettingsScreen
import com.arcaneintellect.app.ui.screen.settings.CacheSettingsScreen
import com.arcaneintellect.app.ui.screen.settings.DataSettingsScreen
import com.arcaneintellect.app.ui.screen.settings.PlaybackSettingsScreen
import com.arcaneintellect.app.ui.screen.settings.ServerSettingsScreen
import com.arcaneintellect.app.ui.screen.settings.SettingsScreen
import androidx.lifecycle.viewmodel.compose.viewModel

/** 路由表（字符串常量 + 构造辅助，与 comicApp 的组织方式一致） */
object Routes {
    const val HOME = "home"
    /** 搜索页：搜索输入与结果展示在同一页，提交检索后原地切换、不再跳转 */
    const val SEARCH = "search"

    /**
     * 外部链接 / RJ 号的落地页：进来把线索换成 workId 就立刻跳详情。
     *
     * 它不是给人看的页面（只在换 id 的那一两百毫秒里可见），存在的意义是
     * 让"冷启动被链接拉起"与"搜索框敲 RJ 号"共用同一条解析 + 报错路径。
     */
    const val WORK_LINK = "work-link/{token}"

    /** [WORK_LINK] 的构造辅助；token 可能是 `<WORK_ID>` 也可能是一串数字。 */
    fun workLink(token: String) = "work-link/${android.net.Uri.encode(token)}"

    /**
     * 详情页点标签 / 声优 / 社团的**直达检索**入口。
     *
     * 这是一条**中转路由**：进来把 kind/id/name 解析成条件、交给共享的
     * [SearchViewModel] 发起检索，然后立刻转进 [Routes.SEARCH]。
     * 搜索页与结果页是同一页，startSearch 已置 showResults，进来直接显示结果，
     * 用户能在顶部就地编辑这次检索。
     *
     * [kind] 取值 `tag` / `va` / `circle`（与 [com.arcaneintellect.app.data.model.SearchNamespaces]
     * 一致）。名字可能含空格与 `/`，所以调用方要用
     * [android.net.Uri.encode] 编过再拼。
     */
    const val DICTIONARY_RESULT = "dictionary/{kind}/{id}/{name}"
    fun dictionaryResult(kind: String, id: String, name: String) =
        "dictionary/$kind/${android.net.Uri.encode(id)}/${android.net.Uri.encode(name)}"

    const val LIBRARY = "library"
    const val SETTINGS = "settings"

    const val DETAIL = "detail/{workId}"
    fun detail(workId: Int) = "detail/$workId"

    // 播放器**没有路由**：它是 MainActivity 里的常驻覆盖层（见 `PlayerSlideOverlay`），
    // 详情页点音频与点迷你栏走同一个 `openPlayerOverlay()`，入场动画因此一致。

    /** 收藏夹详情（从收藏 → 列表点进） */
    const val PLAYLIST_DETAIL = "playlist/{playlistId}"
    fun playlist(playlistId: String) = "playlist/$playlistId"

    /** 字幕效果预览（独立演示页，与真实音频无关） */

    const val SETTINGS_SERVER = "settings/server"

    /** 播放设置（设置 → 播放）：后台保护、自动播放与防社死模式 */
    const val SETTINGS_PLAYBACK = "settings/playback"

    const val SETTINGS_APPEARANCE = "settings/appearance"
    const val SETTINGS_DATA = "settings/data"

    /** 缓存管理（设置 → 数据 → 缓存管理） */
    const val SETTINGS_CACHE = "settings/cache"
    const val SETTINGS_ABOUT = "settings/about"

    /** 本地 AI：模型管理、翻译显示与语音识别开关 */
    const val SETTINGS_AI = "settings/ai"

    /** 账号管理（设置 → 账号） */
    const val SETTINGS_ACCOUNT = "settings/account"

    /** 登录 / 注册页 */
    const val LOGIN = "login"

    /** 显示底部导航栏的顶层路由（「搜索」不进底栏，入口在首页顶栏右上角） */
    val topLevel = setOf(HOME, LIBRARY, SETTINGS)
}

/** 页面切换动画统一的时长（毫秒） */
private const val PAGE_TRANSITION_MS = 300

/** 底层页的视差位移：滑出/滑入时只移动 1/3 屏宽（而不是整屏） */
private const val PAGE_PARALLAX_DIVISOR = 3

/**
 * 导航图 —— 所有页面共用同一套横向滑动转场（不再按路由分别定义动画）：
 *
 *  - **进入（push）**：新页从右侧整屏滑入，旧页向左让出 1/3 屏宽；
 *  - **返回（pop）**：当前页向右整屏滑出，上一页从左侧 1/3 屏宽滑回原位。
 *
 * 两个关键点：
 *  1. **无透明度变化**：转场里没有任何 `fadeIn` / `fadeOut`，只有位移。
 *  2. **返回手势跟手**：manifest 已打开 `android:enableOnBackInvokedCallback`，
 *     系统预测返回（Android 14+ 侧滑）会把手指进度交给 NavHost，由
 *     `SeekableTransitionState` 按进度驱动 pop 转场。返回方向特意用
 *     [LinearEasing]：进度与位移保持 1:1 线性，页面才会精确跟着手指走；
 *     用缓动曲线的话中途会"超车/滞后"。松手后 NavHost 从当前进度继续补完或回弹。
 *
 * 播放器**不在这张图里**：它是 `MainActivity` 里常驻组合的覆盖层
 * （`PlayerSlideOverlay`），不管是点迷你播放器还是点详情页的音频，
 * 都是自下而上滑入。曾经它是一条路由（缩放进入），两条路径的动画因此不一致 ——
 * 从详情页点音频会"从屏幕中间展开"，从迷你栏点却是"从下往上"。
 *
 * @param pendingWorkToken 从外部链接带进来的作品线索（`<WORK_ID>` / 数字 id）。
 *   非空时导航到 [Routes.WORK_LINK] 去换 workId —— 冷启动（系统点了链接拉起 App）
 *   与热启动（App 已在后台）都由 `MainActivity` 塞进这个参数。
 * @param onWorkTokenConsumed 线索已经被受理，调用方应把它清空，否则重组时会再跳一次
 * @param onOpenPlayer 打开播放器覆盖层。详情页点音频时调用；由 `MainActivity`
 *   传入自己的 `openPlayerOverlay`，这样详情页与迷你栏共用同一段入场动画。
 */
@Composable
fun AppNavGraph(
    navController: NavHostController,
    homeViewModel: HomeViewModel,
    searchViewModel: SearchViewModel,
    pendingWorkToken: String? = null,
    onWorkTokenConsumed: () -> Unit = {},
    onOpenPlayer: () -> Unit = {}
) {
    LaunchedEffect(pendingWorkToken) {
        val token = pendingWorkToken?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        navController.navigate(Routes.workLink(token)) { launchSingleTop = true }
        onWorkTokenConsumed()
    }

    // 作品卡点击统一走这里：永远进作品详情页（作品信息 / 可播放组 / 文件树都在详情页，
    // 播放页只负责播放）。所有列表页（首页 / 搜索 / 收藏 / 下载 / 字典结果 / 播放页跳转）
    // 共用这一条路径；可播放组偏好只影响详情页里的排序，不再点卡直接播放。
    fun onWorkClick(workId: Int) {
        navController.navigate(Routes.detail(workId))
    }

    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    fun enterDirection(from: String?, to: String?): Int {
        val start = Routes.topLevel.indexOf(from)
        val end = Routes.topLevel.indexOf(to)
        if (start < 0 || end < 0 || start == end) return 1
        return if ((end > start) != rtl) 1 else -1
    }

    NavHost(
        navController = navController,
        startDestination = Routes.HOME,
        // 统一转场：横向滑动、无透明度；返回方向线性缓动，配合预测返回手势跟手拖拽
        enterTransition = {
            val direction = enterDirection(initialState.destination.route, targetState.destination.route)
            slideInHorizontally(
                initialOffsetX = { direction * it },
                animationSpec = tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)
            )
        },
        exitTransition = {
            val direction = enterDirection(initialState.destination.route, targetState.destination.route)
            slideOutHorizontally(
                targetOffsetX = { -direction * it / PAGE_PARALLAX_DIVISOR },
                animationSpec = tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)
            )
        },
        popEnterTransition = {
            val direction = enterDirection(targetState.destination.route, initialState.destination.route)
            slideInHorizontally(
                initialOffsetX = { -direction * it / PAGE_PARALLAX_DIVISOR },
                animationSpec = tween(PAGE_TRANSITION_MS, easing = LinearEasing)
            )
        },
        popExitTransition = {
            val direction = enterDirection(targetState.destination.route, initialState.destination.route)
            slideOutHorizontally(
                targetOffsetX = { direction * it },
                animationSpec = tween(PAGE_TRANSITION_MS, easing = LinearEasing)
            )
        }
    ) {
        composable(Routes.HOME) {
            HomeScreen(
                viewModel = homeViewModel,
                // 顶栏左侧的搜索按钮：进入搜索页（不再在首页内嵌搜索框）
                onOpenSearch = {
                    // 回到历史视图，作为一次干净的起点（搜索页与结果页同一页）
                    searchViewModel.enterSearchFromHome()
                    navController.navigate(Routes.SEARCH) {
                        launchSingleTop = true
                    }
                },
                onWorkClick = { onWorkClick(it) }
            )
        }

        composable(Routes.SEARCH) {
            SearchScreen(
                viewModel = searchViewModel,
                // 搜索提交后不导航：startSearch 置 showResults，本页原地切到结果视图
                onOpenRj = { rj -> navController.navigate(Routes.workLink(rj)) },
                onWorkClick = { onWorkClick(it) },
                onBack = { navController.popBackStack() },
                // 首次保存说明弹窗「打开常搜」：把收藏页切到常搜 tab（id=3）再跳过去
                onOpenSavedSearches = {
                    AppPrefs.setLibraryTab(3)
                    navController.navigate(Routes.LIBRARY) {
                        launchSingleTop = true
                    }
                }
            )
        }

        // 标签 / 声优 / 社团**直达**中转：解析成条件 → 共享搜索 VM 发起检索 → 进结果页。
        // 结果页顶部可直接编辑，用户不必返回详情页再点一次。
        composable(
            route = Routes.DICTIONARY_RESULT,
            arguments = listOf(
                navArgument("kind") { type = NavType.StringType },
                navArgument("id") { type = NavType.StringType },
                navArgument("name") { type = NavType.StringType }
            )
        ) { entry ->
            val kind = entry.arguments?.getString("kind").orEmpty()
            val id = entry.arguments?.getString("id").orEmpty()
            val name = entry.arguments?.getString("name").orEmpty()
            // 自包含：名字从路由里带过来；标签若在本地字典里能查到，
            // 就用字典里那份（它带**原始名**，多条件检索才需要对得上）
            val query = resolveDictionaryQuery(kind, id, name)
            LaunchedEffect(query) {
                val q = query ?: run {
                    // 参数不合法（正常不会发生）——直接退回，别卡在一个空页面
                    navController.popBackStack()
                    return@LaunchedEffect
                }
                // 交给共享的搜索 VM：填入一个已选条件、发起检索并记历史。
                // 然后进搜索页 —— startSearch 已置 showResults，直接显示结果，
                // 用户能就地改这次检索，而不是只看只读标题。
                searchViewModel.searchByCondition(q.condition)
                navController.navigate(Routes.SEARCH) {
                    // 摘掉这个中转页：返回时直接回到详情页，不会再触发一次检索
                    popUpTo(Routes.DICTIONARY_RESULT) { inclusive = true }
                    launchSingleTop = true
                }
            }
        }

        composable(Routes.LIBRARY) {
            LibraryScreen(
                onWorkClick = { onWorkClick(it) },
                onOpenPlaylist = { navController.navigate(Routes.playlist(it.id)) },
                // 点已保存的搜索组合：用共享 VM 重放这组检索，再进搜索页直接看结果
                onOpenSavedSearch = { entry ->
                    searchViewModel.runSavedSearch(entry)
                    navController.navigate(Routes.SEARCH) {
                        launchSingleTop = true
                    }
                },
                // 共享搜索 VM：「常用搜索」页选中组合后直接发起检索并展示结果
                searchViewModel = searchViewModel
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                onOpenServer = { navController.navigate(Routes.SETTINGS_SERVER) },
                onOpenPlayback = { navController.navigate(Routes.SETTINGS_PLAYBACK) },
                onOpenAppearance = { navController.navigate(Routes.SETTINGS_APPEARANCE) },
                onOpenData = { navController.navigate(Routes.SETTINGS_DATA) },
                onOpenAccount = { navController.navigate(Routes.SETTINGS_ACCOUNT) },
                onOpenAbout = { navController.navigate(Routes.SETTINGS_ABOUT) },
                onOpenAi = { navController.navigate(Routes.SETTINGS_AI) }
            )
        }

        composable(Routes.SETTINGS_ACCOUNT) {
            AccountSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenLogin = { navController.navigate(Routes.LOGIN) }
            )
        }

        // 收藏夹详情：路由里只带 id，页面自己用 /api/playlist/get-playlist-metadata 取元数据
        composable(
            route = Routes.PLAYLIST_DETAIL,
            arguments = listOf(navArgument("playlistId") { type = NavType.StringType })
        ) { entry ->
            val playlistId = entry.arguments?.getString("playlistId") ?: ""
            PlaylistDetailScreen(
                playlistId = playlistId,
                onBack = { navController.popBackStack() },
                onWorkClick = { onWorkClick(it) }
            )
        }

        composable(Routes.LOGIN) {
            LoginScreen(
                onBack = { navController.popBackStack() },
                // 登录成功后回到账号页（登录页是从账号页进来的）
                onLoggedIn = { navController.popBackStack() }
            )
        }

        composable(Routes.SETTINGS_SERVER) {
            ServerSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.SETTINGS_PLAYBACK) {
            PlaybackSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.SETTINGS_APPEARANCE) {
            AppearanceSettingsScreen(
                onBack = { navController.popBackStack() }
            )
        }
        composable(Routes.SETTINGS_DATA) {
            DataSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenCache = { navController.navigate(Routes.SETTINGS_CACHE) }
            )
        }
        composable(Routes.SETTINGS_CACHE) {
            CacheSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.SETTINGS_ABOUT) {
            AboutSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(Routes.SETTINGS_AI) {
            com.arcaneintellect.app.ui.screen.settings.AiSettingsScreen(
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Routes.WORK_LINK,
            arguments = listOf(navArgument("token") { type = NavType.StringType })
        ) { entry ->
            WorkLinkScreen(
                token = entry.arguments?.getString("token").orEmpty(),
                onResolved = { workId ->
                    // 把自己从返回栈里摘掉：从详情页返回时应该回到"点链接之前那一页"，
                    // 而不是回到这个纯转圈的中转页
                    navController.navigate(Routes.detail(workId)) {
                        popUpTo(Routes.WORK_LINK) { inclusive = true }
                    }
                },
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Routes.DETAIL,
            arguments = listOf(navArgument("workId") { type = NavType.IntType })
        ) { entry ->
            val workId = entry.arguments?.getInt("workId") ?: 0
            val detailViewModel: DetailViewModel = viewModel()
            DetailScreen(
                viewModel = detailViewModel,
                workId = workId,
                onBack = { navController.popBackStack() },
                onOpenPlayer = onOpenPlayer,
                // 点语言版本链接：跳到那个语言版本的详情页
                onOpenWork = { targetId -> navController.navigate(Routes.detail(targetId)) },
                // 点详情页的标签 / 声优 / 社团：直达这些资源的作品检索结果
                onOpenTag = { tagId, name ->
                    navController.navigate(
                        Routes.dictionaryResult(SearchNamespaces.TAG, tagId.toString(), name)
                    )
                },
                onOpenVoiceActor = { vaId, name ->
                    navController.navigate(
                        Routes.dictionaryResult(SearchNamespaces.VOICE_ACTOR, vaId, name)
                    )
                },
                onOpenCircle = { circleId, name ->
                    navController.navigate(
                        Routes.dictionaryResult(SearchNamespaces.CIRCLE, circleId.toString(), name)
                    )
                }
            )
        }

        // 播放器不占路由：它是 `MainActivity` 里的常驻覆盖层，详情页点音频与点迷你栏
        // 都走 `openPlayerOverlay()`，入场动画是同一段"自下而上"。
    }
}

/**
 * 路由参数 → 一次字典资源检索。
 *
 * ## 名字为什么优先用本地字典里的那份
 *
 * 路由里带的是**界面上显示的名字**（标签是中文译名，如 `亲热/甜蜜`）。
 * 而多条件检索串语法认的是**原始名**（`纯爱/甜蜜`），两者不同。
 *
 * 所以能从字典里查到那条、拿到原始名就用字典那份；查不到（字典没更新过）
 * 就退回路由里带的显示名。得到的 [DictionaryQuery.condition] 会交给共享的
 * [SearchViewModel] 发起单条件检索：**按 id 走专用端点**（更精确，
 * 见 `SearchQueryBuilder.singleConditionEndpoint`），同时把这次检索记进历史 ——
 * 历史点开时需要原始名重建条件，所以这里优先查本地字典那一步很重要。
 */
private fun resolveDictionaryQuery(kind: String, id: String, name: String): DictionaryQuery? {
    if (id.isBlank()) return null
    return when (kind) {
        SearchNamespaces.TAG -> {
            val tagId = id.toIntOrNull() ?: return null
            AsmrRepository.cachedSearchTags().firstOrNull { it.id == tagId }
                ?.let { DictionaryQuery.ofTag(it) }
                ?: DictionaryQuery.ofTagItem(tagId, name)
        }

        SearchNamespaces.VOICE_ACTOR -> DictionaryQuery.ofVoiceActor(id, name)

        SearchNamespaces.CIRCLE -> {
            val circleId = id.toIntOrNull() ?: return null
            DictionaryQuery.ofCircle(circleId, name)
        }

        else -> null
    }
}
