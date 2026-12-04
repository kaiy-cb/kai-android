package com.mobileagent.ui.chat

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 「本轮改了哪些文件」—— 一条可以直接看见的变更摘要（对齐 Codex / Claude Code 的文件变更行）。
 *
 * 为什么需要：文件工具的输出里**本来就有** diff 与 `+N/-M` 统计
 * （`ShellTools.writeWithDiff` / `ApplyPatchTool.formatOutput`），
 * 但它们全被塞在「工具调用组」里，而调用组一旦超过 1 个调用就折叠成一行摘要、
 * 结束后还会自动收起 —— 用户实际看到的就是「一坨：调用组 12 个工具」，
 * 完全不知道改了哪些文件。这不是数据缺失，是**呈现层没把结论端出来**。
 *
 * 这里只做纯解析（[FileChangeDigest]）+ 一条紧凑的展示（[FileChangesStrip]），
 * 不改变任何工具行为、不影响模型上下文（因此**不花 token**）。
 */
internal enum class FileChangeAction {
    CREATE,
    MODIFY,
    DELETE,
    UNKNOWN,
}

/** 一条文件变更：路径 + 动作 + 增删行数（拿不到行数时为 0）+ 原始工具输出（用于展开看 diff）。 */
internal data class FileChangeRow(
    val path: String,
    val action: FileChangeAction,
    val added: Int = 0,
    val removed: Int = 0,
    /** 展开看到的细节（工具原始输出，可能含 ```diff 块）；为空表示没有细节可看。 */
    val detail: String = "",
    /** 同一路径被改过多次时，合并后的次数（≥1）。 */
    val times: Int = 1,
)

internal object FileChangeDigest {

    /** 会写文件的工具（与 EvidenceGate.MUTATING_TOOLS / AgentLoop.FILE_MUTATING_TOOLS 保持同一套口径）。 */
    val WRITE_TOOLS: Set<String> = setOf("write_file", "edit_file", "apply_patch", "apply_draft")

    private val json = Json { ignoreUnknownKeys = true }

    private val NEW_FILE = Regex("""新文件：\+(\d+)\s*行""")
    private val CHANGED_FILE = Regex("""改动：\+(\d+)\s*行\s*/\s*-(\d+)\s*行""")
    /** apply_patch 的逐文件行：`M /path/a.kt (+3 -1)`。 */
    private val PATCH_ROW = Regex("""^([AMD])\s+(.+?)\s+\(\+(\d+)\s+-(\d+)\)\s*$""")
    /** apply_draft 的逐文件行：`  /path/a.kt（1234 字节）`。 */
    private val DRAFT_ROW = Regex("""^\s+(.+?)（(\d+)\s*字节）\s*$""")

    /**
     * 把一条助手消息里的写文件工具聚合成「文件变更行」。
     *
     * - 只算**成功**的调用（失败/运行中/被拦截的不算改动）；
     * - 同一路径出现多次 → 合并成一条（行数取最后一次，times 累加）；
     * - 返回顺序 = 首次出现顺序（保持时间感）。
     */
    fun rows(tools: List<ToolCard>): List<FileChangeRow> {
        val out = ArrayList<FileChangeRow>()
        val indexOfPath = HashMap<String, Int>()
        tools.forEach { card ->
            if (card.name !in WRITE_TOOLS) return@forEach
            if (card.status != ToolStatus.OK) return@forEach
            val output = card.output ?: return@forEach
            val parsed = parseOne(card.name, card.args, output)
            parsed.forEach { row ->
                val existing = indexOfPath[row.path]
                if (existing == null) {
                    indexOfPath[row.path] = out.size
                    out += row
                } else {
                    val old = out[existing]
                    out[existing] = row.copy(times = old.times + 1)
                }
            }
        }
        return out
    }

