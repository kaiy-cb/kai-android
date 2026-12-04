package com.mobileagent.ui.mcp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.data.db.McpServerEntity
import com.mobileagent.mcp.McpPresets
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiEmptyState
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiStatus
import com.mobileagent.ui.components.KaiStatusPill
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space
import com.mobileagent.util.UrlGuard
import kotlinx.coroutines.delay

/**
 * MCP 插件管理：接入远程 MCP (Model Context Protocol) 服务器，
 * 其工具会以 mcp__服务器__工具 的形式自动提供给 Agent 使用。
 *
 * 视觉：顶部一行说明 + 搜索筛选 + 两组紧凑行（内置 / 已添加）。
 * 每行右侧只放一个主控件（开关）+ ⋮（同步 / 删除），不再用会挡内容的悬浮按钮。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpScreen(
    onBack: () -> Unit,
    viewModel: McpViewModel = hiltViewModel(),
) {
    val servers by viewModel.servers.collectAsStateWithLifecycle()
    val busyId by viewModel.busyId.collectAsStateWithLifecycle()
    // 内置预设跟随云端下发（登录后自动出现；本机只保留缓存）
    val presets by viewModel.presets.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var adding by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<McpServerEntity?>(null) }
    // 搜索 + 筛选：服务器越加越多时（这里已经有 9 台 / 内置 7 条），找一台要划半天
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(McpFilter.ALL) }
    // 下拉刷新：重新扫描本地 MCP 配置目录（很快，固定转 500ms 让反馈看得见）
    var refreshing by remember { mutableStateOf(false) }
    var folderExpanded by rememberSaveable { mutableStateOf(false) }
    val shownServers = remember(servers, query, filter) { McpFiltering.applyServers(servers, query, filter) }
    val addedUrls = remember(servers) { servers.map { it.url }.toSet() }
    val shownPresets = remember(presets, query, servers) {
        McpFiltering.filterPresets(presets, query, addedUrls)
    }

    LaunchedEffect(Unit) {
        viewModel.message.collect { snackbarHostState.showSnackbar(it) }
    }
    // 刷新转圈最短展示 500ms，避免"闪一下"看不出发生过
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(500)
            refreshing = false
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            KaiTopBar(
                title = "MCP 插件",
                onBack = onBack,
                subtitle = if (servers.isEmpty()) null else servers.size.toString() + " 个已添加",
                actions = {
                    IconButton(onClick = { adding = true }) {
                        Icon(Icons.Default.Add, contentDescription = "添加服务器")
                    }
                    IconButton(onClick = { importing = true }) {
                        Icon(Icons.Default.FileDownload, contentDescription = "导入配置")
                    }
                },
            )
            // 下拉刷新 = 重新扫描本地配置；整页只用一个滚动容器（内置 + 已添加一起滚）
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    if (!refreshing) {
                        refreshing = true
                        viewModel.refreshFromDisk()
                    }
                },
                modifier = Modifier.fillMaxSize(),
            ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                Column(modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s)) {
                    KaiBanner(
                        level = KaiBannerLevel.Info,
                        text = "填远程 MCP 地址后点「同步」拉取工具；手动填的地址默认禁止本机 / 局域网访问。",
                    )
                }
                McpSearchBar(
                    query = query,
                    onQueryChange = { query = it },
                    filter = filter,
                    onFilterChange = { filter = it },
                    shown = shownServers.size,
                    total = servers.size,
                )

                // ---------- 内置服务 ----------
                KaiSectionHeader(
                    title = "内置 MCP 服务",
                    caption = "官方配置，点「添加」后再点「同步」拉取工具",
                )
                when {
                    presets.isEmpty() -> {
                        KaiCaption(
                            "登录后会自动同步内置服务（需要联网）。",
                            Modifier.padding(horizontal = Space.l),
                        )
                    }

                    shownPresets.isEmpty() -> {
                        KaiCaption(
                            "内置服务里没有匹配「" + query + "」的。",
                            Modifier.padding(horizontal = Space.l),
                        )
                    }

                    else -> {
                        Column(modifier = Modifier.padding(horizontal = Space.l)) {
                            shownPresets.forEachIndexed { index, preset ->
                                McpPresetRow(
                                    preset = preset,
                                    added = preset.url in addedUrls,
                                    onAdd = { viewModel.add(preset.name, preset.url, null, true) },
                                )
                                if (index != shownPresets.lastIndex) {
                                    KaiDivider(indent = 0.dp)
                                }
                            }
                        }
                    }
                }

                // 一个服务器一个配置文件；放在 App 私有目录里
                McpFolderRow(
                    expanded = folderExpanded,
                    onToggle = { folderExpanded = !folderExpanded },
                    onRefresh = { viewModel.refreshFromDisk() },
                )

                // ---------- 已添加的服务器 ----------
                if (servers.isNotEmpty()) {
                    KaiSectionHeader(
                        title = if (shownServers.size == servers.size) {
                            "已添加（" + servers.size + "）"
                        } else {
                            "已添加（" + shownServers.size + "/" + servers.size + "）"
                        },
                        caption = "开关控制是否把工具提供给 KAI；工具越多每轮越贵",
                    )
                }
                when {
                    servers.isEmpty() -> {
                        KaiEmptyState(
                            icon = Icons.Default.Extension,
                            title = "还没有添加 MCP 服务",
                            description = "从上面的内置服务里挑一个，或点右上角「+」填地址添加。",
                            modifier = Modifier.padding(horizontal = Space.l),
                            action = {
                                KaiButton(text = "添加服务器", onClick = { adding = true })
                            },
                        )
                    }

                    shownServers.isEmpty() -> {
                        Column(
                            modifier = Modifier.padding(horizontal = Space.l),
                            verticalArrangement = Arrangement.spacedBy(Space.s),
                        ) {
                            KaiCaption("已添加的服务器里没有匹配的。")
                            KaiButton(
                                text = "清除筛选",
                                onClick = {
                                    query = ""
                                    filter = McpFilter.ALL
                                },
                                style = KaiButtonStyle.Secondary,
                            )
                        }
                    }

                    else -> {
                        Column(modifier = Modifier.padding(horizontal = Space.l)) {
                            shownServers.forEachIndexed { index, server ->
                                McpServerRow(
                                    server = server,
                                    builtin = McpPresets.isBuiltin(server.url, presets),
                                    busy = busyId == server.id,
                                    onSync = { viewModel.sync(server.id) },
                                    onToggle = { viewModel.toggle(server.id, it) },
                                    onDelete = { deleting = server },
                                )
                                if (index != shownServers.lastIndex) {
                                    KaiDivider(indent = 0.dp)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(Space.xxl))
            }
            } // PullToRefreshBox
        }
    }

    if (adding) {
        AddServerDialog(
            onAdd = { name, url, headers, allowPrivate ->
                viewModel.add(name, url, headers, allowPrivate)
                adding = false
            },
            onDismiss = { adding = false },
        )
    }

    if (importing) {
        McpImportDialog(
            onImport = { text, allowPrivate ->
                viewModel.importJson(text, allowPrivate)
                importing = false
            },
            onInstallRemote = { input, allowPrivate ->
                viewModel.installFromRemote(input, allowPrivate)
                importing = false
            },
            onDismiss = { importing = false },
        )
    }

    deleting?.let { server ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除 MCP 服务器") },
            text = { Text("确定删除「" + server.name + "」？已缓存的工具会一并移除。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.remove(server.id)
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
}

/** 上次同步时间：今天显示 HH:mm，其它天显示 MM-dd HH:mm。 */
private fun formatSyncTime(ms: Long): String {
    if (ms <= 0) return ""
    val now = java.util.Calendar.getInstance()
    val then = java.util.Calendar.getInstance().apply { timeInMillis = ms }
    val sameDay = now.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR) &&
        now.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR)
    return java.text.SimpleDateFormat(
        if (sameDay) "HH:mm" else "MM-dd HH:mm",
        java.util.Locale.CHINA,
    ).format(java.util.Date(ms))
}

