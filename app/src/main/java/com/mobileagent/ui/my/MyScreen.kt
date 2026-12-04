package com.mobileagent.ui.my

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.ColorLens
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.ModelTraining
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiSettingRow
import com.mobileagent.ui.components.KaiStatus
import com.mobileagent.ui.components.KaiStatusPill
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.components.kaiPressable
import com.mobileagent.ui.membership.MembershipFormat
import com.mobileagent.ui.membership.MembershipView
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 「我的」页（2026-11-03 UI 升级 v2）：一张「身份 + 会员」卡 + 4 组入口 + 版本号。
 *
 * 真机问题与改法（用户指出顶部红框区域不好看）：
 * - 以前是「88dp 全幅封面卡（用户背景图 + 深色 scrim + 大邮箱）+ 下面一条独立白色会员条」，
 *   像社交 App 的两张不搭的卡；现在背景图从「我的」页撤掉（只在账号页展示），两块合成
 *   一张 Surface + 1dp hairline 的紧凑卡：
 *   第一行 头像 48 + 昵称/邮箱（15sp semibold，过长省略）+ ›，整行 → 账号页；
 *   1dp hairline；
 *   第二行 会员状态 + 到期/说明（12sp meta）+ ›，整行 → 会员页；
 * - 免费模式不出现任何购买入口，只显示「免费模式已开启 · 全部会员能力可用」；
 *   非会员显示「未开通」+「查看会员权益」文字链，不再有整宽大按钮；
 * - 支持下拉刷新（M3 PullToRefreshBox），刷新状态与动作由接线层传入。
 *
 * 本文件是**纯展示 + 回调**，不依赖 ViewModel/Hilt；数据与导航接线由 AppNav 侧完成。
 * 所有入口都用 [MyDestination] 回调，接线层可以逐个替换成真实子页。
 */
data class MyScreenState(
    val email: String = "",
    /** 本地缓存的头像/背景名片（来自 ProfileViewModel；null = 未设置）。 */
    val avatar: ImageBitmap? = null,
    /** 背景名片：只给「账号」页展示；「我的」页不再用全幅封面（保留字段兼容接线层）。 */
    val backgroundImage: ImageBitmap? = null,
    /** 用户昵称/简介（空 = 未设置，用邮箱兜底显示）。 */
    val displayName: String = "",
    val bio: String = "",
    val loginHint: String = "邮箱登录",
    val syncHint: String? = null,
    val weeklyUsage: String? = null,
    val modelProvider: String = "未配置",
    val defaultModel: String = "未配置",
    val appearance: String = "跟随系统",
    val approval: String = "自动审核",
    val toolEnv: String = "",
    val skills: String = "",
    val mcp: String = "",
    val memory: String = "已关闭",
    val personalization: String = "",
    val schedules: String = "",
    val triggers: String = "",
    val notifications: String = "",
    val background: String = "",
    val cloudSync: String = "",
    val backup: String = "",
    val update: String = "",
    val versionName: String = "",
    /** 会员信息（null = 还没拉到；第二行显示「会员状态读取中…」，不误标「未开通」）。 */
    val membership: MembershipView? = null,
)

