package com.mobileagent.ui.nav

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.mobileagent.agent.RunCompletion
import com.mobileagent.data.remote.ReleaseUpdateRules
import com.mobileagent.ui.auth.LoginScreen
import com.mobileagent.ui.chat.ChatScreen
import com.mobileagent.ui.conversations.ConversationListScreen
import com.mobileagent.ui.mcp.McpScreen
import com.mobileagent.ui.plugins.PluginsScreen
import com.mobileagent.ui.onboarding.OnboardingScreen
import com.mobileagent.ui.onboarding.SetupFlowScreen
import com.mobileagent.ui.onboarding.SetupGateViewModel
import com.mobileagent.ui.onboarding.SetupLoadingSplash
import com.mobileagent.ui.settings.PersonalizationScreen
import com.mobileagent.ui.skills.SkillsScreen
import com.mobileagent.ui.tasks.TaskBoardScreen
import com.mobileagent.ui.theme.KaiMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/** One-shot route events emitted by notification/deep-link entry points. */
object PendingChatNavigation {
    private val channel = Channel<Long>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()
    fun request(conversationId: Long) { channel.trySend(conversationId) }
}

/** 桌面快捷方式「任务看板」→ 导航到看板页。 */
object PendingTasksNavigation {
    private val channel = Channel<Unit>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()
    fun request() { channel.trySend(Unit) }
}

object Routes {
    const val CHAT = "chat"
    const val CONVERSATIONS = "conversations"
    const val ONBOARDING = "onboarding"
    const val SKILLS = "skills"
    const val PLUGINS = "plugins"
    const val MCP = "mcp"
    const val PERSONALIZATION = "personalization"
    const val TASKS = "tasks"
    const val MY = "my"
    const val ACCOUNT = "account"
    /** 会员页（状态/权益/卡网购买/兑换码）：从「我的」或聊天执行深度面板进入。 */
    const val MEMBERSHIP = "membership"

    /**
     * 会员页带来源：用于区分「我的 / 聊天 / 云同步 / 云端环境」哪个入口真正带来购买。
     * 来源只做埋点与文案，不参与权益判定。
     */
    fun membership(source: String = "my"): String = "$MEMBERSHIP?source=$source"
    const val TOOL_ENV = "tool_env"
    // 「我的」下的二级设置页（旧版「设置」长页已下线，每个入口一个独立页）
    const val MODEL_SETTINGS = "model_settings"
    /** 配置页 A（两步式）：列表页点进某家供应商的详情页（参数 = providerId）。 */
    const val MODEL_PROVIDER = "model_provider"
    fun modelProvider(providerId: String): String = "$MODEL_PROVIDER/$providerId"
    const val APPEARANCE = "appearance"
    const val DATA_SYNC = "data_sync"
    const val PERMISSIONS_PAGE = "permissions_page"
    const val MEMORY = "memory"
    const val MEMORY_ALL = "memory_all"
    const val NOTIFICATION = "notification"
    const val BACKGROUND = "background"
    const val SUBAGENT = "subagent"
    /** 云端环境：编译/逆向/开发工具开关与能力说明（2026-11-09 用户要求放设置里）。 */
    const val CLOUD_ENV = "cloud_env"
    const val CHANGE_PASSWORD = "change_password"
    const val ABOUT_HELP = "about_help"
    const val LEGAL_USER = "legal_user"
    const val LEGAL_PRIVACY = "legal_privacy"
    /** 「使用说明」：KAI 是什么、有哪些功能、每个怎么用（文档式页面）。 */
    const val GUIDE = "usage_guide"
}

/** 底部一级导航（手机上不超 3 个：对话 / 任务 / 我的）。 */
private enum class MainTab(val route: String, val label: String, val icon: ImageVector) {
    Conversations(Routes.CONVERSATIONS, "对话", Icons.Default.ChatBubbleOutline),
    Tasks(Routes.TASKS, "任务", Icons.Default.Dashboard),
    My(Routes.MY, "我的", Icons.Default.Person),
}

@Composable
fun AppNav() {
    val setupGate: SetupGateViewModel = hiltViewModel()
    val gate by setupGate.gate.collectAsStateWithLifecycle()
    when (gate) {
        SetupGateViewModel.Gate.LOADING -> SetupLoadingSplash()
        // 登录门：没登录态时全屏拦住（登录/注册成功后再看是不是第一次，见 SetupGateViewModel）
        SetupGateViewModel.Gate.LOGIN -> Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            // 横屏/平板：登录表单限宽居中，不拉成一条超宽输入框
            Box(
                modifier = Modifier
                    .widthIn(max = 480.dp)
                    .fillMaxHeight(),
            ) {
                LoginScreen(onDone = setupGate::onLoggedIn)
            }
        }
        SetupGateViewModel.Gate.SETUP -> Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            // 开箱向导：宽屏限宽 640dp，保持单列阅读节奏
            Box(
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxHeight(),
            ) {
                SetupFlowScreen(onFinished = setupGate::finishSetup)
            }
        }
        SetupGateViewModel.Gate.MAIN -> MainNavHost(
            onLogout = setupGate::onLoggedOut,
            onForceLogout = setupGate::forceLogout,
            onSessionInvalid = setupGate::onSessionInvalid,
        )
    }
}

