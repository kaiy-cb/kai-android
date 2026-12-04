package com.mobileagent.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.components.KaiColors
import com.mobileagent.ui.components.KaiRunningDot
import com.mobileagent.ui.theme.Radius

/**
 * 云端编译进度（2026-11-09 用户要求：聊天里要能看到上传/服务端编译进度）。
 *
 * 数据来自工具流式输出的约定标记行（UI 专用，不进模型上下文）：
 *   [cloud-progress] upload=42
 *   [cloud-progress] stage=compiling elapsed=12 tasks=27 task=:app:compileDebugKotlin
 *   [cloud-progress] stage=done
 *
 * 解析是纯函数（可单测）；渲染用 M3 线性进度条，不用渐变/发光。
 */

internal const val CLOUD_PROGRESS_PREFIX = "[cloud-progress]"

internal data class CloudProgressUi(
    /** uploading / queued / compiling / finalizing / done */
    val stage: String = "",
    val uploadPercent: Int? = null,
    val elapsedSec: Long? = null,
    val tasksDone: Int? = null,
    val lastTask: String? = null,
    /** 排队位置：前面还有几个任务（2026-11-09 队列放开到 30 后给用户可见的等待信息）。 */
    val queueAhead: Int? = null,
    /** 预计等待秒数（服务端按每个任务约 35s 估算；实际会变）。 */
    val etaSec: Long? = null,
    /** 当前步骤的可读细节（如"正在反编译 0x12E079C"；可为空）。 */
    val detail: String? = null,
    /** 分析类任务：当前第几步（1 起）/ 共几步 / 该步百分比。2026-11-20 起服务端按步骤计划上报。 */
    val step: Int? = null,
    val stepsTotal: Int? = null,
    val stepPct: Int? = null,
    /** 本次分析的完整步骤计划（阶段 id 顺序），用来显示"还剩哪些没做"。 */
    val stepsPlan: List<String> = emptyList(),
) {
    val done: Boolean get() = stage == "done"
    val upload: Boolean get() = stage == "uploading" || uploadPercent != null
}

/**
 * 分析/工作台的细粒度阶段 → 用户能看懂的一句话。
 * 服务端在 [cloud-progress] 标记里逐阶段上报（unzip/scan/decompile/…），
 * 以前 UI 只认 analyzing 一个笼统状态，用户看不到"到哪一步了"。
 */
internal val CLOUD_STAGE_LABELS: Map<String, String> = mapOf(
    "unzip" to "正在解包…",
    "unpack" to "正在解包资源…",
    "scan" to "正在扫描文件与依赖…",
    "import" to "正在导入工程…",
    "decompile" to "正在反编译…",
    "index" to "正在建立函数索引…",
    "targeted" to "正在反编译关键函数…",
    "extract" to "正在提取…",
    "parse" to "正在解析…",
    "report" to "正在生成报告…",
    "pack" to "正在打包产物…",
    "export" to "正在导出产物…",
    "building" to "正在构建…",
    "starting" to "正在启动…",
    "running" to "正在执行…",
    "inspecting" to "正在检查文件…",
    "ws_queued" to "工作台排队中…",
    "ws_starting" to "工作台启动中…",
    "ws_analyzing" to "云端分析中",
    "ws_finalizing" to "正在整理分析结果…",
    "ws_querying" to "正在查询…",
    "ws_running" to "云端处理中…",
)

internal fun cloudStageLabel(stage: String): String? = CLOUD_STAGE_LABELS[stage]