    private fun parseOne(name: String, args: String, output: String): List<FileChangeRow> = when (name) {
        "write_file", "edit_file" -> {
            val path = argPath(args) ?: return emptyList()
            val newMatch = NEW_FILE.find(output)
            if (newMatch != null) {
                listOf(
                    FileChangeRow(
                        path = path,
                        action = FileChangeAction.CREATE,
                        added = newMatch.groupValues[1].toIntOrNull() ?: 0,
                        detail = output,
                    ),
                )
            } else {
                val changed = CHANGED_FILE.find(output)
                listOf(
                    FileChangeRow(
                        path = path,
                        action = FileChangeAction.MODIFY,
                        added = changed?.groupValues?.get(1)?.toIntOrNull() ?: 0,
                        removed = changed?.groupValues?.get(2)?.toIntOrNull() ?: 0,
                        detail = output,
                    ),
                )
            }
        }

        "apply_patch" -> {
            val rows = ArrayList<FileChangeRow>()
            output.lineSequence().forEach { line ->
                val m = PATCH_ROW.find(line) ?: return@forEach
                rows += FileChangeRow(
                    path = m.groupValues[2],
                    action = when (m.groupValues[1]) {
                        "A" -> FileChangeAction.CREATE
                        "D" -> FileChangeAction.DELETE
                        else -> FileChangeAction.MODIFY
                    },
                    added = m.groupValues[3].toIntOrNull() ?: 0,
                    removed = m.groupValues[4].toIntOrNull() ?: 0,
                    detail = output,
                )
            }
            rows
        }

        "apply_draft" -> run {
            val rows = ArrayList<FileChangeRow>()
            output.lineSequence().forEach { line ->
                val m = DRAFT_ROW.find(line) ?: return@forEach
                rows += FileChangeRow(path = m.groupValues[1].trim(), action = FileChangeAction.UNKNOWN)
            }
            // 输出里没有逐文件统计时退回参数里的目标路径（至少让用户看到"改了哪个文件"）
            if (rows.isNotEmpty()) {
                rows
            } else {
                argPathList(args, "files", "target_path")
                    .map { FileChangeRow(it, FileChangeAction.UNKNOWN) }
            }
        }

        else -> emptyList()
    }

