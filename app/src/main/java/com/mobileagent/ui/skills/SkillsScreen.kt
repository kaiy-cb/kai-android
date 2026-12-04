package com.mobileagent.ui.skills

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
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
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiEmptyState
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.IconSize
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space
import kotlinx.coroutines.delay

/**
 * 技能管理：一段可复用的领域指令。
 * 启用后会出现在系统提示词中，也可以在对话里用 /技能名 直接调用。
 *
 * 视觉：紧凑行列表（不再是大卡瀑布）——首字母色块 + 名称/一句话说明 + 开关 + ⋮；
 * 搜索与筛选固定在顶部，新建/导入放顶栏，不再用会盖住最后一行的悬浮按钮。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsScreen(
    onBack: () -> Unit,
    viewModel: SkillsViewModel = hiltViewModel(),
) {
    val skills by viewModel.skills.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var editing by remember { mutableStateOf<SkillEntity?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SkillEntity?>(null) }
    var importing by remember { mutableStateOf(false) }
    // 搜索 + 筛选：技能一多（现在 60+），光靠划屏幕找不到东西
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(SkillFilter.ALL) }
    // 下拉刷新：重新扫描技能目录（本地操作很快，固定转 500ms 让反馈看得见）
    var refreshing by remember { mutableStateOf(false) }
    // 技能存放位置说明默认收起：日常不需要看实现细节
    var folderExpanded by rememberSaveable { mutableStateOf(false) }
    val shown = remember(skills, query, filter) { SkillFiltering.apply(skills, query, filter) }

    // 刷新转圈最短展示 500ms，避免"闪一下"看不出发生过
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(500)
            refreshing = false
        }
    }

    LaunchedEffect(Unit) {
        viewModel.message.collect { snackbarHostState.showSnackbar(it) }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            KaiTopBar(
                title = "技能",
                onBack = onBack,
                subtitle = if (skills.isEmpty()) null else skills.size.toString() + " 个技能",
                actions = {
                    IconButton(onClick = { creating = true }) {
                        Icon(Icons.Default.Add, contentDescription = "新建技能")
                    }
                    IconButton(onClick = { importing = true }) {
                        Icon(Icons.Default.FileDownload, contentDescription = "导入技能")
                    }
                },
            )
            SkillsFolderRow(
                expanded = folderExpanded,
                onToggle = { folderExpanded = !folderExpanded },
                onRefresh = { viewModel.refreshFromDisk() },
            )
            if (skills.isNotEmpty()) {
                // 2026-11-20 用户反馈"想同时调用多个技能"：把用法写在列表上方，别让人猜。
                KaiCaption(
                    text = "对话里输入 /技能名 可直接调用；点输入框「+ → 技能」可多选（不限个数，正文会占上下文）。",
                    modifier = Modifier.padding(horizontal = Space.l, vertical = Space.xs),
                )
                SkillSearchBar(
                    query = query,
                    onQueryChange = { query = it },
                    filter = filter,
                    onFilterChange = { filter = it },
                    shown = shown.size,
                    total = skills.size,
                )
            }
            // 下拉刷新 = 重新扫描技能目录（本地操作，500ms 后复位）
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
                when {
                    skills.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        KaiEmptyState(
                            icon = Icons.Default.Extension,
                            title = "还没有技能",
                            description = "技能是一段可复用的做法，输入 / 就能调用。可以从链接装一个，或自己写一个。",
                            action = {
                                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                                    KaiButton(text = "新建技能", onClick = { creating = true })
                                    KaiButton(
                                        text = "从链接安装",
                                        onClick = { importing = true },
                                        style = KaiButtonStyle.Secondary,
                                    )
                                }
                            },
                        )
                    }

                    shown.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        KaiEmptyState(
                            icon = Icons.Default.Search,
                            title = "没有找到匹配的技能",
                            description = "换个关键词，或清除当前筛选条件。",
                            action = {
                                KaiButton(
                                    text = "清除筛选",
                                    onClick = {
                                        query = ""
                                        filter = SkillFilter.ALL
                                    },
                                    style = KaiButtonStyle.Secondary,
                                )
                            },
                        )
                    }

                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = Space.xs, bottom = Space.xxl),
                    ) {
                        itemsIndexed(shown, key = { _, skill -> skill.id }) { index, skill ->
                            SkillRow(
                                skill = skill,
                                modifier = Modifier.padding(horizontal = Space.l),
                                onToggle = { viewModel.toggle(skill.id, it) },
                                onEdit = { editing = skill },
                                onDelete = { deleting = skill },
                            )
                            if (index != shown.lastIndex) {
                                KaiDivider(
                                    modifier = Modifier.padding(horizontal = Space.l),
                                    indent = 0.dp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (creating) {
        SkillEditDialog(
            initial = null,
            onSave = { skill ->
                viewModel.save(skill)
                creating = false
            },
            onDismiss = { creating = false },
        )
    }
    if (importing) {
        SkillImportDialog(
            onImport = { text ->
                viewModel.importMarkdown(text)
                importing = false
            },
            onInstallRemote = { input ->
                viewModel.installFromRemote(input)
                importing = false
            },
            onDismiss = { importing = false },
        )
    }
    editing?.let { skill ->
        SkillEditDialog(
            initial = skill,
            onSave = { updated ->
                viewModel.save(updated)
                editing = null
            },
            onDismiss = { editing = null },
        )
    }
    deleting?.let { skill ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除技能") },
            text = { Text("确定删除「${skill.name}」？删除后对话里就不能再用 /${skill.name} 调用它了。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(skill.id)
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

/**
 * 文件夹提示行：一句话说明「放进去就是安装」，右侧重新扫描；
 * 展开只给用户语言说明（不展示 App 私有目录的实现路径）。
 */
