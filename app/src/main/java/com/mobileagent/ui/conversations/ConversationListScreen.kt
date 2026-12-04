package com.mobileagent.ui.conversations

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.data.db.ConversationEntity
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiEmptyState
import com.mobileagent.ui.components.KaiIconTile
import com.mobileagent.ui.components.KaiRunningDot
import com.mobileagent.ui.components.kaiPressable
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.KaiMotion
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * 会话列表（登录后的落地页）：挑一个继续 / 顶栏新建。
 *
 * 2026-11-03 UI 升级（去 AI 味）：
 * - 顶栏收成「大标题 + 副标题 + 搜索 + ＋ + ⋮」，任务看板/设置/清空全部进 ⋮；
 * - 搜索点开后标题行就地变搜索框（surfaceVariant + 12dp 圆角）；
 * - 列表按今天/昨天/更早分组，行高固定 76dp，不再用 Card 包每行（整行 + 底部 hairline）；
 * - 运行中只用一个琥珀呼吸点，不再塞转圈/工作区路径等 4 个元素；
 * - 短列表提示收敛成一行说明 + 3 个可点示例 chip，不再来第二张"大卡"。
 *
 * [onBack] 为 null 表示本页是栈底（启动落地页）——不显示返回箭头；
 * [onOpenChat] 在"选中会话 / 新建会话"后被调用（去聊天页）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationListScreen(
    onBack: (() -> Unit)?,
    onOpenChat: () -> Unit,
    /** 设置入口：落地页必须能直达设置（新手不用先建对话再找齿轮）。 */
    onOpenSettings: () -> Unit,
    /** 任务看板入口：所有正在运行的会话进度一屏可见（收进 ⋮）。 */
    onOpenTasks: () -> Unit,
    viewModel: ConversationListViewModel = hiltViewModel(),
    cloudRestoreViewModel: CloudRestoreViewModel = hiltViewModel(),
) {
    val list by viewModel.list.collectAsStateWithLifecycle()
    val activeId by viewModel.activeId.collectAsStateWithLifecycle()
    val running by viewModel.running.collectAsStateWithLifecycle()
    val doneUnseen by viewModel.doneUnseen.collectAsStateWithLifecycle()
    val previews by viewModel.previews.collectAsStateWithLifecycle()
    val pinned by viewModel.pinned.collectAsStateWithLifecycle()
    val searchHits by viewModel.searchHits.collectAsStateWithLifecycle()
    // 下拉刷新 = 手动云端同步：转圈状态 + 失败时的一行提示
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val refreshMessage by viewModel.refreshMessage.collectAsStateWithLifecycle()
    // 重装/换机后的一次性"恢复云端数据"提示（只问一次；不替用户偷偷打开上传）
    val showRestore by cloudRestoreViewModel.show.collectAsStateWithLifecycle()
    val restoreBusy by cloudRestoreViewModel.busy.collectAsStateWithLifecycle()
    var searchOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    // 全文搜索接线（审计 P1-5）：VM 里早就有 searchMessageSnippets，但界面从没调用，
    // 于是只能搜标题/最后一条消息。这里 debounce 200ms 后触发 DB 搜索。
    LaunchedEffect(query) {
        if (query.isBlank()) {
            viewModel.search("")
        } else {
            delay(200)
            viewModel.search(query)
        }
    }
    // 搜索同时匹配：标题 / 最后一条消息预览 / 任意历史消息（searchHits，纯逻辑见 ConversationSearch.kt）
    val shownList = filterConversations(list, previews, searchHits, query)
    val groups = groupConversations(shownList, pinned)
    var renaming by remember { mutableStateOf<ConversationEntity?>(null) }
    var deleting by remember { mutableStateOf<ConversationEntity?>(null) }
    var creating by remember { mutableStateOf(false) }
    var editingWorkspace by remember { mutableStateOf<ConversationEntity?>(null) }
    var clearingAll by remember { mutableStateOf(false) }
    // 列表入场只播一次（alpha 0→1 + 8dp 上移 + 35ms 错峰），之后滚动/刷新不再重播
    var entranceDone by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(450)
        entranceDone = true
    }
    val runningCount = list.count { it.id in running }
    val subtitle = when {
        list.isEmpty() -> "还没有对话"
        runningCount > 0 -> "${list.size} 个对话 · $runningCount 个运行中"
        else -> "${list.size} 个对话"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        ConversationTopBar(
            onBack = onBack,
            subtitle = subtitle,
            searching = searchOpen,
            query = query,
            onQueryChange = { query = it },
            onOpenSearch = { searchOpen = true },
            onCloseSearch = {
                searchOpen = false
                query = ""
            },
            onCreate = { creating = true },
            onOpenTasks = onOpenTasks,
            onOpenSettings = onOpenSettings,
            onClearAll = { clearingAll = true },
            canClearAll = list.isNotEmpty(),
        )

        // 刷新失败：一行黄色提示 + 「知道了」清除（成功不打扰）
        refreshMessage?.let { message ->
            KaiBanner(
                level = KaiBannerLevel.Warn,
                text = message,
                modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
                action = {
                    TextButton(onClick = viewModel::clearRefreshMessage) {
                        Text("知道了", style = MaterialTheme.typography.labelMedium)
                    }
                },
            )
        }

        // 下拉刷新 = 手动云端同步。空态也放进可滚动容器：没有本地会话时同样能下拉从云端拉取
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = viewModel::refreshFromCloud,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (shownList.isEmpty()) {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    item(key = "empty") {
                        Box(
                            modifier = Modifier.fillParentMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (query.isNotBlank()) {
                                KaiEmptyState(
                                    icon = Icons.Default.Search,
                                    title = "没有匹配的会话",
                                    description = "标题和聊天记录里都没有「${query.trim()}」",
                                    action = {
                                        KaiButton(
                                            text = "清空搜索",
                                            onClick = { query = "" },
                                            style = KaiButtonStyle.Text,
                                        )
                                    },
                                )
                            } else {
                                KaiEmptyState(
                                    icon = Icons.Default.ChatBubbleOutline,
                                    title = "还没有会话",
                                    description = "新建一个对话，说清你要做什么，KAI 就会开始执行。",
                                    action = {
                                        KaiButton(text = "新建对话", onClick = { creating = true })
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = Space.l,
                        end = Space.l,
                        top = Space.xs,
                        bottom = Space.xxl,
                    ),
                ) {
                    var rowOffset = 0
                    groups.forEachIndexed { groupIndex, group ->
                        val groupStart = rowOffset
                        rowOffset += group.items.size
                        item(key = "group_${group.key}") {
                            ConversationGroupHeader(
                                label = group.label,
                                count = group.items.size,
                                first = groupIndex == 0,
                            )
                        }
                        itemsIndexed(
                            items = group.items,
                            key = { _, conv -> "conv_${conv.id}" },
                        ) { index, conv ->
                            Box(modifier = Modifier.animateItem()) {
                                ConversationRow(
                                    conv = conv,
                                    active = conv.id == activeId,
                                    running = conv.id in running,
                                    doneUnseen = conv.id in doneUnseen,
                                    // 历史消息命中片段只在搜索进行中展示（关闭搜索后不会残留"命中："）
                                    preview = conversationRowPreview(conv.id, previews, searchHits, query),
                                    pinned = conv.id in pinned,
                                    showDivider = index != group.items.lastIndex,
                                    animateIn = !entranceDone,
                                    entranceIndex = groupStart + index,
                                    onClick = {
                                        // 等 activeConversationId 真正落盘再导航（否则可能打开上一个会话）
                                        viewModel.select(conv.id) { onOpenChat() }
                                    },
                                    onRename = { renaming = conv },
                                    onSetWorkspace = { editingWorkspace = conv },
                                    onTogglePin = { viewModel.togglePin(conv.id) },
                                    onDelete = { deleting = conv },
                                )
                            }
                        }
                    }
                    // 短列表时下半屏太空（用户反馈）：收敛成一行说明 + 3 个可点示例，不再放大卡
                    if (query.isBlank() && shownList.size <= 5) {
                        item(key = "short_hint") {
                            ShortListHint(
                                onPrompt = { text ->
                                    viewModel.createNewWithPrompt(text) { onOpenChat() }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (creating) {
        NewConversationDialog(
            onConfirm = { workspace ->
                viewModel.createNew(workspace) {
                    creating = false
                    onOpenChat()
                }
            },
            onDismiss = { creating = false },
        )
    }

    editingWorkspace?.let { conv ->
        WorkspaceDialog(
            initial = conv.workspacePath,
            title = "设置工作区",
            onConfirm = { path ->
                viewModel.setWorkspace(conv.id, path)
                editingWorkspace = null
            },
            onDismiss = { editingWorkspace = null },
        )
    }

    renaming?.let { conv ->
        RenameDialog(
            initial = conv.title,
            onConfirm = { title ->
                viewModel.rename(conv.id, title)
                renaming = null
            },
            onDismiss = { renaming = null },
        )
    }

    if (clearingAll) {
        AlertDialog(
            onDismissRequest = { clearingAll = false },
            title = { Text("清除全部历史对话") },
            text = { Text("将删除全部 ${list.size} 个对话，不可恢复，确认？") },
            confirmButton = {
                TextButton(onClick = {
                    clearingAll = false
                    viewModel.clearAll()
                }) {
                    Text("全部删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { clearingAll = false }) { Text("取消") }
            },
        )
    }

    deleting?.let { conv ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除会话") },
            text = { Text("确定删除「${conv.title}」及其全部消息？此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(conv.id)
                    deleting = null
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("取消") }
            },
        )
    }

    if (showRestore) {
        AlertDialog(
            onDismissRequest = { if (!restoreBusy) cloudRestoreViewModel.dismiss() },
            title = { Text("恢复历史数据？") },
            text = {
                Text(
                    "如果你之前在别的手机、或重装前开过同步，点「恢复并开启」会把技能、MCP、记忆和对话记录从账号同步空间恢复回来。\n\n" +
                        "如果是第一次用，点「暂不」即可（之后也可以在设置里手动打开同步）。",
                )
            },
            confirmButton = {
                Button(
                    onClick = cloudRestoreViewModel::restore,
                    enabled = !restoreBusy,
                ) { Text(if (restoreBusy) "正在恢复…" else "恢复并开启") }
            },
            dismissButton = {
                TextButton(onClick = cloudRestoreViewModel::dismiss, enabled = !restoreBusy) { Text("暂不") }
            },
        )
    }
}

/**
 * 顶栏：大标题「会话」+ 副标题（N 个对话 / 运行状态）。
 * 右侧只留搜索、＋、⋮；任务看板/设置/清空全部收进 ⋮（清空为危险项 + 二次确认）。
 * 搜索点开后，标题行就地变成搜索框，右侧给关闭。
 */
@Composable
private fun ConversationTopBar(
    onBack: (() -> Unit)?,
    subtitle: String,
    searching: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    onOpenSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onCreate: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenSettings: () -> Unit,
    onClearAll: () -> Unit,
    canClearAll: Boolean,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (searching) {
            BackHandler(onBack = onCloseSearch)
            LaunchedEffect(Unit) {
                // 搜索一打开就聚焦输入框（键盘自动弹出）；失败不影响手动点输入框
                runCatching { focusRequester.requestFocus() }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.s, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(IconSize.m),
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(Radius.m),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Space.m),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(IconSize.s),
                        )
                        Spacer(Modifier.width(Space.s))
                        Box(modifier = Modifier.weight(1f)) {
                            if (query.isEmpty()) {
                                Text(
                                    text = "搜索标题或聊过的话",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = query,
                                onValueChange = onQueryChange,
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester),
                            )
                        }
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { onQueryChange("") }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "清空搜索内容",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(IconSize.s),
                                )
                            }
                        }
                    }
                }
                IconButton(onClick = onCloseSearch) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "关闭搜索",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(IconSize.m),
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (onBack != null) Space.s else Space.l,
                        end = Space.s,
                        top = Space.s,
                        bottom = Space.s,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(IconSize.m),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "会话",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconButton(onClick = onOpenSearch) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = "搜索会话",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(IconSize.m),
                    )
                }
                IconButton(onClick = onCreate) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "新建对话",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(IconSize.m),
                    )
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "更多操作",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(IconSize.m),
                        )
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("任务看板") },
                            leadingIcon = { Icon(Icons.Default.Dashboard, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onOpenTasks()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("设置") },
                            leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onOpenSettings()
                            },
                        )
                        if (canClearAll) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                            )
                            DropdownMenuItem(
                                text = {
                                    Text("清空全部对话", color = MaterialTheme.colorScheme.error)
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.DeleteSweep,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                },
                                onClick = {
                                    menuOpen = false
                                    onClearAll()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 分组标题：小号 meta 色（今天 / 昨天 / 更早），首组上间距收一点，避免首屏太空。 */
@Composable
private fun ConversationGroupHeader(label: String, count: Int, first: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = Space.xs,
                end = Space.xs,
                top = if (first) Space.s else Space.xl,
                bottom = Space.s,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(Space.s))
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
        )
    }
}