    /** 从工具参数 JSON 里取 `path`（write_file / edit_file）。解析失败返回 null，绝不抛。 */
    internal fun argPath(argsJson: String): String? = runCatching {
        val obj = json.parseToJsonElement(argsJson) as? JsonObject ?: return@runCatching null
        (obj["path"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** 从工具参数 JSON 里取数组字段的某个子键（apply_draft 的 files[].target_path）。 */
    internal fun argPathList(argsJson: String, arrayKey: String, fieldKey: String): List<String> = runCatching {
        val obj = json.parseToJsonElement(argsJson) as? JsonObject ?: return@runCatching emptyList()
        val array = obj[arrayKey] as? JsonArray ?: return emptyList()
        array.mapNotNull { (it as? JsonObject)?.let { o -> (o[fieldKey] as? JsonPrimitive)?.content } }
            .filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    /** 顶部摘要：「本轮改动 3 个文件 · +37 −8」。 */
    fun summary(rows: List<FileChangeRow>): String {
        if (rows.isEmpty()) return ""
        val added = rows.sumOf { it.added }
        val removed = rows.sumOf { it.removed }
        val created = rows.count { it.action == FileChangeAction.CREATE }
        val head = when {
            created == rows.size -> "新建 ${rows.size} 个文件"
            created > 0 -> "改动 ${rows.size} 个文件（新建 $created）"
            else -> "改动 ${rows.size} 个文件"
        }
        return if (added == 0 && removed == 0) head else "$head · +$added −$removed"
    }

    /**
     * 窄屏显示用的短路径：保留最后两段（`…/src/main/AgentLoop.kt`）。
     * 路径本身不丢 —— 展开看详情时给完整路径。
     */
    fun shortName(path: String, maxLen: Int = 42): String {
        val trimmed = path.trimEnd('/')
        if (trimmed.isEmpty()) return path
        val parts = trimmed.split('/').filter { it.isNotEmpty() }
        val tail = when {
            parts.size >= 2 -> parts.takeLast(2).joinToString("/")
            parts.size == 1 -> parts[0]
            else -> trimmed
        }
        return if (tail.length <= maxLen) tail else "…" + tail.takeLast(maxLen - 1)
    }

    /** 行数徽标：`+12 −3`（都为 0 时返回空，调用方不显示）。 */
    fun statLabel(row: FileChangeRow): String {
        val sb = StringBuilder()
        if (row.added > 0) sb.append('+').append(row.added)
        if (row.removed > 0) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append('−').append(row.removed)
        }
        return sb.toString()
    }

    /** 动作徽标（新建/修改/删除/未知）。 */
    fun actionLabel(action: FileChangeAction): String = when (action) {
        FileChangeAction.CREATE -> "新建"
        FileChangeAction.MODIFY -> "修改"
        FileChangeAction.DELETE -> "删除"
        FileChangeAction.UNKNOWN -> "写入"
    }
}

/**
 * 助手消息里的「文件变更」条：默认收起成一行，点开逐文件列出，点某一行看 diff。
 *
 * 放在思考卡之后、工具调用组之前 —— 工具组会因为"多个调用"被折叠，
 * 而文件改动是**结论**，必须一眼可见（这正是用户反馈"看不到改了哪些文件"的根因）。
 */
@Composable
internal fun FileChangesStrip(tools: List<com.mobileagent.agent.ToolCard>) {
    val rows = remember(tools) { FileChangeDigest.rows(tools) }
    if (rows.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    var diffOf by remember { mutableStateOf<FileChangeRow?>(null) }
    val summary = remember(rows) { FileChangeDigest.summary(rows) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                RoundedCornerShape(10.dp),
            )
            .clickable { expanded = !expanded }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.Description,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                summary,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (expanded) "收起" else "展开",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            rows.forEach { row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { diffOf = row }
                        .padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        FileChangeDigest.actionLabel(row.action),
                        style = MaterialTheme.typography.labelSmall,
                        color = when (row.action) {
                            FileChangeAction.CREATE -> Color(0xFF2E7D32)
                            FileChangeAction.DELETE -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        FileChangeDigest.shortName(row.path),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (row.times > 1) {
                        Text(
                            "×${row.times}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    val stat = FileChangeDigest.statLabel(row)
                    if (stat.isNotEmpty()) {
                        Text(
                            stat,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }

    diffOf?.let { row ->
        FileChangeDiffDialog(row = row, onDismiss = { diffOf = null })
    }
}

/** 单个文件的变更详情：完整路径 + 工具原始输出里的 diff 块（+/- 染色）。 */
@Composable
private fun FileChangeDiffDialog(row: FileChangeRow, onDismiss: () -> Unit) {
    val lines = remember(row) { diffLinesOf(row.detail) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(
                    FileChangeDigest.actionLabel(row.action) + "文件",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    row.path,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            if (lines.isEmpty()) {
                Text("这次写入没有可展示的逐行 diff（新文件或文件过大时不生成）。")
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    items(lines.size) { i ->
                        val line = lines[i]
                        Text(
                            line,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            color = when {
                                line.startsWith("+") && !line.startsWith("+++") -> Color(0xFF2E7D32)
                                line.startsWith("-") && !line.startsWith("---") -> Color(0xFFC62828)
                                line.startsWith("@@") -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

/** 从工具输出里抠出 ```diff 块的内容；没有就算了（新文件没有 diff 是正常的）。 */
internal fun diffLinesOf(output: String): List<String> {
    if (output.isEmpty()) return emptyList()
    val start = output.indexOf("```diff")
    if (start < 0) return emptyList()
    val body = output.substring(start + "```diff".length)
    val end = body.indexOf("```")
    val text = if (end >= 0) body.substring(0, end) else body
    return text.lines().dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
}

/** 供 UI 之外的调用方（例如未来的"本轮改动"面板）复用的紧凑签名。 */
internal fun FileChangeRow.signature(): String = "${path}|${action}|$added|$removed|$times"
