package com.mobileagent.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiRunningDot
import com.mobileagent.ui.theme.Radius
import com.mobileagent.util.formatDuration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val cardJson = Json { ignoreUnknownKeys = true }
private val SuccessGreen = KaiColors.success

/** 命令退出码非 0（但确实执行了）——用琥珀色提示，避免和"工具彻底失败"混淆。 */
private val WarnAmber = KaiColors.warning

/**
 * 工具卡在**显示层**的六种状态（ToolStatus 只有 RUNNING/OK/FAILED，数据模型在
 * agent/RunState.kt，聊天 UI 无写权限，所以这里按工具输出做语义映射）：
 *
 * - RUNNING     正在执行
 * - OK          成功
 * - WARN        命令确实执行了，只是退出码非 0（多命令串联的常见情况）
 * - FAILED      真失败（异常/超时/报错退出）
 * - BLOCKED     被策略闸门拦截（路线闸门/缺 impact 打回/死循环刹车）——不是工具坏了
 * - NEEDS_USER  需要用户做决定（审批/确认类）——等人在回路
 *
 * 为什么必须区分：真机上单任务 857 次 run_shell / 104 次"失败"，其中一大半是
 * 策略闸门把调用打回给模型重来。全画成红卡会让用户以为功能坏了（审计 P1-2）。
 */
internal enum class ToolVisualStatus { RUNNING, OK, WARN, FAILED, BLOCKED, NEEDS_USER }

/**
 * 策略闸门/循环刹车的强特征（**只在输出开头 240 字符内匹配**）。
 *
 * 之前用 `output.contains("已拦截"/"安全策略"/"被打回")` 全串匹配：普通输出里出现
 * "已拦截 3 个请求"（防火墙/抓包日志）、文件内容含"安全策略"时会被误判成 BLOCKED。
 * 现在只认首行的结构化前缀，且去掉过度通用的词（审计 P2-1）。
 */
private val BLOCKED_MARKERS = listOf(
    "[路线闸门]",
    "先被打回了",
    "死循环刹车",
    "被安全策略拦截",
    "路线未确认",
    "未确认方案",
)

/** 需要用户拍板的输出标记（同样只看输出开头）。 */
private val NEEDS_USER_MARKERS = listOf(
    "需要用户审批",
    "需要用户确认",
    "需要你确认",
    "等待用户确认",
    "请你确认",
    "需要用户决定",
)

/** 状态判定只看输出开头，避免长输出正文里的普通词造成误判。 */
private const val STATUS_HEAD_CHARS = 240

/** 工具卡显示状态：闸门类判定优先于"失败"（被拦不等于坏）。 */
internal fun toolVisualStatus(card: ToolCard): ToolVisualStatus {
    if (card.status == ToolStatus.RUNNING) return ToolVisualStatus.RUNNING
    val head = card.output.orEmpty().take(STATUS_HEAD_CHARS)
    if (BLOCKED_MARKERS.any { head.contains(it) }) return ToolVisualStatus.BLOCKED
    if (NEEDS_USER_MARKERS.any { head.contains(it) }) return ToolVisualStatus.NEEDS_USER
    if (card.status == ToolStatus.OK) return ToolVisualStatus.OK
    // 退出码非 0 ≠ 工具没跑起来：多命令用 ; / && 串联时，最后一条失败（甚至只是 ls 没匹配）
    // 就会让退出码变 1。这种情况标成琥珀色警告，而不是刺眼的红色错误（用户反馈"爆红"看不懂）。
    val output = card.output.orEmpty()
    val nonZeroExit = output.contains("exit=") || output.contains("exit_code=")
    return if (nonZeroExit) ToolVisualStatus.WARN else ToolVisualStatus.FAILED
}

/**
 * 失败/拦截卡是否「默认展开」：只有**当前 live 任务里最后一次失败**才自动展开（首行错误
 * 由折叠态预览负责）；历史消息一律默认折叠。旧实现把所有 FAILED/BLOCKED 都默认展开成
 * 240dp 输出，长任务历史变成"红色卡片墙"（审计 P1-3）。纯函数，便于单测。
 */