/**
 * 会话行：整行 76dp + 底部 hairline（不再用 Card 包每行）。
 * 活跃行左侧 3dp 主色竖条 + 主色 6% 底；前导 40dp 图标块；标题 15 semibold、预览 13 单行。
 */
@Composable
private fun ConversationRow(
    conv: ConversationEntity,
    active: Boolean,
    running: Boolean,
    doneUnseen: Boolean,
    preview: String?,
    pinned: Boolean,
    showDivider: Boolean,
    animateIn: Boolean,
    entranceIndex: Int,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onSetWorkspace: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    // 入场：alpha 0→1 + 8dp 上移，35ms/项错峰，只播一次
    val enter = remember(conv.id) { Animatable(if (animateIn) 0f else 1f) }
    LaunchedEffect(conv.id) {
        if (animateIn) {
            delay((entranceIndex.coerceIn(0, 8) * KaiMotion.STAGGER_MS).toLong())
            enter.animateTo(1f, tween(KaiMotion.BASE_MS, easing = KaiMotion.emphasized))
        }
    }
    val cleanPreview = cleanPreviewText(preview)
    val timeLabel = formatRowTime(maxOf(conv.updatedAt, conv.createdAt))

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = enter.value
                translationY = (1f - enter.value) * 8.dp.toPx()
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(76.dp)
                .clip(RoundedCornerShape(Radius.m))
                .background(
                    if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.06f)
                    else Color.Transparent,
                )
                .kaiPressable(onClickLabel = "打开会话", onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 活跃行左侧 3dp 主色竖条（行背景已按 12dp 圆角裁切）
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(if (active) MaterialTheme.colorScheme.primary else Color.Transparent),
            )
            Spacer(Modifier.width(Space.m))
            KaiIconTile(
                icon = Icons.Default.ChatBubbleOutline,
                size = 40.dp,
                tint = if (active) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                container = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
            )
            Spacer(Modifier.width(Space.m))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = conv.title.ifBlank { "未命名会话" },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // 占满剩余宽度，时间才能稳定右对齐（fill=false 会让时间紧贴标题）
                        modifier = Modifier.weight(1f),
                    )
                    if (pinned) {
                        Spacer(Modifier.width(Space.xs))
                        Icon(
                            imageVector = Icons.Default.Star,
                            contentDescription = "已置顶",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(IconSize.xs),
                        )
                    }
                    Spacer(Modifier.width(Space.s))
                    Text(
                        text = timeLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    Text(
                        text = cleanPreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (running) {
                        Spacer(Modifier.width(Space.s))
                        KaiRunningDot()
                        Spacer(Modifier.width(Space.xs))
                        Text(
                            text = "运行中",
                            style = MaterialTheme.typography.labelSmall,
                            color = KaiColors.accentAi,
                            maxLines = 1,
                        )
                    } else if (doneUnseen) {
                        Spacer(Modifier.width(Space.s))
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape),
                        )
                        Spacer(Modifier.width(Space.xs))
                        Text(
                            text = "有新结果",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                        )
                    }
                }
            }
            // ⋮ 48dp 触控；重命名/工作区/置顶/删除都在这里，不挤占列表主信息
            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center,
            ) {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "更多操作",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(IconSize.s),
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(if (pinned) "取消置顶" else "置顶") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Star,
                                contentDescription = null,
                                tint = if (pinned) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onTogglePin()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("重命名") },
                        leadingIcon = { Icon(Icons.Default.DriveFileRenameOutline, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(if (conv.workspacePath.isNullOrBlank()) "设置工作区" else "修改工作区")
                                conv.workspacePath?.takeIf { it.isNotBlank() }?.let { path ->
                                    Text(
                                        text = path,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onSetWorkspace()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        }
        if (showDivider) {
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                thickness = 0.5.dp,
            )
        }
    }
}

