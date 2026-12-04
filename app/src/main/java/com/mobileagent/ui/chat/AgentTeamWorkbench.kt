package com.mobileagent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mobileagent.agent.AgentTeamRun
import com.mobileagent.agent.AgentTeamStore
import com.mobileagent.agent.TeamTaskState
import com.mobileagent.agent.TeamTaskStatus

@Composable
private fun teamStatusColor(status: TeamTaskStatus): Color = when (status) {
    TeamTaskStatus.RUNNING -> MaterialTheme.colorScheme.primary
    TeamTaskStatus.DONE -> Color(0xFF2E9E76)
    TeamTaskStatus.FAILED -> MaterialTheme.colorScheme.error
    TeamTaskStatus.PENDING, TeamTaskStatus.SKIPPED -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun teamStatusText(status: TeamTaskStatus): String = when (status) {
    TeamTaskStatus.RUNNING -> "运行中"
    TeamTaskStatus.DONE -> "完成"
    TeamTaskStatus.FAILED -> "失败"
    TeamTaskStatus.PENDING -> "待开始"
    TeamTaskStatus.SKIPPED -> "已跳过"
}

/**
 * 聊天页顶部的「智能体团队」条：运行中自动展开，点开进入团队工作台。
 * 视觉沿用现有 SubagentDock，不引入新的 AI 风格组件。
 */
@Composable
fun AgentTeamDock(run: AgentTeamRun, onOpen: () -> Unit) {
    var expanded by rememberSaveable(run.startedAt) { mutableStateOf(run.running > 0) }
    LaunchedEffect(run.running > 0) {
        if (run.running > 0) expanded = true
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(onClickLabel = "打开智能体团队工作台") { onOpen() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Psychology,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text("智能体团队", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(6.dp))
            Text(
                buildString {
                    append(run.total).append(" 个")
                    if (run.running > 0) append(" · ").append(run.running).append(" 运行中")
                    if (run.status != AgentTeamRun.STATUS_RUNNING) append(" · 已结束")
                    if (!expanded) append(" · 点击查看")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起智能体团队" else "展开智能体团队",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (expanded) {
            run.tasks.forEach { task ->
                AgentTeamRow(task = task, onClick = onOpen)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

@Composable
private fun AgentTeamRow(task: TeamTaskState, onClick: () -> Unit) {
    val color = teamStatusColor(task.status)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClickLabel = "打开智能体团队工作台") { onClick() }
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("●", color = color, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.width(6.dp))
        Text(
            task.agentName,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            task.title,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(teamStatusText(task.status), style = MaterialTheme.typography.labelSmall, color = color)
        Icon(
            Icons.Default.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * 智能体团队工作台：总控 + 成员任务板 + 交接消息。
 *
 * 参考 Coze/Claude Code 的 agent 面板：
 * - 一眼看到团队状态、谁在跑、谁完成/失败；
 * - 任务板按状态分组，点任务看它自己的过程；
 * - 交接消息展示“上一个智能体给下一个留了什么”;
 * - 不暴露原始 prompt / 密钥 / 内部异常。
 */
@Composable
fun AgentTeamWorkbench(run: AgentTeamRun, onBack: () -> Unit) {
    var selectedTask by remember { mutableStateOf<TeamTaskState?>(null) }
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                        .heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ChevronLeft, contentDescription = "返回主聊天")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            run.teamName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            buildString {
                                append(if (run.status == AgentTeamRun.STATUS_RUNNING) "运行中" else "已结束")
                                append(" · ").append(run.done).append("/").append(run.total).append(" 完成")
                                if (run.failed > 0) append(" · ").append(run.failed).append(" 失败")
                                append(" · ").append(AgentTeamStore.formatDuration(run.elapsedMs))
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider()
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Text("本轮目标", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.size(4.dp))
                                Text(
                                    run.mission.ifBlank { "（未填写目标）" },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Spacer(Modifier.size(8.dp))
                                Text(
                                    buildString {
                                        if (run.promptTokens + run.completionTokens > 0) {
                                            append("用量 ").append(AgentTeamStore.formatTokens(run.promptTokens))
                                                .append(" / ").append(AgentTeamStore.formatTokens(run.completionTokens))
                                                .append(" tokens · ")
                                        }
                                        append("等待 ").append(run.pending).append(" · 运行中 ").append(run.running)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    item {
                        TeamSectionTitle("总控")
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("●", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                                Spacer(Modifier.width(8.dp))
                                Text(run.leadName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.width(8.dp))
                                Text("主对话", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.weight(1f))
                                Text(
                                    if (run.status == AgentTeamRun.STATUS_RUNNING) "协调中" else "已收口",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    val groups = listOf(
                        "进行中" to run.tasks.filter { it.status == TeamTaskStatus.RUNNING },
                        "待开始" to run.tasks.filter { it.status == TeamTaskStatus.PENDING },
                        "已完成" to run.tasks.filter { it.status == TeamTaskStatus.DONE },
                        "失败" to run.tasks.filter { it.status == TeamTaskStatus.FAILED },
                    ).filter { it.second.isNotEmpty() }
                    groups.forEach { (label, tasks) ->
                        item { TeamSectionTitle(label) }
                        items(tasks, key = { "task-${it.index}" }) { task ->
                            TeamTaskCard(task = task, onClick = { selectedTask = task })
                        }
                    }
                    if (run.messages.isNotEmpty()) {
                        item { TeamSectionTitle("交接消息") }
                        items(run.messages.takeLast(8), key = { it.id }) { msg ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(
                                        msg.from + if (msg.to != null) " → " + msg.to else " → 团队",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Spacer(Modifier.size(3.dp))
                                    Text(
                                        msg.text.replace('\n', ' '),
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    selectedTask?.let { task ->
        AgentTranscriptDialog(task = task, onDismiss = { selectedTask = null })
    }
}

@Composable
private fun TeamSectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
    )
}

@Composable
private fun TeamTaskCard(task: TeamTaskState, onClick: () -> Unit) {
    val color = teamStatusColor(task.status)
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "查看 ${task.agentName} 的过程") { onClick() },
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("●", color = color, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.width(6.dp))
                Text(task.agentName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(6.dp))
                Surface(
                    color = color.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        task.role.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = color,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(teamStatusText(task.status), style = MaterialTheme.typography.labelSmall, color = color)
                Icon(
                    Icons.Default.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(Modifier.size(4.dp))
            Text(task.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (task.dependsOn.isNotEmpty()) {
                Spacer(Modifier.size(3.dp))
                Text(
                    "等待/参考任务 " + task.dependsOn.joinToString("、") { "#$it" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val line = buildString {
                if (task.steps > 0) append(task.steps).append(" 步")
                if (task.toolCalls > 0) append(" · ").append(task.toolCalls).append(" 次工具")
                if (task.promptTokens + task.completionTokens > 0) {
                    append(" · ").append(AgentTeamStore.formatTokens(task.promptTokens))
                        .append("/").append(AgentTeamStore.formatTokens(task.completionTokens)).append(" tok")
                }
                if (task.finishedAt > 0 && task.startedAt > 0) {
                    append(" · ").append(AgentTeamStore.formatDuration(task.finishedAt - task.startedAt))
                }
            }
            if (line.isNotBlank()) {
                Spacer(Modifier.size(4.dp))
                Text(line, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val preview = task.summary.ifBlank { task.error ?: task.transcript.lineSequence().lastOrNull().orEmpty() }
            if (preview.isNotBlank()) {
                Spacer(Modifier.size(6.dp))
                Text(
                    preview.replace('\n', ' '),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AgentTranscriptDialog(task: TeamTaskState, onDismiss: () -> Unit) {
    val listState = rememberLazyListState()
    val lines = remember(task.transcript) {
        task.transcript.lineSequence().filter { it.isNotBlank() }.toList()
    }
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) runCatching { listState.animateScrollToItem(lines.lastIndex) }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                        .heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.ChevronLeft, contentDescription = "返回团队工作台")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            task.agentName + " · " + task.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            task.role.label + " · " + teamStatusText(task.status),
                            style = MaterialTheme.typography.labelSmall,
                            color = teamStatusColor(task.status),
                        )
                    }
                }
                HorizontalDivider()
                if (task.summary.isNotBlank() || task.error != null) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                        if (task.summary.isNotBlank()) {
                            Text("结论", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(task.summary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 3.dp))
                        }
                        task.error?.let {
                            Spacer(Modifier.size(6.dp))
                            Text("错误：" + it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    HorizontalDivider()
                }
                if (lines.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("（还没有过程记录）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        items(lines) { line ->
                            Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 3.dp))
                        }
                    }
                }
            }
        }
    }
}