/** 「我的」页可跳转的目的地（接线层映射到具体路由/回调）。 */
enum class MyDestination {
    Account,
    Cases,
    ModelProviders,
    Appearance,
    Permissions,
    ToolEnvironment,
    Skills,
    Plugins,
    Mcp,
    Memory,
    Personalization,
    Guide,
    Schedules,
    Triggers,
    Notifications,
    Background,
    Subagent,
    CloudSync,
    CloudEnvironment,
    Backup,
    Help,
    Update,
    About,
    LegacySettings,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyScreen(
    state: MyScreenState,
    onOpen: (MyDestination) -> Unit,
    onLogout: () -> Unit,
    onClearAllData: () -> Unit,
    /** 会员卡第二行进会员页（兑换码入口只在会员页内，首页卡片不重复放）。 */
    onOpenMembership: () -> Unit = {},
    /** 下拉刷新是否进行中（false = 不显示指示器）；由接线层传入。 */
    refreshing: Boolean = false,
    /** 下拉刷新动作（AppNav 侧接线，默认空实现 = 不刷新）。 */
    onRefresh: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            KaiTopBar(title = "我的")
            Spacer(Modifier.height(Space.m))

            // 一张紧凑卡 = 身份（第一行，点 → 账号页）+ 会员状态（第二行，点 → 会员页）
            ProfileSummaryCard(
                email = state.email,
                displayName = state.displayName,
                loginHint = state.loginHint,
                avatar = state.avatar,
                membership = state.membership,
                onOpenAccount = { onOpen(MyDestination.Account) },
                onOpenMembership = onOpenMembership,
            )

            // 2026-11-19 挑刺审计修复：外观此前挂在"AI 与模型"分组下（归组错误）——
            // 外观与 AI 无关，独立为"通用"组放在最前（移动端设置页惯例）。
            KaiSectionHeader(title = "通用")
            MySettingGroup(
                items = listOf(
                    MySettingItem(
                        title = "外观",
                        icon = Icons.Default.ColorLens,
                        destination = MyDestination.Appearance,
                        value = state.appearance,
                    ),
                ),
                onOpen = onOpen,
            )

            KaiSectionHeader(title = "AI 与模型")
            MySettingGroup(
                items = listOf(
                    MySettingItem(
                        title = "模型与渠道",
                        icon = Icons.Default.ModelTraining,
                        destination = MyDestination.ModelProviders,
                        // 「供应商 · 模型」一起显示（修复：以前只传模型、且永远是"未配置"）
                        subtitle = listOf(state.modelProvider, state.defaultModel)
                            .filter { it.isNotBlank() && it != "未配置" }
                            .joinToString(" · ")
                            .ifBlank { "未配置" },
                    ),
                ),
                onOpen = onOpen,
            )

            KaiSectionHeader(title = "KAI 能力")
            MySettingGroup(
                items = listOf(
                    MySettingItem(
                        title = "使用说明",
                        icon = Icons.Default.MenuBook,
                        destination = MyDestination.Guide,
                        subtitle = "KAI 能做什么 · 每个功能怎么用",
                    ),
                    MySettingItem(
                        title = "权限与审批",
                        icon = Icons.Default.Shield,
                        destination = MyDestination.Permissions,
                        value = state.approval,
                    ),
                    MySettingItem(
                        title = "技能",
                        icon = Icons.Default.Psychology,
                        destination = MyDestination.Skills,
                        value = state.skills.takeIf { it.isNotBlank() },
                    ),
                    MySettingItem(
                        title = "插件",
                        icon = Icons.Default.Extension,
                        destination = MyDestination.Plugins,
                        subtitle = "内置常用插件 · 支持导入",
                    ),
                    MySettingItem(
                        title = "MCP 插件",
                        icon = Icons.Default.Extension,
                        destination = MyDestination.Mcp,
                        value = state.mcp.takeIf { it.isNotBlank() },
                    ),
                    MySettingItem(
                        title = "记忆与经验",
                        icon = Icons.Default.Memory,
                        destination = MyDestination.Memory,
                        value = state.memory,
                    ),
                    MySettingItem(
                        title = "子代理",
                        icon = Icons.Default.AccountTree,
                        destination = MyDestination.Subagent,
                        subtitle = "数量上限 · 上下文预算",
                    ),
                    MySettingItem(
                        title = "云端环境",
                        icon = Icons.Default.CloudSync,
                        destination = MyDestination.CloudEnvironment,
                        subtitle = "编译 / 逆向 / 开发工具在服务器上运行",
                    ),
                    MySettingItem(
                        title = "工具与终端环境",
                        icon = Icons.Default.Terminal,
                        destination = MyDestination.ToolEnvironment,
                        subtitle = "执行通道 / Linux 环境 / 工具目录",
                    ),
                    MySettingItem(
                        title = "个性化规则",
                        icon = Icons.Default.Tune,
                        destination = MyDestination.Personalization,
                        value = state.personalization.takeIf { it.isNotBlank() },
                    ),
                ),
                onOpen = onOpen,
            )

            KaiSectionHeader(title = "任务与数据")
            MySettingGroup(
                items = listOf(
                    MySettingItem(
                        title = "任务与自动化",
                        icon = Icons.Default.Schedule,
                        destination = MyDestination.Schedules,
                        subtitle = "定时任务 / 通知触发 / 运行中",
                    ),
                    MySettingItem(
                        title = "通知与提示",
                        icon = Icons.Default.NotificationsActive,
                        destination = MyDestination.Notifications,
                        value = state.notifications.takeIf { it.isNotBlank() },
                    ),
                    MySettingItem(
                        title = "后台保活与浮层",
                        icon = Icons.Default.BatteryFull,
                        destination = MyDestination.Background,
                        value = state.background.takeIf { it.isNotBlank() },
                    ),
                    MySettingItem(
                        title = "数据与同步",
                        icon = Icons.Default.CloudSync,
                        destination = MyDestination.CloudSync,
                        subtitle = "换手机 / 多设备：备份与恢复",
                        value = state.cloudSync.takeIf { it.isNotBlank() },
                    ),
                ),
                onOpen = onOpen,
            )

            KaiSectionHeader(title = "帮助与关于")
            MySettingGroup(
                items = listOf(
                    MySettingItem(
                        title = "关于与帮助",
                        icon = Icons.Default.HelpOutline,
                        destination = MyDestination.About,
                        subtitle = "版本、开源许可与使用说明",
                    ),
                ),
                onOpen = onOpen,
            )

            if (state.versionName.isNotBlank()) {
                Spacer(Modifier.height(Space.xl))
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    KaiCaption(text = "KAI v${state.versionName}")
                }
            }
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

/** 一行设置项：标题 + 图标 +（副标题或右侧当前值）；点击进对应子页。 */
private data class MySettingItem(
    val title: String,
    val icon: ImageVector,
    val destination: MyDestination,
    val subtitle: String? = null,
    val value: String? = null,
)

@Composable
private fun MySettingGroup(
    items: List<MySettingItem>,
    onOpen: (MyDestination) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        items.forEachIndexed { index, item ->
            KaiSettingRow(
                title = item.title,
                subtitle = item.subtitle,
                icon = item.icon,
                value = item.value,
                onClick = { onOpen(item.destination) },
            )
            if (index != items.lastIndex) {
                // 分隔线缩进 48dp：与"16dp 左内边距 + 20dp 图标 + 12dp 间距"的文字起点对齐
                KaiDivider(indent = 48.dp)
            }
        }
    }
}