/** 新建会话：可选设置工作区（手机上的项目目录）。 */
@Composable
private fun NewConversationDialog(
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var workspace by remember { mutableStateOf("") }
    WorkspaceEditor(
        title = "新建会话",
        subtitle = "可选：指定一个手机上的目录作为本会话的工作区（项目目录）。" +
            "文件与命令操作会默认在其中进行。",
        workspace = workspace,
        onWorkspaceChange = { workspace = it },
        confirmLabel = "创建",
        onConfirm = { onConfirm(workspace.takeIf { it.isNotBlank() }) },
        onDismiss = onDismiss,
    )
}

@Composable
private fun WorkspaceDialog(
    initial: String?,
    title: String,
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var workspace by remember { mutableStateOf(initial.orEmpty()) }
    WorkspaceEditor(
        title = title,
        subtitle = "填手机上的目录路径（留空可清除工作区）。",
        workspace = workspace,
        onWorkspaceChange = { workspace = it },
        confirmLabel = "保存",
        onConfirm = { onConfirm(workspace.takeIf { it.isNotBlank() }) },
        onDismiss = onDismiss,
    )
}

@Composable
fun WorkspaceEditor( // 聊天的「新对话」入口也复用它（用户要求：和会话列表一样能选/填工作区）
    title: String,
    subtitle: String,
    workspace: String,
    onWorkspaceChange: (String) -> Unit,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = workspace,
                    onValueChange = onWorkspaceChange,
                    label = { Text("工作区路径") },
                    placeholder = { Text("/sdcard/Projects/myapp") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "常用目录（点击填入）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("/sdcard", "/sdcard/Download", "/sdcard/Documents", "/sdcard/Projects", "/sdcard/DCIM").forEach { path ->
                        TextButton(onClick = { onWorkspaceChange(path) }) {
                            Text(path.substringAfterLast('/').ifBlank { path }, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun RenameDialog(
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名会话") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 短列表提示（用户反馈：只有几条会话时下半屏太空）。
 *
 * 收敛成一行说明 + 3 个示例 chip；点示例会把那句话**放进新会话的输入框**（不自动发送），
 * 用户想发就发、想改就改。chip 行可横向滚动，窄屏不换行、不叠第二张卡。
 */
@Composable
private fun ShortListHint(onPrompt: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.xl),
    ) {
        Text(
            text = "试试这样说 · 点一句直接放进输入框，你确认后再发送",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Space.s)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            listOf(
                "帮我整理今天的通知",
                "看看我屏幕上是什么",
                "把这段话翻译成英文",
            ).forEach { example ->
                KaiChip(text = example, onClick = { onPrompt(example) })
            }
        }
    }
}

// ---------------- 纯前端分组 / 时间 / 预览清洗（不改数据层） ----------------

private data class ConversationGroup(
    val key: String,
    val label: String,
    val items: List<ConversationEntity>,
)

/**
 * 置顶的排最前（单独一组，保留"置顶永不沉底"），其余按「今天 / 昨天 / 更早」分桶。
 * 用 updatedAt，缺失时回退 createdAt；组内保持 ViewModel 给的排序。
 */
private fun groupConversations(
    list: List<ConversationEntity>,
    pinned: Set<Long>,
): List<ConversationGroup> {
    if (list.isEmpty()) return emptyList()
    val pinnedItems = if (pinned.isEmpty()) emptyList() else list.filter { it.id in pinned }
    val unpinned = list.filterNot { it.id in pinned }
    val startOfToday = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val startOfYesterday = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, -1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val today = ArrayList<ConversationEntity>()
    val yesterday = ArrayList<ConversationEntity>()
    val earlier = ArrayList<ConversationEntity>()
    unpinned.forEach { conv ->
        val time = maxOf(conv.updatedAt, conv.createdAt)
        when {
            time >= startOfToday -> today += conv
            time >= startOfYesterday -> yesterday += conv
            else -> earlier += conv
        }
    }
    return buildList {
        if (pinnedItems.isNotEmpty()) add(ConversationGroup("pinned", "置顶", pinnedItems))
        if (today.isNotEmpty()) add(ConversationGroup("today", "今天", today))
        if (yesterday.isNotEmpty()) add(ConversationGroup("yesterday", "昨天", yesterday))
        if (earlier.isNotEmpty()) add(ConversationGroup("earlier", "更早", earlier))
    }
}

/** 行内时间：今天只给 HH:mm（分组已说明是"今天"），昨天给"昨天"，更早给 MM-dd。 */
private fun formatRowTime(epoch: Long): String {
    if (epoch <= 0L) return ""
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = epoch }
    val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(epoch))
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    val isYesterday = yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
        yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    if (isYesterday) return "昨天"
    return SimpleDateFormat("MM-dd", Locale.CHINA).format(Date(epoch))
}

