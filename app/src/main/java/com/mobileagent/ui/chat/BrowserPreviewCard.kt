package com.mobileagent.ui.chat

import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mobileagent.browser.BrowserSession
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space
import kotlinx.coroutines.launch

// ─────────────────────────────────────────────────────────────────────────────
// 预览卡共用骨架（网页内联预览卡 / 后台虚拟屏卡）
//
// 2026-10-30 用户反馈"聊天里两张预览卡不好看、像临时拼的"：两张卡各写各的
// 标题行、按钮和圆角。这里把外形、Header、图标动作、状态徽标收成一套，
// 两张卡只留"内容面板"不同（网页 = WebView，虚拟屏 = 深色手机画框）。
// 两个文件同属 com.mobileagent.ui.chat 包，所以共用件放在本文件即可，不新增文件。
// ─────────────────────────────────────────────────────────────────────────────

/** 预览卡外形：16dp 圆角 + 1dp 浅描边（与 ui/components 的 KaiCard 同一套语言，不叠阴影）。 */
private val PreviewCardShape = RoundedCornerShape(Radius.l)

/** 卡内内容面板：12dp 圆角，两张卡共用（一眼能看出是同一个组件族）。 */
internal val PreviewPanelShape = RoundedCornerShape(Radius.m)

/** Header 左侧小图标底框：32dp 见方，不抢标题。 */
private val PreviewIconTile = 32.dp

/** 副标题与主标题左对齐：Header start 12dp + 图标 32dp + 间距 8dp。 */
private val PreviewHeaderTextStart = Space.m + PreviewIconTile + Space.s

/** 预览卡外层：统一圆角 / 底色 / 描边 / 宽度（卡片由调用方的消息流提供边距）。 */
@Composable
internal fun PreviewCardSurface(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(PreviewCardShape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), PreviewCardShape),
        color = MaterialTheme.colorScheme.surface,
        shape = PreviewCardShape,
    ) {
        Column(content = content)
    }
}

/**
 * 预览卡统一 Header。
 *
 * 结构（两卡完全一致）：
 * - 第一行：左侧小图标（带底色块）+ 主标题（一行截断）+ 右侧图标动作（≥48dp，带 contentDescription）；
 * - 第二行：副标题/状态（一行截断）+ 右侧状态徽标。
 *
 * 为什么副标题单独一行：主标题和副标题挤在右侧两个 48dp 按钮旁边时，
 * 360dp 小屏上标题只剩几十 dp，长 URL/中文提示全被吃掉；拆开后标题拿整行，
 * 副标题拿第二行整行，信息量明显变多，视觉也更像成品卡片。
 */
@Composable
internal fun PreviewCardHeader(
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Color,
    actions: @Composable RowScope.() -> Unit,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    status: @Composable RowScope.() -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = Space.xs)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(start = Space.m, end = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(PreviewIconTile)
                    .clip(RoundedCornerShape(Radius.s))
                    .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(IconSize.s),
                )
            }
            Spacer(Modifier.width(Space.s))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.xs))
            actions()
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = PreviewHeaderTextStart, end = Space.m)
                .padding(top = 2.dp, bottom = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = subtitleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            status()
        }
    }
}

/** Header 右侧图标动作：48dp 可点区域（不是 36~40dp 的小图标），图标 20dp，必带 contentDescription。 */
@Composable
internal fun PreviewIconAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(IconSize.s),
        )
    }
}

/** 状态徽标：小圆角块，只给"需要注意的状态"用（加载中/console 报错/网络报错），不抢标题。 */
@Composable
internal fun PreviewStatusBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(Radius.s),
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier.padding(start = Space.xs),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = Space.xs, vertical = 1.dp),
        )
    }
}

/**
 * 聊天里的**网页内联预览卡**（2026-10-29 用户需求）。
 *
 * 用户原话："渲染网页的话直接就给我跳转了……能不能在聊天下面跟显示图片那种一样的，
 * 不用跳转当前的 KAI 聊天界面，就在当前聊天界面有一块专门显示渲染的效果"。
 *
 * 实现要点：
 * - WebView 归 [BrowserSession] 所有，本卡片只是"宿主容器"：通过 [AndroidView] 把
 *   同一个 WebView 挂进来，所以 AI 的 browser_click/input 在这块卡里**实时可见**；
 * - 点「全屏」时把同一个 WebView 交给 BrowserActivity（reparent，不重新加载）；
 * - 全屏期间卡片不再抢 WebView（[BrowserSession.fullscreenActive] 为 true）；
 * - 关闭 = 结束会话（销毁 WebView、清诊断），下次 browser_open 会重新创建。
 *
 * 2026-10-30 视觉统一：
 * - 与后台虚拟屏卡共用 [PreviewCardHeader] / [PreviewIconAction] / [PreviewStatusBadge]；
 * - 内容区改"中性底 + 1dp 细边框"的凹槽面板（白页不再和卡片白底糊成一片）；
 * - 加载/失败状态放进 Header 副标题行，卡片高度只由 pageAspectRatio 决定，不跳变。
 */