@Composable
private fun SkillsFolderRow(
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
                text = "把技能文件放进技能库后会自动安装",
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
 * 技能搜索 + 筛选行：自绘 44dp 搜索框（圆角 12），右侧一排 chip 切「全部 / 已启用 / 内置 / 自己装的」，
 * 末尾显示命中数（例如 3/61），让人一眼知道筛选起作用了。
 */
@Composable
private fun SkillSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    filter: SkillFilter,
    onFilterChange: (SkillFilter) -> Unit,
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
                                text = "搜索技能名或说明",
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
            SkillFilter.entries.forEach { f ->
                KaiChip(
                    text = f.label,
                    onClick = { onFilterChange(f) },
                    selected = filter == f,
                )
            }
            Text(
                text = "$shown/$total",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Space.s),
            )
        }
    }
}

/** 首字母色块：每行一个，避免整页都是同一个 puzzle 图标。 */
@Composable
private fun SkillLetterTile(name: String, enabled: Boolean) {
    val letter = name.trim().take(1).ifBlank { "?" }.uppercase()
    val tint = if (enabled) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(Radius.m))
            .background(tint.copy(alpha = 0.10f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = letter,
            style = MaterialTheme.typography.titleSmall,
            color = tint,
        )
    }
}

/** 技能行：64dp 高、hairline 分隔；右侧开关 + ⋮（编辑 / 删除）。 */
@Composable
private fun SkillRow(
    skill: SkillEntity,
    modifier: Modifier = Modifier,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SkillLetterTile(name = skill.name, enabled = skill.enabled)
        Spacer(Modifier.width(Space.m))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "/" + skill.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (skill.builtin) {
                    KaiTag(text = "内置")
                    Spacer(Modifier.width(Space.xs))
                }
                Text(
                    text = skill.description.ifBlank { "没有填写说明" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(Modifier.width(Space.s))
        Switch(checked = skill.enabled, onCheckedChange = onToggle)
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
                    text = { Text("编辑技能") },
                    onClick = {
                        menuOpen = false
                        onEdit()
                    },
                )
                DropdownMenuItem(
                    text = { Text("删除技能", color = MaterialTheme.colorScheme.error) },
                    onClick = {
                        menuOpen = false
                        onDelete()
                    },
                )
            }
        }
    }
}

@Composable
private fun SkillImportDialog(
    onImport: (String) -> Unit,
    onInstallRemote: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var remote by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入技能") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Text(
                    "支持 SKILL.md 说明书格式；压缩包里的技能会逐个安装，同名会更新。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 一键安装放在最上面：它最省事，也不会被下面的大粘贴框挤出可视区
                OutlinedTextField(
                    value = remote,
                    onValueChange = { remote = it },
                    label = { Text("仓库 / 链接") },
                    placeholder = { Text("owner/repo、GitHub/Gitee 链接、zip 直链或 /sdcard/xx.zip") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "填好上面一行点「从链接安装」即可。也可以把说明书内容粘贴到下面：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("粘贴说明书内容") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onInstallRemote(remote) },
                enabled = remote.isNotBlank(),
            ) { Text("从链接安装") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(
                    onClick = { onImport(text) },
                    enabled = text.isNotBlank(),
                ) { Text("粘贴导入") }
            }
        },
    )
}

@Composable
private fun SkillEditDialog(
    initial: SkillEntity?,
    onSave: (SkillEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var description by remember { mutableStateOf(initial?.description ?: "") }
    var content by remember { mutableStateOf(initial?.content ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建技能" else "编辑技能") },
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
                    label = { Text("名称（对话里用 /名称 调用）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("一句话说明") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("指令内容（写给 KAI 的步骤说明）") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        SkillEntity(
                            id = initial?.id ?: 0,
                            name = name.trim(),
                            description = description.trim(),
                            content = content.trim(),
                            enabled = initial?.enabled ?: true,
                            builtin = initial?.builtin ?: false,
                            createdAt = initial?.createdAt ?: System.currentTimeMillis(),
                        ),
                    )
                },
                enabled = name.isNotBlank() && content.isNotBlank(),
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