/**
 * 预览文字清洗：历史消息里可能带 `🔧` 这类 emoji 前缀，真机字体渲染不一致、
 * 也让列表显得像草稿。这里只过滤常见 emoji 区段（不碰中文与常规标点），
 * 比整段过滤代理区 `[\uD800-\uDFFF]` 可靠（那会把正常生僻字也吃掉）。
 */
private fun cleanPreviewText(preview: String?): String {
    val raw = preview?.trim().orEmpty()
    if (raw.isEmpty()) return "还没有消息"
    val firstLine = raw.substringBefore('\n').trim()
    val stripped = stripEmoji(firstLine).trim()
    return stripped.ifBlank { "…" }
}

private fun stripEmoji(text: String): String {
    if (text.isEmpty()) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
            val codePoint = Character.toCodePoint(c, text[i + 1])
            if (isEmojiCodePoint(codePoint)) {
                i += 2
                continue
            }
            out.append(c).append(text[i + 1])
            i += 2
            continue
        }
        if (c == '\uFE0F' || c == '\u200D' || c == '\u20E3' || c in '\u2600'..'\u27BF' || c in '\u2B00'..'\u2BFF') {
            i++
            continue
        }
        out.append(c)
        i++
    }
    return out.toString()
}

private fun isEmojiCodePoint(codePoint: Int): Boolean =
    codePoint in 0x1F000..0x1FAFF || codePoint in 0x2600..0x27BF || codePoint in 0x2B00..0x2BFF