internal fun shouldAutoExpandToolFailure(
    live: Boolean,
    running: Boolean,
    isLastFailure: Boolean,
    visual: ToolVisualStatus,
): Boolean = live && running && isLastFailure &&
    (visual == ToolVisualStatus.FAILED || visual == ToolVisualStatus.BLOCKED)

/** 当前工具列表里"最后一个失败/拦截"的 key（供 ToolCallGroup 判断谁自动展开）。 */
internal fun lastFailureKey(tools: List<ToolCard>): String? =
    tools.lastOrNull {
        val visual = toolVisualStatus(it)
        visual == ToolVisualStatus.FAILED || visual == ToolVisualStatus.BLOCKED
    }?.key

/** 状态在无障碍/TalkBack 里的说明。 */
private fun toolVisualLabel(status: ToolVisualStatus): String = when (status) {
    ToolVisualStatus.RUNNING -> "正在执行"
    ToolVisualStatus.OK -> "执行成功"
    ToolVisualStatus.WARN -> "命令已执行但退出码非 0"
    ToolVisualStatus.FAILED -> "执行失败"
    ToolVisualStatus.BLOCKED -> "被安全策略拦截"
    ToolVisualStatus.NEEDS_USER -> "需要你决定"
}

/**
 * 失败/拦截时默认展示的「首行错误」：找第一条带错误特征的行，找不到就取第一行非空内容。
 * 目的是让用户不必展开就能知道"为什么失败"（长任务里失败 104 次时尤其重要）。
 */
internal fun firstErrorLine(output: String?): String {
    val lines = output.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return ""
    val markers = listOf("error", "Error", "ERROR", "异常", "失败", "报错", "Traceback", "❌", "exit=", "stderr", "无法", "拒绝")
    val hit = lines.firstOrNull { line -> markers.any { line.contains(it) } } ?: lines.first()
    return hit.take(160)
}

/**
 * 工具分类徽章：按实际工具能力区分截图、文件、界面、联网、终端等操作。
 * 之前所有工具都只是一个名字，看不出它到底动用了哪类能力（用户反馈）。
 */
private data class ToolBadge(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val color: Color)

@Composable
private fun badgeOf(name: String, isDownload: Boolean = false): ToolBadge {
    val cs = MaterialTheme.colorScheme
    return when {
        name == "use_skill" -> ToolBadge("技能", Icons.Default.AutoAwesome, cs.tertiary)
        name.startsWith("mcp__") || name == "mcp_call" || name == "mcp_list_tools" ->
            ToolBadge("MCP", Icons.Default.Extension, cs.primary)
        name == "web_search" || name == "web_fetch" -> ToolBadge("联网", Icons.Default.Language, Color(0xFF00897B))
        name == "download_file" || (name == "run_shell" && isDownload) ->
            ToolBadge("下载", Icons.Default.FileDownload, Color(0xFF1565C0))
        name == "todo_write" -> ToolBadge("任务", Icons.Default.Checklist, cs.onSurfaceVariant)
        name == "ask_user" -> ToolBadge("询问", Icons.Default.HelpOutline, cs.tertiary)
        name == "screenshot" -> ToolBadge("截图", Icons.Default.PhotoCamera, cs.secondary)
        name in FILE_TOOLS -> ToolBadge("文件", Icons.Default.InsertDriveFile, cs.primary)
        name == "spawn_agent" -> ToolBadge("子代理", Icons.Default.SmartToy, cs.tertiary)
        name == "remember_preference" -> ToolBadge("记忆", Icons.Default.AutoAwesome, cs.tertiary)
        name == "apk_info" -> ToolBadge("应用", Icons.Default.PhoneAndroid, cs.secondary)
        name in UI_TOOLS -> ToolBadge("界面", Icons.Default.PhoneAndroid, cs.secondary)
        name == "run_shell" -> ToolBadge("终端", Icons.Default.Terminal, cs.onSurfaceVariant)
        else -> ToolBadge("工具", Icons.Default.Build, cs.onSurfaceVariant)
    }
}