/** 已添加服务器行：名称 + 状态胶囊 + 地址/工具数 + 开关 + ⋮（同步 / 删除）。 */
@Composable
private fun McpServerRow(
    server: McpServerEntity,
    builtin: Boolean,
    busy: Boolean,
    onSync: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val failed = server.statusText?.contains("失败") == true
    val connected = server.toolCount > 0 || server.statusText?.startsWith("已连接") == true
    val status = when {
        failed -> KaiStatus.Failed
        !server.enabled -> KaiStatus.Off
        connected -> KaiStatus.Success
        else -> KaiStatus.Waiting
    }
    val statusText = when {
        failed -> "连接失败"
        !server.enabled -> "已关闭"
        connected -> "已连接"
        else -> "未同步"
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = server.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (builtin) {
                    Spacer(Modifier.width(Space.xs))
                    KaiTag(text = "内置")
                }
                Spacer(Modifier.width(Space.s))
                KaiStatusPill(status = status, text = statusText)
            }
            Text(
                text = server.url + if (server.allowPrivate) " · 允许局域网" else "",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val syncedAt = if (server.lastSyncAt > 0) formatSyncTime(server.lastSyncAt) else ""
            val metaParts = buildList {
                if (server.toolCount > 0) add(server.toolCount.toString() + " 个工具")
                if (syncedAt.isNotEmpty()) add("同步于 " + syncedAt)
                if (server.enabled && server.toolCount > 0) {
                    add("约 " + (server.toolCount * 260 / 1000) + "k tokens/轮")
                }
            }
            if (metaParts.isNotEmpty()) {
                val crowded = server.enabled && server.toolCount >= 50
                Text(
                    text = metaParts.joinToString(" · ") + if (crowded) "（用时再开）" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (crowded) KaiColors.danger else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(Space.s))
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(Space.s))
        }
        Switch(checked = server.enabled, onCheckedChange = onToggle)
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "更多操作",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("同步工具") },
                    enabled = !busy,
                    onClick = {
                        menuOpen = false
                        onSync()
                    },
                )
                DropdownMenuItem(
                    text = { Text("删除服务器", color = MaterialTheme.colorScheme.error) },
                    onClick = {
                        menuOpen = false
                        onDelete()
                    },
                )
            }
        }
    }
}

