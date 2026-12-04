package com.mobileagent.ui.tasks

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiCard
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiEmptyState
import com.mobileagent.ui.components.KaiIconTile
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiStatus
import com.mobileagent.ui.components.KaiStatusPill
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space
import kotlinx.coroutines.delay

/**
 * 任务页：所有正在运行的会话进度一屏可见，同时是定时任务 / 通知触发的家。
 *
 * 手机场景的关键点：用户不会一直盯着正在跑的任务；切走后要有地方
 * 一眼看到「跑到哪了、卡在待审批、花了多少上下文、清单第几步」，
 * 并且能直接进会话或停止，而不是翻会话列表去猜哪个在跑。
 *
 * 视觉：安静的控制台——顶部 KaiTopBar，运行卡片 = 标题 + 状态胶囊 + 3dp 进度条 + 一行 meta，
 * 空态给一个明确的「去发一个任务」；定时/触发不再暴露私有文件路径。
 */
@Composable
fun TaskBoardScreen(
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    viewModel: TaskBoardViewModel = hiltViewModel(),
) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val automation by viewModel.automation.collectAsStateWithLifecycle()
    val scheduleError by viewModel.scheduleError.collectAsStateWithLifecycle()
    val scheduleAdded by viewModel.scheduleAdded.collectAsStateWithLifecycle()
    val recent by viewModel.recent.collectAsStateWithLifecycle()
    val detail by viewModel.detail.collectAsStateWithLifecycle()
    var addOpen by remember { mutableStateOf(false) }
    var stopConfirm by remember { mutableStateOf<TaskBoardViewModel.TaskRow?>(null) }
    LaunchedEffect(scheduleAdded) {
        if (scheduleAdded > 0L) addOpen = false
    }
    // 每秒重算耗时（数据本身由 VM 每秒刷新，这里驱动 UI 重组）
    val now by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        KaiTopBar(
            title = "任务",
            onBack = onBack,
            subtitle = if (rows.isEmpty()) null else rows.size.toString() + " 个任务运行中",
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = Space.s, bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            // ---------- 正在运行 ----------
            item { KaiSectionHeader(title = "正在运行", caption = "切到别的页面也会在这里显示进度") }
            if (rows.isEmpty()) {
                item {
                    KaiEmptyState(
                        icon = Icons.Default.PlayArrow,
                        title = "还没有正在运行的任务",
                        description = "在任意对话里发一个任务，跑起来后就会出现在这里，切走也不会丢。",
                        modifier = Modifier.padding(horizontal = Space.l),
                        action = {
                            KaiButton(text = "去发一个任务", onClick = onOpenChat)
                        },
                    )
                }
            } else {
                items(rows, key = { it.id }) { row ->
                    TaskCard(
                        row = row,
                        now = now,
                        modifier = Modifier.padding(horizontal = Space.l),
                        onOpen = {
                            viewModel.open(row.id)
                            onOpenChat()
                        },
                        onStop = { stopConfirm = row },
                        onDetail = { viewModel.showDetail(row.id) },
                    )
                }
            }

            // ---------- 最近结束（失败可一键重试） ----------
            if (recent.isNotEmpty()) {
                item { KaiSectionHeader(title = "最近结束", caption = "失败的任务可以一键重试") }
                items(recent, key = { "r:" + it.id }) { r ->
                    RecentCard(
                        row = r,
                        modifier = Modifier.padding(horizontal = Space.l),
                        onRetry = { viewModel.retry(r.id) },
                        onOpen = {
                            viewModel.open(r.id)
                            onOpenChat()
                        },
                    )
                }
            }

            // ---------- 定时任务 ----------
            item { KaiSectionHeader(title = "定时任务", caption = "到点自动在指定对话里执行一次") }
            if (automation.schedules.isEmpty()) {
                item {
                    KaiCaption(
                        "还没有定时任务。到点自动执行一条指令，触发后自动移除。",
                        Modifier.padding(horizontal = Space.l),
                    )
                }
            }
            items(automation.schedules, key = { "s:" + it.raw }) { task ->
                ScheduleCard(
                    task = task,
                    modifier = Modifier.padding(horizontal = Space.l),
                    onCancel = { viewModel.cancelSchedule(task.raw) },
                )
            }
            if (automation.scheduleBad.isNotEmpty()) {
                item {
                    BadLines(
                        title = "有 " + automation.scheduleBad.size + " 条定时任务不完整，暂时不会执行",
                        lines = automation.scheduleBad,
                        modifier = Modifier.padding(horizontal = Space.l),
                    )
                }
            }
            if (automation.missed.isNotEmpty()) {
                item {
                    KaiSectionHeader(
                        title = "最近错过",
                        caption = "手机重启或 App 没运行导致；已从定时列表移除",
                    )
                }
                items(automation.missed) { line ->
                    KaiCaption(line, Modifier.padding(horizontal = Space.l))
                }
            }
            item {
                KaiButton(
                    text = "新建定时任务",
                    onClick = { addOpen = true },
                    style = KaiButtonStyle.Secondary,
                    modifier = Modifier.padding(horizontal = Space.l),
                )
            }

            // ---------- 通知触发 ----------
            item { KaiSectionHeader(title = "通知触发", caption = "指定 App 的通知到达时自动执行任务") }
            if (automation.triggers.isEmpty()) {
                item {
                    KaiBanner(
                        level = KaiBannerLevel.Info,
                        text = "需要「通知使用权」：到「我的 → 权限设置」里开启后，指定 App 的通知才会触发任务。",
                        modifier = Modifier.padding(horizontal = Space.l),
                    )
                }
            }
            items(automation.triggers, key = { "t:" + it.raw }) { rule ->
                TriggerCard(
                    rule = rule,
                    modifier = Modifier.padding(horizontal = Space.l),
                    onDelete = { viewModel.deleteTrigger(rule.raw) },
                )
            }
            if (automation.triggerBad.isNotEmpty()) {
                item {
                    BadLines(
                        title = "有 " + automation.triggerBad.size + " 条通知触发设置不完整，暂时不会生效",
                        lines = automation.triggerBad,
                        modifier = Modifier.padding(horizontal = Space.l),
                    )
                }
            }
        }
    }

    if (addOpen) {
        AddScheduleDialog(
            error = scheduleError,
            onDismiss = {
                addOpen = false
                viewModel.clearScheduleError()
            },
            onConfirm = { time, instruction -> viewModel.addSchedule(time, instruction) },
        )
    }

    stopConfirm?.let { row ->
        AlertDialog(
            onDismissRequest = { stopConfirm = null },
            title = { Text("停止任务？") },
            text = {
                Text(
                    "确认停止「" + row.title + "」？已完成的步骤会保留；" +
                        "停止后可以重新发一条任务继续。",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.stop(row.id)
                    stopConfirm = null
                }) { Text("停止") }
            },
            dismissButton = {
                TextButton(onClick = { stopConfirm = null }) { Text("取消") }
            },
        )
    }

    detail?.let { d ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissDetail() },
            title = { Text("任务详情") },
            text = {
                LazyColumn(modifier = Modifier.height(360.dp)) {
                    item {
                        Column {
                            Text(
                                d.title,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                d.status,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (d.startedAt > 0L) {
                                Text(
                                    "已运行 " + TaskBoardFormat.elapsed(now - d.startedAt),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            d.error?.let {
                                Text(
                                    "错误：" + it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            val extras = buildList {
                                if (d.queued > 0) add("排队 " + d.queued + " 条")
                                d.pendingApproval?.let { add("待审批：" + it) }
                                d.pendingQuestion?.let { add("待回答：" + it) }
                            }
                            if (extras.isNotEmpty()) {
                                Text(
                                    extras.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.height(Space.m))
                            if (d.steps.isEmpty()) {
                                Text(
                                    "还没有步骤明细（任务刚开始，或实时状态已释放）。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    items(d.steps, key = { "ds:" + it.step }) { step ->
                        Column(modifier = Modifier.padding(bottom = Space.s)) {
                            Text(
                                "第 " + step.step + " 步",
                                style = MaterialTheme.typography.labelLarge,
                            )
                            if (step.tools.isNotEmpty()) {
                                Text(
                                    step.tools.joinToString("、"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (step.text.isNotBlank()) {
                                Text(
                                    step.text,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissDetail() }) { Text("关闭") }
            },
        )
    }
}

/** 3dp 进度条：清单完成度用，圆角、低对比底。 */
@Composable
private fun KaiProgressBar(progress: Float, modifier: Modifier = Modifier) {
    val safe = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .height(3.dp)
            .clip(RoundedCornerShape(Radius.pill))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(safe)
                .fillMaxHeight()
                .clip(RoundedCornerShape(Radius.pill))
                .background(KaiColors.accentAi),
        )
    }
}

/** 一行 meta：耗时 + 步数 + 排队 + 上下文占用（次要信息最多一行）。 */
private fun metaText(row: TaskBoardViewModel.TaskRow, now: Long): String {
    val parts = mutableListOf("已运行 " + TaskBoardFormat.elapsed(now - row.startAt))
    if (row.steps > 0) parts += "第 " + row.steps + " 步"
    if (row.queued > 0) parts += "排队 " + row.queued + " 条"
    row.promptTokens?.let {
        parts += "上下文 " + TaskBoardFormat.contextPercent(it, row.contextWindow) + "%"
    }
    return parts.joinToString(" · ")
}

@Composable
private fun BadLines(title: String, lines: List<String>, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        KaiBanner(level = KaiBannerLevel.Danger, text = title)
        lines.take(2).forEach { line ->
            KaiCaption(line, Modifier.padding(start = Space.s))
        }
    }
}

@Composable
private fun ScheduleCard(
    task: com.mobileagent.agent.ScheduledTask.Task,
    modifier: Modifier = Modifier,
    onCancel: () -> Unit,
) {
    KaiCard(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            KaiIconTile(icon = Icons.Default.Schedule, size = 36.dp)
            Spacer(Modifier.width(Space.m))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    com.mobileagent.agent.ScheduledTask.format(task.atMillis),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    task.instruction,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(Space.s))
            TextButton(onClick = onCancel) { Text("取消") }
        }
    }
}

@Composable
private fun TriggerCard(
    rule: com.mobileagent.agent.NotificationTrigger.Rule,
    modifier: Modifier = Modifier,
    onDelete: () -> Unit,
) {
    KaiCard(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            KaiIconTile(icon = Icons.Default.NotificationsActive, size = 36.dp)
            Spacer(Modifier.width(Space.m))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    rule.packageName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    rule.instruction,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    rule.keyword?.takeIf { it.isNotBlank() }?.let { "关键词：" + it } ?: "该应用的任意通知",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(Space.s))
            TextButton(onClick = onDelete) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun AddScheduleDialog(
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    val fmt = remember {
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
    }
    var time by remember {
        mutableStateOf(fmt.format(java.util.Date(System.currentTimeMillis() + 3_600_000L)))
    }
    var instruction by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建定时任务") },
        text = {
            Column {
                Text(
                    "到点后 KAI 会在当前对话执行这条指令（一次性，触发后自动移除）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(Space.s))
                OutlinedTextField(
                    value = time,
                    onValueChange = { time = it },
                    label = { Text("时间（yyyy-MM-dd HH:mm）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Space.s))
                OutlinedTextField(
                    value = instruction,
                    onValueChange = { instruction = it },
                    label = { Text("要执行的指令") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(time, instruction) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun TaskCard(
    row: TaskBoardViewModel.TaskRow,
    now: Long,
    modifier: Modifier = Modifier,
    onOpen: () -> Unit,
    onStop: () -> Unit,
    onDetail: () -> Unit,
) {
    val needsAttention = !row.pendingApproval.isNullOrBlank() || !row.pendingQuestion.isNullOrBlank()
    val status = when {
        row.cancelling -> KaiStatus.Off
        needsAttention -> KaiStatus.Waiting
        else -> KaiStatus.Running
    }
    val statusText = when {
        row.cancelling -> "正在停止"
        !row.pendingApproval.isNullOrBlank() -> "待你审批"
        !row.pendingQuestion.isNullOrBlank() -> "等你回答"
        row.status.isBlank() -> "运行中"
        else -> row.status
    }
    KaiCard(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = row.title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.s))
            KaiStatusPill(status = status, text = statusText)
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            text = metaText(row, now),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (needsAttention) {
            Spacer(Modifier.height(Space.s))
            Text(
                text = if (!row.pendingApproval.isNullOrBlank()) {
                    "待你审批：" + row.pendingApproval
                } else {
                    "等你回答：" + row.pendingQuestion
                },
                style = MaterialTheme.typography.bodySmall,
                color = KaiColors.warning,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (row.todosTotal > 0) {
            Spacer(Modifier.height(Space.s))
            Row(verticalAlignment = Alignment.CenterVertically) {
                KaiProgressBar(
                    progress = row.todosDone.toFloat() / row.todosTotal.toFloat(),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(Space.s))
                Text(
                    "清单 " + row.todosDone + "/" + row.todosTotal,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onDetail) {
                Text("详情", style = MaterialTheme.typography.labelLarge)
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onOpen) {
                Text(
                    if (needsAttention) "去处理" else "打开会话",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            TextButton(onClick = onStop, enabled = !row.cancelling) {
                Text(
                    "停止",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (row.cancelling) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        KaiColors.danger
                    },
                )
            }
        }
    }
}

@Composable
private fun RecentCard(
    row: TaskBoardViewModel.RecentRow,
    modifier: Modifier = Modifier,
    onRetry: () -> Unit,
    onOpen: () -> Unit,
) {
    val failed = !row.error.isNullOrBlank()
    KaiCard(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = row.title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.s))
            KaiStatusPill(
                status = if (failed) KaiStatus.Failed else KaiStatus.Success,
                text = if (failed) "失败" else "已结束",
            )
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            text = "用时 " + TaskBoardFormat.elapsed(row.endedAt - row.startedAt) +
                if (row.steps > 0) " · 共 " + row.steps + " 步" else "",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        row.error?.let {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = "失败原因：" + it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onOpen) {
                Text("打开会话", style = MaterialTheme.typography.labelLarge)
            }
            if (failed) {
                TextButton(onClick = onRetry) {
                    Text(
                        "重试",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}
