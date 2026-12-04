package com.mobileagent.ui.plugins

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Construction
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.plugin.PluginEntry
import com.mobileagent.plugin.PluginMarket
import com.mobileagent.plugin.code.CodePluginMeta
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiEmptyState
import com.mobileagent.ui.components.KaiIconTile
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiStatusPill
import com.mobileagent.ui.components.KaiStatus
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 插件页（2026-11-18 重设计）。
 *
 * 结构：精选（官方目录，只显示未安装）→ 我的插件 → 代码插件（试验）。
 * 原则（R12）：第一屏直接见内容，安全提示只放在有风险的区块（代码插件）里，
 * 不再在页头堆免责墙；卡片统一 KaiCard + 类型图标 + 标签，描述一律截断。
 */
@Composable
fun PluginsScreen(
    onBack: () -> Unit,
    viewModel: PluginsViewModel = hiltViewModel(),
) {
    val plugins by viewModel.plugins.collectAsStateWithLifecycle()
    val codePlugins by viewModel.codePlugins.collectAsStateWithLifecycle()
    val codeBusy by viewModel.codePluginBusy.collectAsStateWithLifecycle()
    val codeInstall by viewModel.codeInstallProgress.collectAsStateWithLifecycle()
    val market by viewModel.market.collectAsStateWithLifecycle()

    // 顶层读一次所有状态并转成纯值（LazyColumn 内容 lambda 只捕获这些值，
    // 状态变化直接触发本组合重组——避免内容 lambda 陈旧导致区块不渲染，见 DEVLOG 2026-11-18）。
    val installedIds = plugins.map { it.manifest.id }.toSet()
    val marketEntries: List<PluginMarket.Entry> =
        (market as? PluginMarket.State.Ready)?.entries.orEmpty()
    // 精选只显示未安装的：装完自动从精选消失，开关在「我的插件」里统一操作。
    val marketNotInstalled = marketEntries.filterNot { it.type == "data" && it.id in installedIds }

    val snackbar = remember { SnackbarHostState() }
    var showImport by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<PluginEntry?>(null) }
    var pendingCodeDelete by remember { mutableStateOf<CodePluginMeta?>(null) }
    var pendingCodeEnable by remember { mutableStateOf<CodePluginMeta?>(null) }
    var showCodeImport by remember { mutableStateOf(false) }
    var codeUrl by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        viewModel.message.collect { snackbar.showSnackbar(it) }
    }

    Scaffold(
        topBar = {
            KaiTopBar(
                title = "插件",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { showImport = true }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = "导入插件",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        if (marketNotInstalled.isEmpty() && plugins.isEmpty() && codePlugins.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                KaiEmptyState(
                    icon = Icons.Default.Extension,
                    title = "还没有插件",
                    description = "点右上角「导入」，或从精选里装一个",
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(
                    start = Space.l, end = Space.l, top = Space.s, bottom = Space.xl,
                ),
            ) {
                // ---------- 精选（官方目录，未安装的） ----------
                if (marketNotInstalled.isNotEmpty()) {
                    item(key = "market-head") {
                        KaiSectionHeader(
                            title = "精选",
                            caption = "官方维护，点安装即可用",
                            topPad = Space.s,
                        )
                    }
                    items(marketNotInstalled, key = { "market:" + it.id }) { entry ->
                        MarketPluginCard(
                            entry = entry,
                            onInstall = { viewModel.installMarketEntry(entry) },
                        )
                    }
                }

                // ---------- 我的插件 ----------
                if (plugins.isNotEmpty()) {
                    item(key = "mine-head") {
                        KaiSectionHeader(
                            title = "我的插件 · " + plugins.size,
                            caption = "启用后参与任务；你的规则和自装插件优先于普通通用规则",
                            topPad = Space.m,
                        )
                    }
                    items(plugins, key = { it.manifest.id }) { entry ->
                        PluginCard(
                            entry = entry,
                            onToggle = { viewModel.setEnabled(entry.manifest.id, it) },
                            onDelete = { pendingDelete = entry },
                        )
                    }
                }

                // ---------- 代码插件（试验） ----------
                item(key = "code-head") {
                    KaiSectionHeader(
                        title = "代码插件 · 试验",
                        caption = "给 KAI 增加新工具。会运行第三方代码，请只装你信任的来源",
                        topPad = Space.m,
                    )
                }
                if (codeInstall.busy) {
                    item(key = "code-progress") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = Space.s, vertical = Space.xs),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(Space.s))
                            Text(
                                codeInstall.phase +
                                    if (codeInstall.bytes > 0) " · " + formatBytes(codeInstall.bytes) else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (codePlugins.isEmpty()) {
                    item(key = "code-actions") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                            modifier = Modifier.padding(top = Space.xs, bottom = Space.m),
                        ) {
                            KaiButton(
                                text = "安装示例",
                                onClick = { viewModel.installSampleCodePlugin() },
                                style = KaiButtonStyle.Secondary,
                                enabled = !codeBusy && !codeInstall.busy,
                            )
                            KaiButton(
                                text = "从链接安装",
                                onClick = { showCodeImport = true },
                                style = KaiButtonStyle.Secondary,
                                enabled = !codeBusy && !codeInstall.busy,
                            )
                        }
                    }
                } else {
                    items(codePlugins, key = { "code:" + it.id }) { entry ->
                        CodePluginCard(
                            entry = entry,
                            busy = codeBusy,
                            onToggle = { enabled ->
                                if (enabled) pendingCodeEnable = entry
                                else viewModel.setCodePluginEnabled(entry.id, false)
                            },
                            onDelete = { pendingCodeDelete = entry },
                        )
                    }
                    item(key = "code-actions-tail") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                            modifier = Modifier.padding(top = Space.s),
                        ) {
                            KaiButton(
                                text = "从链接安装",
                                onClick = { showCodeImport = true },
                                style = KaiButtonStyle.Secondary,
                                enabled = !codeBusy && !codeInstall.busy,
                            )
                        }
                    }
                }
            }
        }
    }

    // ---------- 弹窗（逻辑保持，只精简文案） ----------

    if (showImport) {
        ImportPluginDialog(
            onDismiss = { showImport = false },
            onJson = { showImport = false; viewModel.installJson(it) },
            onUrl = { showImport = false; viewModel.installFromUrl(it) },
            onFile = { uri -> showImport = false; viewModel.installFromFile(uri) },
        )
    }

    if (showCodeImport) {
        AlertDialog(
            onDismissRequest = { showCodeImport = false },
            title = { Text("从链接安装代码插件") },
            text = {
                Column {
                    Text(
                        "填 GitHub 仓库或 zip 直链。安装后不会自动运行，确认风险后再启用。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(Space.s))
                    OutlinedTextField(
                        value = codeUrl,
                        onValueChange = { codeUrl = it },
                        label = { Text("https 链接") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val u = codeUrl
                    showCodeImport = false
                    codeUrl = ""
                    viewModel.installCodePluginFromUrl(u)
                }) { Text("安装") }
            },
            dismissButton = { TextButton(onClick = { showCodeImport = false }) { Text("取消") } },
        )
    }

    pendingCodeEnable?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingCodeEnable = null },
            title = { Text("启用代码插件") },
            text = {
                Text("「" + entry.name + "」会在内置的隔离环境里运行第三方代码，可能访问网络。只启用你信任的插件；可随时停用。")
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingCodeEnable = null
                    viewModel.setCodePluginEnabled(entry.id, true)
                }) { Text("启用") }
            },
            dismissButton = { TextButton(onClick = { pendingCodeEnable = null }) { Text("取消") } },
        )
    }

    pendingCodeDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingCodeDelete = null },
            title = { Text("删除代码插件") },
            text = { Text("确定删除「" + entry.name + "」吗？它安装的文件和新增的工具会一起移除。") },
            confirmButton = {
                TextButton(onClick = { pendingCodeDelete = null; viewModel.removeCodePlugin(entry.id) }) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingCodeDelete = null }) { Text("取消") }
            },
        )
    }

    pendingDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除插件") },
            text = { Text("确定删除「" + entry.manifest.name + "」吗？删除后它的提示词不再生效。") },
            confirmButton = {
                TextButton(onClick = { pendingDelete = null; viewModel.delete(entry.manifest.id) }) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }
}