/**
 * 「身份 + 会员」紧凑卡（16dp 圆角 / 1dp hairline / 页面左右 16dp）。
 *
 * 第一行：头像 48 + 昵称/邮箱（15sp semibold，过长省略）+ ›，整行点击进账号页；
 * 1dp hairline；
 * 第二行：会员状态（免费模式 [KaiTag]「免费模式」/ 会员 [KaiStatusPill] Success / 非会员 Off「未开通」）
 *        + 到期或说明（12sp meta）+ ›，整行点击进会员页。
 *
 * 不再使用封面背景图与整宽大按钮（用户自定义背景只在账号页展示）。
 */
@Composable
private fun ProfileSummaryCard(
    email: String,
    displayName: String,
    loginHint: String,
    avatar: ImageBitmap?,
    membership: MembershipView?,
    onOpenAccount: () -> Unit,
    onOpenMembership: () -> Unit,
) {
    val name = displayName.ifBlank { email }.ifBlank { "未登录" }
    val fallback = name.firstOrNull()?.uppercaseChar()?.toString() ?: "K"
    val identityMeta = when {
        // 有昵称时邮箱做副行；没有昵称时邮箱就是主标题（过长在主标题上省略）
        displayName.isNotBlank() && email.isNotBlank() -> email
        displayName.isBlank() && email.isBlank() && loginHint.isNotBlank() -> loginHint
        else -> ""
    }

    Surface(
        shape = RoundedCornerShape(Radius.l),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, KaiColors.hairline()),
        modifier = Modifier
            .padding(horizontal = Space.l)
            .fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // 第一行：身份（点整行 → 账号页）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 72.dp)
                    .kaiPressable(onClickLabel = "打开账号页", onClick = onOpenAccount)
                    .padding(horizontal = Space.l, vertical = Space.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProfileAvatar(
                    avatar = avatar,
                    fallbackText = fallback,
                    size = 48.dp,
                    borderWidth = 2.dp,
                )
                Spacer(Modifier.width(Space.m))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (identityMeta.isNotBlank()) {
                        Text(
                            text = identityMeta,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(Space.xs))
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    modifier = Modifier.size(IconSize.s),
                )
            }

            // 两行之间 1dp hairline（KaiDivider 左缩进 16dp，与第二行 pill 起点对齐）
            KaiDivider()

            // 第二行：会员状态（点整行 → 会员页）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .kaiPressable(onClickLabel = "打开会员页", onClick = onOpenMembership)
                    .padding(horizontal = Space.l, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MembershipStatusLine(
                    membership = membership,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(Space.xs))
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    modifier = Modifier.size(IconSize.s),
                )
            }
        }
    }
}

/**
 * 会员状态摘要：状态 pill / tag + 一行 12sp 说明（不铺满、不放大按钮）。
 *
 * 免费模式用 [KaiTag]（不用运行态琥珀，避免被读成"正在运行"）；
 * 还没拉到会员信息时不贴标签，避免把会员短暂误标成「未开通」。
 */
@Composable
private fun MembershipStatusLine(
    membership: MembershipView?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            membership == null -> {
                Text(
                    text = "会员状态读取中…",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            membership.freeMode -> {
                KaiTag(text = "免费模式")
                Spacer(Modifier.width(Space.s))
                Text(
                    text = "免费模式已开启 · 全部会员能力可用",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            membership.isMember -> {
                KaiStatusPill(status = KaiStatus.Success, text = "会员")
                Spacer(Modifier.width(Space.s))
                Text(
                    text = if (membership.planExpires.isNotBlank()) {
                        MembershipFormat.expiryLine(membership.planExpires)
                    } else {
                        "会员权益生效中"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            else -> {
                KaiStatusPill(status = KaiStatus.Off, text = "未开通")
                Spacer(Modifier.width(Space.s))
                // 文字链（不是按钮）：整行本来就进会员页，这里只做视觉引导
                Text(
                    text = "查看会员权益",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
        }
    }
}

// 保留给未来的底部危险区（当前「我的」页没有危险操作，退出登录在账号页）：
// onLogout / onClearAllData 两个回调由接线层传入，本页暂不使用。