private val UI_TOOLS = setOf(
    "dump_screen", "tap", "swipe", "input_text", "press_key", "open_app", "open_deep_link", "list_apps", "wait",
)

private val FILE_TOOLS = setOf("read_file", "write_file", "edit_file", "list_dir", "search_files")

@Composable
fun ToolCallCard(
    card: ToolCard,
    /**
     * 是否允许"失败/拦截时自动展开"：由调用方判断"这条是不是当前 live 任务里最后一个失败"。
     * 历史消息一律 false（默认折叠，靠首行错误预览），避免长任务变成红色卡片墙（审计 P1-3）。
     */
    autoExpandFailure: Boolean = false,
) {
    val visual = remember(card.status, card.output) { toolVisualStatus(card) }
    // 默认折叠；只有当前 live 任务的最后一个失败/拦截卡自动展开首行错误，其余靠折叠态预览
    val defaultExpanded = autoExpandFailure &&
        (visual == ToolVisualStatus.FAILED || visual == ToolVisualStatus.BLOCKED)
    var userOverride by rememberSaveable(card.key) { mutableStateOf(false) }
    var overrideExpanded by rememberSaveable(card.key) { mutableStateOf(defaultExpanded) }
    val expanded = if (userOverride) overrideExpanded else defaultExpanded
    val toggleExpanded = {
        overrideExpanded = !expanded
        userOverride = true
    }
    val statusColor by animateColorAsState(
        targetValue = when (visual) {
            ToolVisualStatus.WARN -> WarnAmber
            ToolVisualStatus.BLOCKED -> MaterialTheme.colorScheme.outline
            ToolVisualStatus.NEEDS_USER -> MaterialTheme.colorScheme.primary
            ToolVisualStatus.RUNNING -> MaterialTheme.colorScheme.primary
            ToolVisualStatus.OK -> SuccessGreen
            ToolVisualStatus.FAILED -> MaterialTheme.colorScheme.error
        },
        label = "toolStatusColor",
    )
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(Radius.m),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.m))
            .semantics {
                contentDescription = "${displayToolName(card.name)} ${toolVisualLabel(visual)}"
            }
            .clickable(onClickLabel = if (expanded) "收起详情" else "展开详情") { toggleExpanded() },
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // A4：运行中→成功/失败的图标切换淡入淡出，不在原地硬切
                Crossfade(
                    targetState = visual,
                    animationSpec = tween(150),
                    label = "toolStatusIcon",
                ) { status ->
                    when (status) {
                        ToolVisualStatus.RUNNING -> KaiRunningDot(modifier = Modifier.size(14.dp))

                        ToolVisualStatus.OK -> Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(15.dp),
                        )

                        ToolVisualStatus.WARN -> Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(15.dp),
                        )

                        ToolVisualStatus.BLOCKED -> Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(15.dp),
                        )

                        ToolVisualStatus.NEEDS_USER -> Icon(
                            Icons.Default.HelpOutline,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(15.dp),
                        )

                        ToolVisualStatus.FAILED -> Icon(
                            Icons.Default.Error,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                // 下载类命令单独给「下载」徽章：让用户一眼看到"它在给我下东西"（用户反馈想要这个提示）
                val isDownload = card.args.contains("curl") || card.args.contains("wget")
                val badge = badgeOf(card.name, isDownload)
                Surface(color = badge.color.copy(alpha = 0.15f), shape = RoundedCornerShape(6.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                    ) {
                        Icon(
                            badge.icon,
                            contentDescription = null,
                            tint = badge.color,
                            modifier = Modifier.size(11.dp),
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            badge.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = badge.color,
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    displayToolName(card.name),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelLarge,
                    color = statusColor,
                )
                Spacer(Modifier.width(8.dp))
                // argSummary 会 JSON 解析：每个 token 重组都重算会白烧 CPU（长任务里工具卡长期可见）
                val argsText = remember(card.args) { argSummary(card.args) }
                Text(
                    argsText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                card.elapsedMs?.let {
                    Text(
                        formatDuration(it),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起工具详情" else "展开工具详情",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 运行中且已有流式输出：标题下直接显示尾部（Codex 式实时终端感）
            if (card.status == ToolStatus.RUNNING && !card.output.isNullOrBlank()) {
                Text(
                    card.output.orEmpty().takeLast(600),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                )
            }
            // 失败/拦截且没展开：直接给出首行错误，用户不必点开（长任务里失败 100+ 次时关键）
            val errorPreview = remember(card.output, visual) {
                if (!expanded && (visual == ToolVisualStatus.FAILED || visual == ToolVisualStatus.BLOCKED ||
                        visual == ToolVisualStatus.NEEDS_USER)
                ) {
                    firstErrorLine(card.output)
                } else {
                    ""
                }
            }
            if (errorPreview.isNotBlank()) {
                Text(
                    errorPreview,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (visual) {
                        ToolVisualStatus.BLOCKED -> MaterialTheme.colorScheme.onSurfaceVariant
                        ToolVisualStatus.NEEDS_USER -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.error
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 5.dp),
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column {
                    if (card.args.isNotBlank() && card.args != "{}") {
                        DetailText("参数", card.args)
                    }
                    card.output?.takeIf { it.isNotBlank() }?.let {
                        // 2026-10-27：apply_patch 也返回 ```diff 块，和 write_file/edit_file 一样
                        // 按增删行染色展示；否则多文件补丁只能看纯文本。
                        if (card.name in setOf("write_file", "edit_file", "apply_patch") &&
                            it.contains("```diff")
                        ) {
                            DiffDetail(it)
                        } else {
                            DetailText(
                                when (visual) {
                                    ToolVisualStatus.WARN ->
                                        "输出（命令已执行，退出码非 0，请先看内容判断是哪一步的问题）"
                                    ToolVisualStatus.BLOCKED ->
                                        "被拦截的说明（这是执行策略拦下的，不是工具坏了）"
                                    ToolVisualStatus.NEEDS_USER -> "需要你决定的内容"
                                    ToolVisualStatus.FAILED -> "错误"
                                    else -> "结果"
                                },
                                it,
                            )
                        }
                    }
                }
            }
            // 文件快速打开（用户反馈：dump/读取出来的文件应该在下面直接能打开）：
            // 从参数与输出里收集路径，点一下弹系统「打开方式」——图片/视频/APK/so/文档都行，
            // /data 这类 root 路径自动拷进缓存再分享（详见 FileOpen）。
            val linkedFiles = remember(card.key, card.output) {
                if (card.status == ToolStatus.RUNNING) emptyList()
                else FileOpen.fromToolCard(card.name, card.args, card.output)
            }
            LinkedFilesColumn(paths = linkedFiles, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

/**
 * 单文件回滚入口（2026-10-27 用户要求：diff 逐块审查 + 一键回滚）。
 *
 * ToolCallCard 是纯 UI，拿不到 ChatViewModel；ChatScreen 进入时把当前会话的回滚函数
 * 放到这个总线上，DiffDetail 点击「回滚此文件」时回调。页面销毁时清空，避免泄漏。
 */
internal object FileRollbackBus {
    @Volatile
    var handler: ((String) -> Unit)? = null
}

/** write_file 的输出：解析 ```diff 块并按增删行染色渲染。 */
@Composable
private fun DiffDetail(output: String) {
    Column(modifier = Modifier.padding(top = 6.dp)) {
        Text(
            "改动",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val inDiff = output.substringAfter("```diff", "").substringBefore("```")
        val addColor = Color(0xFF2E7D32)
        val removeColor = Color(0xFFC62828)
        val hunkColor = Color(0xFF1565C0)
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(top = 2.dp),
            ) {
                // diff 块之外的前置说明（如「已写入 …」「改动：+x / -y」）按普通文本显示
                val head = output.substringBefore("```diff")
                if (head.isNotBlank()) {
                    Text(
                        head.trim(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                inDiff.lines().forEach { line ->
                    val (color, bg) = when {
                        line.startsWith("+++") || line.startsWith("---") ->
                            MaterialTheme.colorScheme.onSurfaceVariant to null
                        line.startsWith("@@") -> hunkColor to null
                        line.startsWith("+") -> addColor to Color(0x1A2E7D32)
                        line.startsWith("-") -> removeColor to Color(0x1AC62828)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant to null
                    }
                    Text(
                        line.ifBlank { " " },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        color = color,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(bg ?: Color.Transparent),
                    )
                }
                // diff 块之后的尾注
                val tail = output.substringAfterLast("```", "")
                if (tail.isNotBlank()) {
                    Text(
                        tail.trim(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        // 逐文件回滚：查看完 diff 可以直接撤掉某一个文件（不用回滚整轮）
        val rollback = FileRollbackBus.handler
        val rollbackFiles = remember(output) { diffPaths(output) }
        if (rollback != null && rollbackFiles.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(top = 2.dp),
            ) {
                rollbackFiles.take(4).forEach { path ->
                    TextButton(
                        onClick = { rollback(path) },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                        Text(
                            "回滚 " + path.substringAfterLast('/').take(24),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

/** 从 unified diff 里提取涉及的文件（新增/修改用 +++，删除用 ---）。 */
private fun diffPaths(output: String): List<String> {
    val paths = LinkedHashSet<String>()
    val minus = Regex("^--- (?:a/)?(.+)$", RegexOption.MULTILINE)
    val plus = Regex("^\\+\\+\\+ (?:b/)?(.+)$", RegexOption.MULTILINE)
    plus.findAll(output).map { it.groupValues[1].trim() }.forEach {
        if (it.isNotBlank() && it != "/dev/null") paths.add(it)
    }
    minus.findAll(output).map { it.groupValues[1].trim() }.forEach {
        if (it.isNotBlank() && it != "/dev/null") paths.add(it)
    }
    return paths.toList()
}

@Composable
private fun DetailText(label: String, text: String) {
    Column(modifier = Modifier.padding(top = 6.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                text,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(top = 2.dp),
            )
        }
    }
}

/** 流式输出时的闪烁光标。 */
@Composable
fun StreamingCursor() {
    val transition = rememberInfiniteTransition(label = "cursor")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "cursorAlpha",
    )
    Text(
        "▍",
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.alpha(alpha),
    )
}

/** 等待首个 token 时的阶段指示器（文案由调用方给：已读取技能/已准备工具/模型响应中）。 */
@Composable
fun ThinkingIndicator(prefix: String = "模型响应中…") {
    val transition = rememberInfiniteTransition(label = "thinking")
    val dot1 by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "d1")
    val dot2 by transition.animateFloat(0.15f, 1f, infiniteRepeatable(tween(900, delayMillis = 150), RepeatMode.Reverse), label = "d2")
    val dot3 by transition.animateFloat(0.3f, 1f, infiniteRepeatable(tween(900, delayMillis = 300), RepeatMode.Reverse), label = "d3")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Default.SmartToy,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(15.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            prefix,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(4.dp))
        listOf(dot1, dot2, dot3).forEach { a ->
            Box(
                modifier = Modifier
                    .padding(horizontal = 1.5.dp)
                    .size(4.dp)
                    .alpha(a)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

private fun displayToolName(raw: String): String = when (raw) {
    "spawn_agent" -> "子代理"
    "spawn_agents" -> "并行子代理"
    else -> if (raw.startsWith("mcp__")) raw.substringAfter("mcp__").replace("__", "·") else raw
}

private fun argSummary(args: String): String {
    if (args.isBlank() || args == "{}") return ""
    return try {
        val obj = cardJson.parseToJsonElement(args) as? JsonObject ?: return args.take(80)
        obj.entries.joinToString(", ") { (key, value) ->
            val text = (value as? JsonPrimitive)?.content ?: value.toString()
            "$key=${text.take(40)}"
        }.take(120)
    } catch (t: Throwable) {
        args.take(120)
    }
}