// ============================== 卡片 ==============================

/** 精选条目：官方目录里还没安装的。装好后会从精选区消失（去「我的插件」里开关）。 */
@Composable
private fun MarketPluginCard(
    entry: PluginMarket.Entry,
    onInstall: () -> Unit,
) {
    // 浅金底把精选和普通列表区分开（KaiCard 只有 surface 底，这里单独上色）。
    Surface(
        shape = RoundedCornerShape(Radius.l),
        color = KaiColors.accentAi.copy(alpha = 0.07f),
        border = BorderStroke(1.dp, KaiColors.accentAi.copy(alpha = 0.25f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Space.xs),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(Space.l),
        ) {
            KaiIconTile(
                icon = if (entry.type == "code") Icons.Default.Terminal else Icons.Default.AutoAwesome,
                tint = KaiColors.accentAi,
            )
            Spacer(Modifier.width(Space.m))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.description.isNotBlank()) {
                    Text(
                        text = entry.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            Spacer(Modifier.width(Space.m))
            TextButton(onClick = onInstall, modifier = Modifier.height(48.dp)) {
                Text("安装")
            }
        }
    }
}

/** 插件图标按功能区分（同一色拼图没有识别度——2026-11-18 视觉评审）：图标 + 语义色。 */
@Composable
private fun pluginVisual(id: String): Pair<ImageVector, Color> = when {
    id.contains("anti-cheat") -> Icons.Default.Shield to KaiColors.danger
    id.contains("dev-delivery") -> Icons.Default.Terminal to KaiColors.info
    id.contains("game-cheat") -> Icons.Default.SportsEsports to KaiColors.accentAi
    id.contains("reverse-toolbox") -> Icons.Default.Construction to KaiColors.warning
    id.contains("web-reverse") -> Icons.Default.Language to KaiColors.success
    else -> Icons.Default.Extension to MaterialTheme.colorScheme.primary
}
@Composable
private fun PluginCard(
    entry: PluginEntry,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    KaiCard(
        modifier = Modifier.padding(vertical = Space.xs),
        onClick = { onToggle(!entry.enabled) },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val visual = pluginVisual(entry.manifest.id)
            KaiIconTile(icon = visual.first, tint = visual.second)
            Spacer(Modifier.width(Space.m))
            Column(modifier = Modifier.weight(1f)) {
                // 标题独占一行（小屏下与标签同行会把「协议分析实战」挤成「协议分析…」）；
                // 标签挪到描述行首，宽度压力小且依然醒目。
                Text(
                    text = entry.manifest.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 3.dp),
                ) {
                    KaiTag(
                        // 「用户」歧义（2026-11-19 用户反馈：像"服务端用户数据"）；实际含义是
                        // 用户自己通过链接/文件/插件市场装进手机的插件——改叫「自装」。
                        text = if (entry.builtin) "内置" else "自装",
                        color = if (entry.builtin) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            KaiColors.info
                        },
                    )
                    if (entry.manifest.description.isNotBlank()) {
                        Spacer(Modifier.width(Space.s))
                        Text(
                            text = entry.manifest.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            }
            Spacer(Modifier.width(Space.s))
            Switch(checked = entry.enabled, onCheckedChange = onToggle)
            if (!entry.builtin) {
                IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "删除插件",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 代码插件条目：同风格卡片 + 状态（出错用红胶囊提示一行原因）。 */
@Composable
private fun CodePluginCard(
    entry: CodePluginMeta,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    KaiCard(modifier = Modifier.padding(vertical = Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            KaiIconTile(icon = Icons.Default.Terminal, tint = KaiColors.info)
            Spacer(Modifier.width(Space.m))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.error != null) {
                    KaiStatusPill(
                        status = KaiStatus.Failed,
                        text = codePluginErrorLine(entry.error),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                } else {
                    Text(
                        text = when {
                            entry.enabled && entry.tools.isNotEmpty() ->
                                "已启用 · " + entry.tools.size + " 个工具"
                            entry.enabled -> "已启用"
                            else -> "未启用"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            Spacer(Modifier.width(Space.m))
            Switch(checked = entry.enabled, onCheckedChange = onToggle, enabled = !busy)
            IconButton(onClick = onDelete, enabled = !busy, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "删除代码插件",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (entry.error != null) {
            Text(
                text = "可停用后重试，或删除后重新安装",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 56.dp),
            )
        }
    }
}

// ============================== 弹窗 ==============================

@Composable
private fun ImportPluginDialog(
    onDismiss: () -> Unit,
    onJson: (String) -> Unit,
    onUrl: (String) -> Unit,
    onFile: (android.net.Uri) -> Unit,
) {
    var json by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(onFile)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入插件") },
        text = {
            Column {
                OutlinedTextField(
                    value = json,
                    onValueChange = { json = it },
                    label = { Text("粘贴插件配置") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Space.s))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("或填插件链接（https）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Space.s))
                Text(
                    "都不填可直接选本地文件。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    when {
                        json.isNotBlank() -> onJson(json)
                        url.isNotBlank() -> onUrl(url)
                        else -> picker.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }
                },
            ) { Text(if (json.isBlank() && url.isBlank()) "选择文件…" else "导入") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun formatBytes(n: Long): String = when {
    n >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1fMB", n / 1048576.0)
    n >= 1024 -> String.format(java.util.Locale.US, "%.0fKB", n / 1024.0)
    else -> n.toString() + "B"
}

/** 代码插件失败原因：展示真实 error（压成一行、截断到 60 字以内）；没有原因时给通用退路。 */
private fun codePluginErrorLine(error: String?): String {
    val text = error.orEmpty().trim().replace('\n', ' ').trim()
    if (text.isEmpty()) return "运行失败，可停用后重试"
    return if (text.length <= 60) text else text.take(59) + "…"
}