/** 常规主界面（登录过 + 开箱向导走完 / 跳过后才进这里）。 */
@Composable
private fun MainNavHost(
    onLogout: () -> Unit,
    onForceLogout: () -> Unit,
    onSessionInvalid: (String) -> Unit,
) {
    val navController = rememberNavController()
    val noticeViewModel: RunNoticeViewModel = hiltViewModel()
    val banner by noticeViewModel.banner.collectAsStateWithLifecycle()
    val guard: AccountGuardViewModel = hiltViewModel()
    val guardState by guard.state.collectAsStateWithLifecycle()
    // 云端提示词门禁：安装包里没有规则文本，没拿到云端提示词前不允许开始任务
    val promptGate: CloudPromptGateViewModel = hiltViewModel()
    val updateVm: UpdateViewModel = hiltViewModel()
    val updateState by updateVm.state.collectAsStateWithLifecycle()
    // 有任务正在跑时，更新弹窗要推迟（2026-11-04 用户要求：不要打断正在使用）
    val anyRunActive by updateVm.anyRunActive.collectAsStateWithLifecycle()
    // 账号/同步状态：「我的」「账号」页先用现有 SettingsViewModel 的数据（Stage 2 再拆专用 VM）
    val settingsVm: com.mobileagent.ui.settings.SettingsViewModel = hiltViewModel()
    // 个人资料（头像/背景名片）：云端同步 + 本地缓存
    val profileVm: com.mobileagent.ui.my.ProfileViewModel = hiltViewModel()
    // 记忆自动整理：App 打开时每天最多跑一次（后台，不弹窗、不阻塞）
    val memoryMaintenanceVm: com.mobileagent.ui.settings.MemoryMaintenanceViewModel = hiltViewModel()
    LaunchedEffect(Unit) { memoryMaintenanceVm.onAppOpen() }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    // 2026-11-08 晚真机 bug：聊天页左上角返回箭头**快速连点两下**会把根页面也 pop 掉，
    // 出现空白页且底部「对话」tab 点不动（导航栈被破坏）。这里做两件事：
    // 1) 600ms 内重复返回只算一次；2) 只允许从 CHAT 回退到会话列表，栈异常时重建根页面。
    var lastBackAt by remember { mutableStateOf(0L) }
    fun backToConversations() {
        val now = System.currentTimeMillis()
        if (now - lastBackAt < 600L) return
        lastBackAt = now
        if (navController.currentDestination?.route != Routes.CHAT) return
        if (!navController.popBackStack(Routes.CONVERSATIONS, inclusive = false)) {
            // 栈已经被破坏（例如根页面被 pop）：重建根页面，保证 tab/返回永远可用。
            navController.navigate(Routes.CONVERSATIONS) {
                popUpTo(navController.graph.id) { inclusive = true }
                launchSingleTop = true
            }
        }
    }


    // 宽屏/横屏适配（2026-11-03 用户反馈：有用户想横屏 + 电脑大屏用）：
    // - ≥600dp：底栏换成左侧竖向导航栏（NavigationRail），内容限宽居中；
    // - ≥960dp：聊天页变成「会话列表 + 对话」双栏（接近桌面 Agent）；
    // - 内容列限宽：聊天 1400dp、一级页 960dp、设置类 760dp，避免平板上被拉得稀烂。
    val configuration = LocalConfiguration.current
    val isWide = configuration.screenWidthDp >= 600
    val isExtraWide = configuration.screenWidthDp >= 960
    val wideContentMaxWidth = when (currentRoute) {
        Routes.CHAT -> 1400.dp
        Routes.CONVERSATIONS, Routes.TASKS, Routes.MY -> 960.dp
        else -> 760.dp
    }

    // 底部 tab 切换：各自保留状态（saveState/restoreState），不重复入栈
    fun navigateTab(route: String) {
        if (currentRoute == route) return
        if (route == Routes.CONVERSATIONS) {
            // 「对话」= 回根：清掉压在会话列表上面的聊天/我的/设置等二级页。
            // 不能走下面那套 saveState/restoreState —— 否则会把之前 save 的
            // "会话列表 + 二级页" 栈整体恢复回来，表现就是点「对话」没反应
            // （真机 bug：聊天→设置→我的→点对话仍在「我的」）。
            // 2026-11-08 晚：若根页面已被连点返回键 pop 掉（栈损坏），这里必须重建，
            // 否则点「对话」永远没反应（真机反馈：页面卡死、切不回对话）。
            if (!navController.popBackStack(Routes.CONVERSATIONS, inclusive = false)) {
                navController.navigate(Routes.CONVERSATIONS) {
                    popUpTo(navController.graph.id) { inclusive = true }
                    launchSingleTop = true
                }
            }
            return
        }
        navController.navigate(route) {
            popUpTo(Routes.CONVERSATIONS) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    // 进入主界面即启动账号心跳（封禁/公告）；重入时先清上一次会话的残留信号。
    LaunchedEffect(Unit) { guard.start() }
    // 回到前台立即补一次心跳：后台封禁不必再等最多 60 秒才弹窗。
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        guard.pollNow()
        // 重进软件/回前台补检查更新（10 分钟节流）；是否弹仍由 UpdatePromptPolicy 按"是否在跑任务"决定
        updateVm.checkIfStale()
    }
    // 进主界面检查一次更新（静默失败）；有新版本弹窗，强制更新不可关闭
    LaunchedEffect(Unit) { updateVm.checkOnce() }
    // 心跳发现 token 失效 → 带上"失效的 token"交给分流层比对后处理（旧信号会作废）
    LaunchedEffect(guardState.forceLogoutToken) {
        val invalidated = guardState.forceLogoutToken ?: return@LaunchedEffect
        guard.consumeForceLogout()
        onSessionInvalid(invalidated)
    }
    LaunchedEffect(Unit) {
        PendingChatNavigation.events.collect { _ ->
            // The selected conversation is persisted by MainActivity before this
            // event is emitted; navigation is the missing half of notification taps.
            // 兜底：若 CHAT 不在栈里（例如从「任务」tab 点通知进来），navigate 时
            // popUpTo 会话列表，保证栈底始终是 CONVERSATIONS（返回键语义稳定）。
            if (!navController.popBackStack(Routes.CHAT, inclusive = false)) {
                navController.navigate(Routes.CHAT) {
                    launchSingleTop = true
                    popUpTo(Routes.CONVERSATIONS)
                }
            }
        }
    }
    // 桌面快捷方式「任务看板」：直接打开看板页
    LaunchedEffect(Unit) {
        PendingTasksNavigation.events.collect {
            navController.navigate(Routes.TASKS) { launchSingleTop = true }
        }
    }

    Scaffold(
        bottomBar = {
            // 只在一级页面显示底栏；聊天/设置/技能等二级页全屏（返回由页面自己处理）。
            // 宽屏改用左侧 NavigationRail，底栏隐藏。
            if (!isWide &&
                (currentRoute == Routes.CONVERSATIONS || currentRoute == Routes.TASKS || currentRoute == Routes.MY)
            ) {
                Column {
                    // hairline 顶边：底栏与内容之间的结构线（不用阴影，跟随深浅色）
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                    )
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp,
                    ) {
                        MainTab.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = currentRoute == tab.route,
                                onClick = { navigateTab(tab.route) },
                                icon = { Icon(tab.icon, contentDescription = tab.label) },
                                label = { Text(tab.label) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
    // consumeWindowInsets：外层 Scaffold 已经为底栏/状态栏让出空间，内层各页的
    // Scaffold/TopAppBar/statusBarsPadding 若再各加一次就会顶部多出 ~40dp 空白、
    // 底部列表再多空一条系统栏高度（真机截图反馈"上下各空一大块"就是这个）。
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .consumeWindowInsets(innerPadding),
    ) {
        // 宽屏给左侧导航栏让出 80dp；内容再按当前页面类型限宽并居中。
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = if (isWide) 80.dp else 0.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
        // 落地页 = 会话列表：从这里挑一个继续 / 新建一个开始（用户定的流程：
        // 登录 → 不是第一次 → 直接到这里 → 建好会话进聊天）
        NavHost(
            navController = navController,
            startDestination = Routes.CONVERSATIONS,
            modifier = Modifier
                .fillMaxHeight()
                .then(
                    if (isWide) {
                        Modifier.widthIn(max = wideContentMaxWidth).fillMaxWidth()
                    } else {
                        Modifier.fillMaxSize()
                    },
                ),
            // 页面切换：280ms Emphasized fade + 轻微纵向/横向位移（不拖沓、无长编排）
            enterTransition = {
                fadeIn(
                    animationSpec = tween(KaiMotion.PAGE_MS, easing = KaiMotion.emphasized),
                ) + slideInHorizontally(
                    animationSpec = tween(KaiMotion.PAGE_MS, easing = KaiMotion.emphasized),
                    initialOffsetX = { it / 24 },
                )
            },
            exitTransition = {
                fadeOut(
                    animationSpec = tween(KaiMotion.PAGE_EXIT_MS, easing = KaiMotion.accelerate),
                )
            },
            popEnterTransition = {
                fadeIn(
                    animationSpec = tween(KaiMotion.BASE_MS, easing = KaiMotion.decelerate),
                )
            },
            popExitTransition = {
                fadeOut(
                    animationSpec = tween(KaiMotion.PAGE_EXIT_MS, easing = KaiMotion.accelerate),
                ) + slideOutHorizontally(
                    animationSpec = tween(KaiMotion.PAGE_MS, easing = KaiMotion.emphasized),
                    targetOffsetX = { it / 24 },
                )
            },
        ) {
            composable(Routes.CONVERSATIONS) {
                ConversationListScreen(
                    // 根页面没有"返回"可去（不显示箭头）；将来若被别的页面压栈则自动出现
                    onBack = if (navController.previousBackStackEntry != null) {
                        { navController.popBackStack() }
                    } else {
                        null
                    },
                    onOpenChat = {
                        // launchSingleTop：快速双击会话行不会把 CHAT 重复入栈（返回键会多按一次）
                        navController.navigate(Routes.CHAT) { launchSingleTop = true }
                    },
                    onOpenSettings = { navController.navigate(Routes.MY) },
                    onOpenTasks = { navController.navigate(Routes.TASKS) },
                )
            }
            composable(Routes.TASKS) {
                TaskBoardScreen(
                    onBack = { navController.popBackStack() },
                    // 打开会话：先回到聊天页，再把看板从栈里移除（返回时不会又回到看板）
                    onOpenChat = {
                        navController.navigate(Routes.CHAT) {
                            launchSingleTop = true
                            popUpTo(Routes.TASKS) { inclusive = true }
                        }
                    },
                )
            }
            composable(Routes.CHAT) {
                if (isExtraWide) {
                    // ≥960dp：桌面 Agent 式双栏（会话列表常驻左侧 + 当前对话）。
                    // 列表选择会话只改 activeConversationId，ChatViewModel 会自己跟着切，不需要再导航。
                    Row(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .width(320.dp)
                                .fillMaxHeight(),
                        ) {
                            ConversationListScreen(
                                onBack = null,
                                onOpenChat = { },
                                onOpenSettings = { navController.navigate(Routes.MY) },
                                onOpenTasks = { navController.navigate(Routes.TASKS) },
                            )
                        }
                        VerticalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            CloudPromptGateBanner(promptGate)
                            ChatScreen(
                                onOpenSettings = { navController.navigate(Routes.MY) },
                                onOpenConversations = { backToConversations() },
                                onOpenPermissions = { navController.navigate(Routes.ONBOARDING) },
                                onOpenMembership = { navController.navigate(Routes.membership("chat")) },
                                onOpenGuide = { navController.navigate(Routes.GUIDE) },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                            )
                        }
                    }
                } else {
                    Column(modifier = Modifier.fillMaxSize()) {
                        // 云端内容未就绪：聊天页顶部的轻提示（不再全屏遮挡其他页面）。
                        CloudPromptGateBanner(promptGate)
                        ChatScreen(
                            // 聊天页右上角「设置」= 打开「我的」（用户明确要求）
                            onOpenSettings = { navController.navigate(Routes.MY) },
                            // 会话列表现在是落地页（聊天由它推开），"会话"按钮 = 回退到它
                            onOpenConversations = { backToConversations() },
                            onOpenPermissions = { navController.navigate(Routes.ONBOARDING) },
                            // 执行深度里点未解锁的专家/自动档 → 会员页
                            onOpenMembership = { navController.navigate(Routes.membership("chat")) },
                            // 使用说明（功能介绍文档，2026-11-03）
                            onOpenGuide = { navController.navigate(Routes.GUIDE) },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                    }
                }
            }
            composable(Routes.GUIDE) {
                com.mobileagent.ui.help.UsageGuideScreen(
                    onBack = { navController.popBackStack() },
                    onTryExample = { text ->
                        // 示例任务填进输入框（取走即清、不自动发送）
                        com.mobileagent.agent.CapabilityHandoff.offer(text)
                        navController.navigate(Routes.CHAT) { launchSingleTop = true }
                    },
                )
            }
            composable(Routes.ONBOARDING) {
                OnboardingScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.SKILLS) {
                SkillsScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.PLUGINS) {
                PluginsScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.MCP) {
                McpScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.PERSONALIZATION) {
                PersonalizationScreen(onBack = { navController.popBackStack() })
            }
            // ---------- 「我的」：账号卡 + 用量 + 分组入口（替代把设置当"功能仓库"） ----------
            composable(Routes.MY) {
                val email by settingsVm.accountEmail.collectAsStateWithLifecycle()
                val profileState by profileVm.state.collectAsStateWithLifecycle()
                // 修复：以前这里没传供应商/默认模型 → 配好了也永远显示「未配置」
                val providerStatus by settingsVm.providerStatus.collectAsStateWithLifecycle()
                // 2026-10-30 修复：记忆开关状态没传给 MyScreenState → 永远显示"已关闭"
                val memoryEnabled by settingsVm.memoryEnabled.collectAsStateWithLifecycle()
                // 2026-11-12 修复（用户反馈）：审批模式与外观也没传 → "我的"页永远显示默认的
                // 「自动审核」，进去却是「完全同意」，看起来像设置没生效。
                val settingsFormForMy by settingsVm.form.collectAsStateWithLifecycle()
                LaunchedEffect(Unit) { profileVm.load() }
                // 会员状态（顶部会员卡片）：与会员页共用同一个核心层 Singleton，兑换后自动同步
                val membershipVm: com.mobileagent.ui.membership.MembershipViewModel = hiltViewModel()
                val membershipState by membershipVm.state.collectAsStateWithLifecycle()
                LaunchedEffect(Unit) { membershipVm.refreshIfUnknown() }
                // 下拉刷新：同步云端 + 重新拉会员/资料（失败不阻塞，转圈最多 0.8s）
                var myRefreshing by remember { mutableStateOf(false) }
                val myRefreshScope = rememberCoroutineScope()
                com.mobileagent.ui.my.MyScreen(
                    state = com.mobileagent.ui.my.MyScreenState(
                        email = email,
                        avatar = profileState.avatar,
                        backgroundImage = profileState.background,
                        displayName = profileState.displayName,
                        bio = profileState.bio,
                        versionName = com.mobileagent.BuildConfig.VERSION_NAME,
                        modelProvider = providerStatus.first.ifBlank { "未配置" },
                        defaultModel = providerStatus.second.ifBlank { "未配置" },
                        memory = when (memoryEnabled) {
                            null -> "读取中…"
                            true -> "已开启"
                            else -> "已关闭"
                        },
                        approval = settingsFormForMy.approvalMode.label,
                        appearance = com.mobileagent.ui.settings.appearanceLabel(
                            settingsFormForMy.themeMode,
                            settingsFormForMy.amoled,
                        ),
                        membership = membershipState.info,
                    ),
                    onOpenMembership = { navController.navigate(Routes.membership("my")) },
                    onOpen = { dest ->
                        when (dest) {
                            com.mobileagent.ui.my.MyDestination.Account ->
                                navController.navigate(Routes.ACCOUNT)

                            // 案件工作台入口已移除（0.1.64）：Agent 仍会把证据写到
                            // /sdcard/KAI/cases，但产品上不再提供 App 内页面。枚举值留待
                            // MyScreen 侧一并清理（本文件不在其写权限内）。
                            com.mobileagent.ui.my.MyDestination.ModelProviders ->
                                navController.navigate(Routes.MODEL_SETTINGS)

                            com.mobileagent.ui.my.MyDestination.Appearance ->
                                navController.navigate(Routes.APPEARANCE)

                            com.mobileagent.ui.my.MyDestination.Permissions ->
                                navController.navigate(Routes.PERMISSIONS_PAGE)

                            com.mobileagent.ui.my.MyDestination.Skills ->
                                navController.navigate(Routes.SKILLS)

                            com.mobileagent.ui.my.MyDestination.Plugins ->
                navController.navigate(Routes.PLUGINS)
            com.mobileagent.ui.my.MyDestination.Mcp ->
                                navController.navigate(Routes.MCP)

                            com.mobileagent.ui.my.MyDestination.Personalization ->
                                navController.navigate(Routes.PERSONALIZATION)

                            com.mobileagent.ui.my.MyDestination.Memory ->
                                navController.navigate(Routes.MEMORY)

                            com.mobileagent.ui.my.MyDestination.Guide ->
                                navController.navigate(Routes.GUIDE)

                            com.mobileagent.ui.my.MyDestination.ToolEnvironment ->
                                navController.navigate(Routes.TOOL_ENV)

                            // 数据恢复统一走云同步（2026-11-12 用户拍板：本地备份功能已移除）
                            com.mobileagent.ui.my.MyDestination.CloudSync,
                            com.mobileagent.ui.my.MyDestination.Backup ->
                                navController.navigate(Routes.DATA_SYNC)

                            com.mobileagent.ui.my.MyDestination.Schedules,
                            com.mobileagent.ui.my.MyDestination.Triggers ->
                                navController.navigate(Routes.TASKS) { launchSingleTop = true }

                            com.mobileagent.ui.my.MyDestination.Notifications ->
                                navController.navigate(Routes.NOTIFICATION)

                            com.mobileagent.ui.my.MyDestination.Background ->
                                navController.navigate(Routes.BACKGROUND)

                            com.mobileagent.ui.my.MyDestination.Subagent ->
                                navController.navigate(Routes.SUBAGENT)

                            com.mobileagent.ui.my.MyDestination.CloudEnvironment ->
                                navController.navigate(Routes.CLOUD_ENV)

                            com.mobileagent.ui.my.MyDestination.Help,
                            com.mobileagent.ui.my.MyDestination.Update,
                            com.mobileagent.ui.my.MyDestination.About ->
                                navController.navigate(Routes.ABOUT_HELP)

                            else -> Unit
                        }
                    },
                    onLogout = onLogout,
                    onClearAllData = { },
                    refreshing = myRefreshing,
                    onRefresh = {
                        if (!myRefreshing) {
                            myRefreshing = true
                            myRefreshScope.launch {
                                runCatching { settingsVm.syncCloudNow() }
                                runCatching { membershipVm.refresh() }
                                runCatching { profileVm.load() }
                                delay(800)
                                myRefreshing = false
                            }
                        }
                    },
                )
            }
            // ---------- 会员页（状态 + 权益 + 卡网购买 + 兑换码；底栏隐藏） ----------
            composable(
                route = "${Routes.MEMBERSHIP}?source={source}",
                arguments = listOf(
                    navArgument("source") {
                        defaultValue = "my"
                        type = NavType.StringType
                    },
                ),
            ) { entry ->
                com.mobileagent.ui.membership.MembershipScreen(
                    onBack = { navController.popBackStack() },
                    source = entry.arguments?.getString("source") ?: "my",
                )
            }
            // ---------- 「账号」独立页（Stage 2 子页落地前，非账号项先回旧设置页） ----------
            composable(Routes.TOOL_ENV) {
                com.mobileagent.ui.tools.ToolEnvScreen(onBack = { navController.popBackStack() })
            }
            composable(Routes.ACCOUNT) {
                val email by settingsVm.accountEmail.collectAsStateWithLifecycle()
                val profileState by profileVm.state.collectAsStateWithLifecycle()
                // 2026-10-31 审计：账号页"退出所有设备"失败原本静默（VM 只 emit message，无人收）。
                // 账号页用 Toast 兜住这些消息（成功/失败都可见），不改页面结构。
                val accountContext = androidx.compose.ui.platform.LocalContext.current
                LaunchedEffect(Unit) {
                    settingsVm.message.collect { msg ->
                        if (msg.isNotBlank()) {
                            android.widget.Toast.makeText(accountContext, msg, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                LaunchedEffect(Unit) { profileVm.load() }
                val avatarPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickVisualMedia(),
                ) { uri -> uri?.let(profileVm::uploadAvatar) }
                val backgroundPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickVisualMedia(),
                ) { uri -> uri?.let(profileVm::uploadBackground) }
                // 云同步真实状态：进入账号页时强制重读本机设置，避免显示旧快照。
                val accountForm by settingsVm.form.collectAsStateWithLifecycle()
                LaunchedEffect(Unit) { settingsVm.refreshCloudSyncState() }
                val enabledCloudCategories = listOf(
                    accountForm.cloudSyncSkills,
                    accountForm.cloudSyncMcp,
                    accountForm.cloudSyncMemory,
                    accountForm.cloudSyncConversations,
                ).count { it }
                val anyCloudSync = enabledCloudCategories > 0
                com.mobileagent.ui.my.AccountScreen(
                    state = com.mobileagent.ui.my.AccountScreenState(
                        email = email,
                        avatar = profileState.avatar,
                        background = profileState.background,
                        displayName = profileState.displayName,
                        bio = profileState.bio,
                        uploadingProfileImage = profileState.uploading,
                        savingProfile = profileState.savingProfile,
                        profileError = profileState.error,
                        syncEnabled = anyCloudSync,
                        syncHint = if (enabledCloudCategories > 0) {
                            "共 $enabledCloudCategories 类数据"
                        } else {
                            null
                        },
                        versionName = com.mobileagent.BuildConfig.VERSION_NAME,
                    ),
                    onBack = { navController.popBackStack() },
                    onChangePassword = { navController.navigate(Routes.CHANGE_PASSWORD) },
                    onSyncNow = { navController.navigate(Routes.DATA_SYNC) },
                    onOpenCloudData = { navController.navigate(Routes.DATA_SYNC) },
                    onOpenBilling = { },
                    onOpenPrivacy = { navController.navigate(Routes.ABOUT_HELP) },
                    onOpenAgreements = { navController.navigate(Routes.LEGAL_USER) },
                    onOpenPrivacyPolicy = { navController.navigate(Routes.LEGAL_PRIVACY) },
                    onPickAvatar = {
                        avatarPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    onPickBackground = {
                        backgroundPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    onSaveProfile = { name, bio -> profileVm.saveProfile(name, bio) },
                    onLogout = {
                        profileVm.clearCache()
                        onLogout()
                    },
                    onLogoutAll = {
                        profileVm.clearCache()
                        settingsVm.logoutAllDevices(
                            onDone = onLogout,
                            onError = { msg ->
                                android.widget.Toast.makeText(accountContext, msg, android.widget.Toast.LENGTH_SHORT).show()
                            },
                        )
                    },
                    onDeleteAccount = { },
                )
            }
            // ---------- 「我的」二级设置页（拆开旧版设置长页） ----------
            composable(Routes.MODEL_SETTINGS) {
                com.mobileagent.ui.settings.ModelProviderListScreen(
                    onBack = { navController.popBackStack() },
                    onOpenProvider = { id ->
                        navController.navigate(Routes.modelProvider(id))
                    },
                )
            }
            // 配置页 A 第二步：供应商详情（点「保存」才切换为当前生效）
            composable("${Routes.MODEL_PROVIDER}/{providerId}") { entry ->
                val providerId = entry.arguments?.getString("providerId").orEmpty()
                    .ifBlank { "deepseek" }
                com.mobileagent.ui.settings.ModelProviderScreen(
                    providerId = providerId,
                    onBack = { navController.popBackStack() },
                    onDeleted = { navController.popBackStack() },
                )
            }
            composable(Routes.APPEARANCE) {
                com.mobileagent.ui.settings.AppearanceScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(Routes.DATA_SYNC) {
                com.mobileagent.ui.settings.DataSyncScreen(
                    onBack = { navController.popBackStack() },
                    // 云同步是会员专属：非会员点「去开通」直接进会员页
                    onOpenMembership = { navController.navigate(Routes.membership("cloud_sync")) },
                )
            }
            composable(Routes.ABOUT_HELP) {
                com.mobileagent.ui.settings.AboutHelpScreen(
                    onBack = { navController.popBackStack() },
                    onOpenUserAgreement = { navController.navigate(Routes.LEGAL_USER) },
                    onOpenPrivacyPolicy = { navController.navigate(Routes.LEGAL_PRIVACY) },
                )
            }
            composable(Routes.PERMISSIONS_PAGE) {
                com.mobileagent.ui.settings.PermissionSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenPermissionGuide = { navController.navigate(Routes.ONBOARDING) },
                )
            }
            composable(Routes.MEMORY) {
                com.mobileagent.ui.settings.MemorySettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenAll = {
                        navController.navigate(Routes.MEMORY_ALL) { launchSingleTop = true }
                    },
                )
            }
            composable(Routes.MEMORY_ALL) {
                com.mobileagent.ui.settings.MemoryAllScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(Routes.NOTIFICATION) {
                com.mobileagent.ui.settings.NotificationSettingsScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(Routes.BACKGROUND) {
                com.mobileagent.ui.settings.BackgroundSettingsScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(Routes.SUBAGENT) {
                com.mobileagent.ui.settings.SubagentSettingsScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(Routes.CLOUD_ENV) {
                com.mobileagent.ui.settings.CloudEnvironmentSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenMembership = { navController.navigate(Routes.membership("cloud_env")) },
                )
            }
            composable(Routes.CHANGE_PASSWORD) {
                com.mobileagent.ui.settings.ChangePasswordScreen(
                    onBack = { navController.popBackStack() },
                    onPasswordChanged = { onLogout() },
                )
            }
            composable(Routes.LEGAL_USER) {
                com.mobileagent.ui.settings.LegalScreen(
                    kind = "user",
                    onBack = { navController.popBackStack() },
                )
            }
            composable(Routes.LEGAL_PRIVACY) {
                com.mobileagent.ui.settings.LegalScreen(
                    kind = "privacy",
                    onBack = { navController.popBackStack() },
                )
            }
        }
        }

        // 宽屏左侧导航栏：替代底栏，只占纵向 0；右侧 hairline 分隔内容。
        if (isWide) {
            WideNavigationRail(
                currentRoute = currentRoute,
                onNavigate = ::navigateTab,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxHeight()
                    .width(80.dp),
            )
        }

        // 任务完成横幅：应用级宿主，任何页面都能看到（点它直达对应会话）
        banner?.let { done ->
            LaunchedEffect(done.conversationId) {
                delay(8000)
                noticeViewModel.dismiss()
            }
            RunCompletionBanner(
                done = done,
                onOpen = {
                    noticeViewModel.open(done)
                    if (!navController.popBackStack(Routes.CHAT, inclusive = false)) {
                        navController.navigate(Routes.CHAT) { launchSingleTop = true }
                    }
                },
                onDismiss = { noticeViewModel.dismiss() },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding(),
            )
        }

        CloudSyncIndicator(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 56.dp),
        )
    }
    }

    // 云端提示词未就绪：不再全屏遮挡（2026-11-15 审计 P0-2.3），只在聊天页顶部给轻提示。

    // ---------- 账号守护弹窗 ----------

    // 被封禁：全屏模态，只剩「退出登录」（后台封禁 → 最迟 60 秒内出现）
    if (guardState.banned) {
        AlertDialog(
            onDismissRequest = { /* 不可关闭：只能退出登录 */ },
            title = { Text("账户已被封禁") },
            text = {
                Text("你的账户已被封禁，已禁止使用。\n\n如认为有误，请联系管理员申诉。")
            },
            confirmButton = {
                TextButton(onClick = {
                    // 清登录态 + 回登录页（账号已被封禁，token 也被服务端全面拒绝）
                    onForceLogout()
                }) { Text("退出登录") }
            },
        )
    }

    // 公告：没看过的最新一条，弹一次；点"知道了"记已读
    guardState.announcement?.let { ann ->
        AlertDialog(
            onDismissRequest = { /* 必须点知道了 */ },
            title = {
                // R12：标题不堆 emoji（重要公告用红色标题表达，不靠 📢 图标）。
                val cleanTitle = ann.title.removePrefix("📢").trim().ifBlank { "公告" }
                Text(
                    cleanTitle,
                    color = if (ann.level == "important") {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
            },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(ann.body, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                TextButton(onClick = { guard.dismissAnnouncement() }) { Text("知道了") }
            },
        )
    }

    // ---------- 应用内更新弹窗 ----------
    // 2026-11-04 用户拍板：所有页面都能提示更新，但**正在聊天/跑任务时绝不弹**（避免打断），
    // 等空闲、重进软件或到设置页再弹。非强制可稍后（同版本本次进程不再自动弹）；强制关不掉。
    val pendingUpdate = updateState.update
    if (pendingUpdate != null && UpdatePromptPolicy.shouldShow(
            hasUpdate = true,
            runningCount = if (anyRunActive) 1 else 0,
        )
    ) {
        val info = pendingUpdate
        AlertDialog(
            onDismissRequest = { updateVm.dismiss() },
            title = {
                Text(
                    if (info.force) "需要更新后才能继续使用"
                    else "发现新版本 " + ReleaseUpdateRules.displayName(info.versionName, info.versionCode),
                )
            },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "当前版本 " + com.mobileagent.BuildConfig.VERSION_NAME +
                            " → 新版本 " + ReleaseUpdateRules.displayName(info.versionName, info.versionCode),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    if (info.notes.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(info.notes, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (updateState.downloading) {
                        Spacer(Modifier.height(12.dp))
                        if (updateState.progress > 0) {
                            LinearProgressIndicator(
                                progress = { updateState.progress / 100f },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(4.dp))
                            Text("正在下载 ${updateState.progress}%", style = MaterialTheme.typography.labelSmall)
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Spacer(Modifier.height(4.dp))
                            Text("正在下载…", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    updateState.message?.let { msg ->
                        Spacer(Modifier.height(10.dp))
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(onClick = { updateVm.startUpdate() }, enabled = !updateState.downloading) {
                    Text(if (updateState.downloading) "下载中…" else "立即更新")
                }
            },
            dismissButton = {
                // 2026-11-08 发布前验收 P0：强更必须永远有逃生口，否则服务端配错
                // （force=true 但安装包 404/网络失败）会把所有用户锁死在弹窗里。
                val ctx = androidx.compose.ui.platform.LocalContext.current
                Row {
                    if (info.force) {
                        TextButton(
                            onClick = { (ctx as? android.app.Activity)?.finish() },
                        ) { Text("退出应用") }
                        Spacer(Modifier.width(4.dp))
                        if (updateState.forceSkipAllowed) {
                            TextButton(onClick = { updateVm.dismiss() }) { Text("本次先用") }
                        }
                    } else {
                        TextButton(onClick = { updateVm.dismiss() }) { Text("稍后") }
                    }
                }
            },
        )
    }
}

/**
 * 宽屏左侧竖向导航栏（≥600dp）：横屏/平板/桌面窗口时替代底栏，内容不再被底栏压高。
 * 与底栏共用同一套图标和文案；聊天页（二级页）高亮「对话」。
 */
@Composable
private fun WideNavigationRail(
    currentRoute: String?,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MainTab.entries.forEach { tab ->
                    val selected = currentRoute == tab.route ||
                        (tab.route == Routes.CONVERSATIONS && currentRoute == Routes.CHAT)
                    NavigationRailItem(
                        selected = selected,
                        onClick = { onNavigate(tab.route) },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = {
                            Text(tab.label, style = MaterialTheme.typography.labelSmall)
                        },
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
            VerticalDivider(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight(),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )
        }
    }
}

/**
 * 完成横幅（对齐 Codex 的"失焦完成任务 → 弹通知"）：
 * 文案明确指向是哪个对话完成的，点整条即前往查看。
 */
@Composable
private fun RunCompletionBanner(
    done: RunCompletion,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = RoundedCornerShape(12.dp),
        shadowElevation = 6.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .clickable(onClick = onOpen),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        ) {
            Icon(
                Icons.Default.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.inversePrimary,
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "对话「" + done.title.trim().ifBlank { "会话" } + "」的任务已完成",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                )
                Text(
                    "点击前往查看",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.inverseOnSurface.copy(alpha = 0.75f),
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = "关闭提醒", modifier = Modifier.size(16.dp))
            }
        }
    }
}