/** 取最后一条标记解析；没有标记返回 null。 */
internal fun parseCloudProgress(output: String?): CloudProgressUi? {
    val text = output.orEmpty()
    val start = text.lastIndexOf(CLOUD_PROGRESS_PREFIX)
    if (start < 0) return null
    val body = text.substring(start + CLOUD_PROGRESS_PREFIX.length)
    // 标记行内除 detail 外都必须是无空格 token；detail 允许中文/空格，放在行尾。
    val line = body.lineSequence().first().trimEnd()
    val detailIdx = line.indexOf(" detail=")
    val detail = if (detailIdx >= 0) {
        line.substring(detailIdx + " detail=".length).trim().takeIf { it.isNotBlank() }
    } else {
        null
    }
    val tokenPart = if (detailIdx >= 0) line.substring(0, detailIdx) else line
    val tokens = tokenPart
        .split(Regex("\\s+"))
        .filter { it.isNotBlank() }
    var ui = CloudProgressUi(detail = detail)
    tokens.forEach { token ->
        val kv = token.split("=", limit = 2)
        val key = kv[0]
        val value = kv.getOrNull(1).orEmpty()
        ui = when (key) {
            "upload" -> ui.copy(
                stage = "uploading",
                uploadPercent = value.toIntOrNull()?.coerceIn(0, 100),
            )
            "stage" -> ui.copy(stage = value)
            "elapsed" -> ui.copy(elapsedSec = value.toLongOrNull())
            "tasks" -> ui.copy(tasksDone = value.toIntOrNull())
            "task" -> ui.copy(lastTask = value.takeIf { it.isNotBlank() })
            "ahead" -> ui.copy(queueAhead = value.toIntOrNull()?.coerceAtLeast(0))
            "eta" -> ui.copy(etaSec = value.toLongOrNull()?.coerceAtLeast(0))
            "step" -> ui.copy(step = value.toIntOrNull()?.coerceAtLeast(1))
            "total" -> ui.copy(stepsTotal = value.toIntOrNull()?.coerceAtLeast(1))
            "pct" -> ui.copy(stepPct = value.toIntOrNull()?.coerceIn(0, 100))
            "plan" -> ui.copy(
                stepsPlan = value.split(',')
                    .map { it.trim() }
                    .filter { it.isNotBlank() && it.all { c -> c.isLetterOrDigit() || c == '_' } },
            )
            else -> ui
        }
    }
    return ui
}

/** 展示时去掉标记行/标记片段，避免用户看到内部协议。 */
internal fun stripCloudProgressLines(text: String?): String =
    text.orEmpty()
        .replace(Regex("\\[cloud-progress\\][^\\n]*\\n?"), "")
        .lines()
        .joinToString("\n")
        .trim()

/** 工具输出里是否带"云端繁忙"标记（UI 据此弹三选一：继续等/本地编译/升级会员）。 */
internal fun isCloudBusyOutput(text: String?): Boolean =
    text.orEmpty().contains("[cloud-busy]", ignoreCase = true)

/** 工具输出里最后一段可展示的普通文本（过滤掉进度标记）。 */
internal fun cloudProgressTail(output: String?): String =
    stripCloudProgressLines(output)
        .lineSequence()
        .map { it.trim() }
        .lastOrNull { it.isNotEmpty() }
        .orEmpty()