/** 内置服务行：名称 +「内置」标签 + 一句说明 + 右侧「已添加」/「添加」。 */
@Composable
private fun McpPresetRow(
    preset: McpPresets.Preset,
    added: Boolean,
    onAdd: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = preset.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(Space.s))
                KaiTag(text = "内置")
            }
            Text(
                text = preset.note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(Space.s))
        if (added) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IconSize.xs),
                )
                Spacer(Modifier.width(Space.xs))
                Text(
                    text = "已添加",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            KaiButton(text = "添加", onClick = onAdd, style = KaiButtonStyle.Text)
        }
    }
}

/** 配置说明行：一句话说明「放进去就是添加」，右侧重新扫描；展开只给用户语言说明（不展示私有路径）。 */
@Composable
private fun McpFolderRow(
    expanded: Boolean,
    onToggle: () -> Unit,
    onRefresh: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Space.l)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(IconSize.xs),
            )
            Spacer(Modifier.width(Space.s))
            Text(
                text = "从配置文件自动添加；改完点「重新扫描」",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRefresh) {
                Text("重新扫描", style = MaterialTheme.typography.labelMedium)
            }
        }
        if (expanded) {
            KaiCaption(
                text = "用上面的按钮添加或导入即可。",
                modifier = Modifier.padding(start = Space.s, bottom = Space.s),
            )
        }
    }
}

/**
 * MCP 搜索 + 筛选行：自绘 44dp 搜索框（圆角 12），chip 切「全部 / 已启用 / 已关闭」
 * （只作用于「已添加」那一栏），末尾显示命中数。
 */
@Composable
private fun McpSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    filter: McpFilter,
    onFilterChange: (McpFilter) -> Unit,
    shown: Int,
    total: Int,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(Radius.m))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                .padding(start = Space.m, end = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(IconSize.xs),
            )
            Spacer(Modifier.width(Space.s))
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.weight(1f),
                decorationBox = { innerTextField ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                text = "搜索服务器名或地址",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        innerTextField()
                    }
                },
            )
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "清空搜索",
                        modifier = Modifier.size(IconSize.xs),
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            McpFilter.entries.forEach { f ->
                KaiChip(
                    text = f.label,
                    onClick = { onFilterChange(f) },
                    selected = filter == f,
                )
            }
            if (total > 0) {
                Text(
                    text = "$shown/$total",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = Space.s),
                )
            }
        }
    }
}

@Composable
private fun McpImportDialog(
    onImport: (String, Boolean) -> Unit,
    onInstallRemote: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var remote by remember { mutableStateOf("") }
    var allowPrivate by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入 MCP 配置") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Text(
                    "支持 Claude Desktop / mcp.json 这类配置。只支持远程服务，本地进程型的会被跳过。\n" +
                        "配置里可能含第三方服务的 Key，确认来源可信再导入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = remote,
                    onValueChange = { remote = it },
                    label = { Text("仓库 / 链接") },
                    placeholder = { Text("owner/repo、mcp.json 直链或 /sdcard/xx.zip") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "填好上面一行点「从链接安装」；也可以把配置内容粘贴到下面：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("粘贴配置内容") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = allowPrivate, onCheckedChange = { allowPrivate = it })
                    Spacer(Modifier.width(Space.s))
                    Text("允许局域网/本机地址", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onInstallRemote(remote, allowPrivate) },
                enabled = remote.isNotBlank(),
            ) { Text("从链接安装") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(
                    onClick = { onImport(text, allowPrivate) },
                    enabled = text.isNotBlank(),
                ) { Text("粘贴导入") }
            }
        },
    )
}

@Composable
private fun AddServerDialog(
    onAdd: (String, String, String?, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var headers by remember { mutableStateOf("") }
    var allowPrivate by remember { mutableStateOf(false) }

    val verdict = if (url.isBlank()) null else UrlGuard.validate(url, allowPrivate)
    val rejected = verdict as? UrlGuard.Verdict.Rejected

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加 MCP 服务器") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("服务器地址（http/https）") },
                    placeholder = { Text("https://example.com/mcp") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (rejected != null && !allowPrivate) {
                    Text(
                        rejected.reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = headers,
                    onValueChange = { headers = it },
                    label = { Text("请求头（可选）") },
                    placeholder = { Text("""{"Authorization":"Bearer xxx"}""") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(90.dp),
                )
                Text(
                    "请求头里可能含第三方服务的 Key：只保存在本机，确认来源可信再用。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = allowPrivate, onCheckedChange = { allowPrivate = it })
                    Spacer(Modifier.width(Space.s))
                    Text("允许局域网/本机地址（自担风险）", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onAdd(name, url, headers.takeIf { it.isNotBlank() }, allowPrivate) },
                enabled = name.isNotBlank() && url.isNotBlank() && (rejected == null || allowPrivate),
            ) {
                Text("添加并连接")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