@Composable
fun BrowserPreviewCard(
    modifier: Modifier = Modifier,
    conversationId: Long = 0L,
    onFullscreen: () -> Unit,
    onClose: () -> Unit,
    onShown: () -> Unit = {},
) {
    val state by BrowserSession.uiState.collectAsState()
    if (!state.open) return
    // 2026-10-30：多会话并行时预览卡只属于创建它的会话，避免"别的会话也弹着这张卡"。
    // owner=0 或 conversationId=0 时保持旧行为。
    if (state.ownerConversationId > 0 && conversationId > 0 && state.ownerConversationId != conversationId) return
    // 预览卡首次出现在消息流末尾时，把列表滚到底，让用户立刻看到（否则新插入的 item 在屏幕外）
    LaunchedEffect(Unit) { onShown() }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        // 2026-10-30 用户反馈：竖屏页面在卡片里只露出一小截。按页面真实宽高比撑高卡片
        // （上限 560dp，超过时页面在卡片内可滚动；点「全屏」进入可交互浏览器）。
        // 用**卡片实际可用宽度**（而不是屏幕宽度）计算，横屏/分屏下也准；
        // 加载中 / 加载失败沿用同一高度，卡片高度不跳变。
        val panelWidth = maxWidth - Space.s * 2 - 2.dp // 左右 8dp 凹槽边距 + 1dp 细边框
        val previewHeight = (panelWidth * state.pageAspectRatio.coerceIn(0.6f, 6f))
            .coerceIn(240.dp, 560.dp)

        PreviewCardSurface {
            PreviewCardHeader(
                icon = Icons.Default.Language,
                title = state.title.ifBlank { "网页预览" },
                subtitle = if (state.loadError != null) {
                    "加载失败：" + state.loadError
                } else {
                    state.url.ifBlank { "正在打开…" }
                },
                subtitleColor = if (state.loadError != null) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                accent = MaterialTheme.colorScheme.primary,
                status = {
                    if (state.loading) {
                        CircularProgressIndicator(
                            modifier = Modifier.padding(start = Space.s).size(12.dp),
                            strokeWidth = 1.5.dp,
                        )
                    }
                    if (state.consoleErrorCount > 0) {
                        PreviewStatusBadge(
                            text = "console ${state.consoleErrorCount}",
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    if (state.networkErrorCount > 0) {
                        PreviewStatusBadge(
                            text = "网络 ${state.networkErrorCount}",
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                },
                actions = {
                    PreviewIconAction(
                        icon = Icons.Default.OpenInFull,
                        contentDescription = "全屏查看网页",
                        onClick = onFullscreen,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    PreviewIconAction(
                        icon = Icons.Default.Close,
                        contentDescription = "关闭网页预览",
                        onClick = onClose,
                    )
                },
            )
            // 内容区：中性底 + 细边框的凹槽。页面本身多为白底，白卡片上留一圈描边+边距
            // 才不会"糊成一大块"；同时这圈边距让圆角不会和网页方角打架。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Space.s, end = Space.s, bottom = Space.s),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(previewHeight)
                        .clip(PreviewPanelShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                        .border(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f),
                            PreviewPanelShape,
                        ),
                ) {
                    // 2026-10-30 真机：全屏返回后聊天卡白屏。原因：WebView 被全屏 Activity 摘下再交还，
                    // 原 AndroidView 容器里的 WebView 已 detached，单靠 update() 的重新挂载不够。
                    // 用 key(state.fullscreen) 在"全屏/聊天"切换时重建宿主容器（全屏期间 factory 不抢 WebView），
                    // 返回时用全新容器重新挂载，Chromium 会重新出帧。
                    key(state.fullscreen) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize().padding(1.dp),
                            factory = { ctx ->
                                FrameLayout(ctx).also { container ->
                                    if (!BrowserSession.fullscreenActive) {
                                        BrowserSession.attachToContainer(container)
                                    }
                                }
                            },
                            update = { container ->
                                // 全屏界面活着时别把 WebView 抢回来（否则用户正在全屏看，页面却被抽走）
                                if (!BrowserSession.fullscreenActive) {
                                    BrowserSession.attachToContainer(container)
                                }
                            },
                            onRelease = { container ->
                                if (!BrowserSession.fullscreenActive &&
                                    BrowserSession.hostOrNull()?.parent === container
                                ) {
                                    BrowserSession.detachFromWindow()
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 把关闭动作包一层（suspend 的 BrowserSession.close 在 UI 线程用）。 */
@Composable
fun rememberBrowserCloseAction(): () -> Unit {
    val scope = rememberCoroutineScope()
    return {
        scope.launch { BrowserSession.close() }
    }
}

/** 全屏入口（Activity 跳转；页面 WebView 会 reparent 过去）。 */
@Composable
fun rememberBrowserFullscreenAction(): () -> Unit {
    val context = LocalContext.current
    return { BrowserSession.openFullscreen(context) }
}