@Composable
internal fun CloudBuildProgress(
    progress: CloudProgressUi,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when {
            progress.done -> {
                Text(
                    "云端构建完成",
                    style = MaterialTheme.typography.labelSmall,
                    color = KaiColors.success,
                )
            }

            progress.upload -> {
                val percent = progress.uploadPercent ?: 0
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Cloud,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        "上传项目 $percent%",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                LinearProgressIndicator(
                    progress = { percent / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = cs.primary,
                    trackColor = cs.surfaceVariant,
                )
            }

            // 2026-11-20 用户要求："要能看到分析到哪一步、还剩哪些没做"。
            // 服务端按能力下发步骤计划（第几步/共几步/进度），这里显示步骤清单而不是无尽转圈。
            progress.step != null && progress.stepsTotal != null -> {
                val total = progress.stepsTotal.coerceAtLeast(1)
                val step = progress.step.coerceIn(1, total)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KaiRunningDot(modifier = Modifier.size(9.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        buildString {
                            append("第 ").append(step).append('/').append(total).append(" 步 · ")
                            append(cloudStageLabel(progress.stage)?.removeSuffix("…") ?: "处理中")
                            progress.elapsedSec?.let { append(" · 已 ").append(it).append("s") }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                CloudDetailLine(progress.detail)
                val fraction = (progress.stepPct
                    ?: (((step - 0.5f) / total) * 100f).toInt()).coerceIn(0, 100)
                LinearProgressIndicator(
                    progress = { fraction / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = cs.primary,
                    trackColor = cs.surfaceVariant,
                )
                CloudStepTrail(plan = progress.stepsPlan, step = step)
            }

            progress.stage == "preparing" -> {
                Text(
                    "准备编译环境…",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                IndeterminateCloudBar()
            }

            progress.stage == "analyzing" -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KaiRunningDot(modifier = Modifier.size(9.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        buildString {
                            append("云端分析中")
                            progress.elapsedSec?.let { append(" · 已 ").append(it).append("s") }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                CloudDetailLine(progress.detail)
                IndeterminateCloudBar()
            }

            progress.stage == "done_analysis" -> {
                Text(
                    "云端分析完成",
                    style = MaterialTheme.typography.labelSmall,
                    color = KaiColors.success,
                )
            }

            progress.stage == "queued" -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KaiRunningDot(modifier = Modifier.size(9.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        buildString {
                            append("云端排队中")
                            val ahead = progress.queueAhead
                            val eta = progress.etaSec ?: 0L
                            when {
                                ahead == null -> Unit
                                ahead <= 0 -> append(" · 即将开始")
                                else -> append(" · 前面 ").append(ahead).append(" 个")
                            }
                            if (eta > 0) {
                                append(" · 约 ").append(((eta + 59) / 60).coerceAtLeast(1)).append(" 分钟")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                IndeterminateCloudBar()
            }

            progress.stage == "compiling" || progress.stage == "linking" -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KaiRunningDot(modifier = Modifier.size(9.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        buildString {
                            append(if (progress.stage == "linking") "正在链接" else "云端编译中")
                            progress.elapsedSec?.let { append(" · 已 ").append(it).append("s") }
                            progress.tasksDone?.takeIf { it > 0 }?.let { append(" · ").append(it).append(" 个任务") }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                progress.lastTask?.takeIf { it.isNotBlank() }?.let { task ->
                    Text(
                        task,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = cs.onSurfaceVariant.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                CloudDetailLine(progress.detail)
                IndeterminateCloudBar()
            }

            progress.stage == "finalizing" -> {
                Text(
                    "正在打包 APK…",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                CloudDetailLine(progress.detail)
                IndeterminateCloudBar()
            }

            else -> {
                val label = cloudStageLabel(progress.stage)
                if (label != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        KaiRunningDot(modifier = Modifier.size(9.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            buildString {
                                append(label)
                                progress.elapsedSec?.let { append(" · 已 ").append(it).append("s") }
                                progress.tasksDone?.takeIf { it > 0 }
                                    ?.let { append(" · ").append(it).append(" 个步骤") }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    CloudDetailLine(progress.detail)
                    IndeterminateCloudBar()
                } else {
                    Text(
                        "云端处理中…",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                    CloudDetailLine(progress.detail)
                    IndeterminateCloudBar()
                }
            }
        }
    }
}

/**
 * 分析步骤清单（一行）：已完成哪些、接下来还有哪些。
 * 用户的原话是"不知道分析到哪、还有哪里没分析"，所以这里给的是完整计划的剩余部分。
 * 已完成/待处理用"扫描文件与依赖"这种名词短语（去掉文案里的"正在…"），读起来才通顺。
 */
@Composable
private fun CloudStepTrail(plan: List<String>, step: Int) {
    if (plan.isEmpty()) return
    val done = plan.take((step - 1).coerceIn(0, plan.size)).mapNotNull { cloudStepNoun(it) }
    val rest = plan.drop(step).mapNotNull { cloudStepNoun(it) }
    val text = buildString {
        if (done.isNotEmpty()) append("已完成 ").append(done.joinToString("、"))
        if (done.isNotEmpty() && rest.isNotEmpty()) append("　")
        if (rest.isNotEmpty()) append("接下来 ").append(rest.joinToString(" → "))
    }
    if (text.isBlank()) return
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 阶段 id → 清单里的名词短语（"正在扫描文件与依赖…" → "扫描文件与依赖"）。 */
internal fun cloudStepNoun(stage: String): String? =
    cloudStageLabel(stage)
        ?.removeSuffix("…")
        ?.removePrefix("正在")
        ?.trim()
        ?.takeIf { it.isNotBlank() }

/** 当前步骤的可读细节（一行，超长省略；没有就全不占空间）。 */
@Composable
private fun CloudDetailLine(detail: String?) {    val text = detail?.takeIf { it.isNotBlank() } ?: return
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun IndeterminateCloudBar() {
    LinearProgressIndicator(
        modifier = Modifier
            .fillMaxWidth()
            .height(3.dp)
            .clip(RoundedCornerShape(2.dp)),
        color = MaterialTheme.colorScheme.primary,
        trackColor = MaterialTheme.colorScheme.surfaceVariant,
    )
}



