package com.mobileagent.ui.chat

import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 一个子代理任务在界面上的摘要（从工具卡的流式过程 / 最终报告里解析出来）。 */
data class SubagentTaskDigest(
    val index: Int,
    val title: String,
    val status: ToolStatus,
    val lines: List<String>,
)

/**
 * 子代理过程解析（纯逻辑，可单测）。
 *
 * 数据源就是 `spawn_agents` 工具卡里的文本：
 * - 运行中：工具卡流式追加 `▶ [子代理1] 标题` / `[子代理1] 调用 read_file …` / `[子代理1] 完成…`；
 * - 结束后：工具卡内容是最终汇总报告（`## 任务 1：标题【完成】` + 摘要 + <details> 对话记录）。
 *
 * 用户要求：像桌面 Agent 一样能「跳进子代理的会话看它干了什么」——这里把两段格式统一解析成
 * 每个子任务的可读记录，聊天页顶部常驻一个子代理条，点开即可看。
 */
object SubagentDigest {

    private val streamHead = Regex("""^▶\s*\[子代理(\d+)\]\s*(.*)$""")
    private val streamLine = Regex("""^\[子代理(\d+)\]\s*(.*)$""")
    private val reportHead = Regex("""^##\s*(?:任务|智能体)\s*(\d+)(?:（[^）]*）)?：(.+?)(【(完成|失败)】)?$""")

    fun fromToolCards(cards: List<ToolCard>): List<SubagentTaskDigest> {
        val spawnCards = cards.filter { it.name == "spawn_agents" || it.name == "spawn_agent" }
        if (spawnCards.isEmpty()) return emptyList()
        val merged = LinkedHashMap<Int, MutableTask>()
        spawnCards.forEach { card ->
            // 2026-10-28 用户真机反馈：界面上显示"任务1/任务2"，看不出子代理在干什么。
            // 流式首行可能没被卡片输出保留，最可靠的标题来源是工具调用参数里的 tasks[].title/task。
            val argTitles = titlesFromArgs(card.args)
            parse(card.output.orEmpty(), card.status).forEach { task ->
                val fallback = argTitles[task.index]
                val needsTitle = task.title.isBlank() || Regex("^任务\\s*\\d+$").matches(task.title)
                val title = if (needsTitle) fallback ?: task.title else task.title
                val prev = merged[task.index]
                if (prev == null) {
                    merged[task.index] = MutableTask(task.index, title, task.status, task.lines.toMutableList())
                } else {
                    // 保留较长标题 / 更新的状态 / 追加行（同名同序号来自同一次运行）
                    val better = if (title.isBlank()) prev.title else title
                    prev.title = if (prev.title.isBlank() || Regex("^任务\\s*\\d+$").matches(prev.title)) better else prev.title
                    prev.status = task.status
                    task.lines.forEach { line ->
                        if (prev.lines.none { it == line }) prev.lines.add(line)
                    }
                }
            }
        }
        return merged.values.map { SubagentTaskDigest(it.index, it.title, it.status, it.lines.toList()) }
    }

    /** 从 `spawn_agents` 的参数 JSON 里取每个任务的可读标题（1-based index）。 */
    internal fun titlesFromArgs(args: String): Map<Int, String> {
        if (args.isBlank()) return emptyMap()
        return runCatching {
            val obj = Json.parseToJsonElement(args) as JsonObject
            val tasks = obj["tasks"] as? JsonArray ?: return emptyMap()
            buildMap {
                tasks.forEachIndexed { i, element ->
                    val task = element as? JsonObject ?: return@forEachIndexed
                    val rawTitle = (task["title"] as? JsonPrimitive)?.content?.trim().orEmpty()
                    val body = (task["task"] as? JsonPrimitive)?.content?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                    val fromBody = if (body.length <= 28) body else body.take(28) + "…"
                    val title = when {
                        rawTitle.isBlank() -> fromBody
                        Regex("^任务\\s*\\d+$").matches(rawTitle) -> fromBody
                        else -> rawTitle
                    }
                    if (title.isNotBlank()) put(i + 1, title)
                }
            }
        }.getOrDefault(emptyMap())
    }

    /** 解析一张工具卡的文本（流式或最终报告两种格式都支持；两者同时存在时合并）。 */
    fun parse(output: String, cardStatus: ToolStatus): List<SubagentTaskDigest> {
        if (output.isBlank()) return emptyList()
        val lines = output.lines().map { it.trimEnd() }
        val streaming = parseStreaming(lines, cardStatus)
        val report = parseReport(lines, cardStatus)
        if (streaming.isEmpty() && report.isEmpty()) return emptyList()
        if (streaming.isEmpty()) return report
        if (report.isEmpty()) return streaming
        // 结束后卡片内容换成汇总报告，但 <details> 里仍可能有 [子代理N] 行——合并两边，
        // 以报告的状态/标题为准，过程行去重后按顺序拼接。
        val merged = LinkedHashMap<Int, SubagentTaskDigest>()
        (streaming + report).forEach { task ->
            val prev = merged[task.index]
            merged[task.index] = if (prev == null) {
                task
            } else {
                val reportWins = task.status != ToolStatus.RUNNING
                SubagentTaskDigest(
                    index = task.index,
                    title = if (task.status != ToolStatus.RUNNING) task.title else prev.title,
                    status = if (reportWins) task.status else prev.status,
                    lines = (prev.lines + task.lines).distinct(),
                )
            }
        }
        return merged.values.toList()
    }

    private fun parseStreaming(lines: List<String>, cardStatus: ToolStatus): List<SubagentTaskDigest> {
        val tasks = LinkedHashMap<Int, MutableTask>()
        var sawStream = false
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val head = streamHead.find(line)
            if (head != null) {
                sawStream = true
                val index = head.groupValues[1].toIntOrNull() ?: continue
                val title = head.groupValues[2].trim()
                val t = tasks.getOrPut(index) { MutableTask(index, title, cardStatus, mutableListOf()) }
                if (title.isNotBlank()) t.title = title
                continue
            }
            val body = streamLine.find(line) ?: continue
            sawStream = true
            val index = body.groupValues[1].toIntOrNull() ?: continue
            val text = body.groupValues[2].trim()
            val t = tasks.getOrPut(index) { MutableTask(index, "任务$index", cardStatus, mutableListOf()) }
            if (text.isNotEmpty()) t.lines.add(text)
            when {
                // 只有任务级终点才改状态；单次工具失败（"工具失败：…"）不代表子代理失败
                text.startsWith("完成（") -> t.status = ToolStatus.OK
                text.startsWith("子代理失败") -> t.status = ToolStatus.FAILED
            }
        }
        if (!sawStream) return emptyList()
        return tasks.values
            .filter { it.lines.isNotEmpty() || it.title.isNotBlank() }
            .map { SubagentTaskDigest(it.index, it.title, it.status, it.lines.toList()) }
    }

    private fun parseReport(lines: List<String>, cardStatus: ToolStatus): List<SubagentTaskDigest> {
        val tasks = LinkedHashMap<Int, MutableTask>()
        var current: MutableTask? = null
        var inDetails = false
        var sawReport = false
        for (raw in lines) {
            val line = raw.trim()
            val head = reportHead.find(line)
            if (head != null) {
                sawReport = true
                inDetails = false
                val index = head.groupValues[1].toIntOrNull() ?: continue
                val title = head.groupValues[2].trim()
                val st = when {
                    head.groupValues[4] == "完成" -> ToolStatus.OK
                    head.groupValues[4] == "失败" -> ToolStatus.FAILED
                    cardStatus == ToolStatus.RUNNING -> ToolStatus.RUNNING
                    else -> cardStatus
                }
                current = MutableTask(index, title, st, mutableListOf())
                tasks[index] = current
                continue
            }
            val task = current ?: continue
            when {
                line.startsWith("子代理并行完成") ||
                    line.startsWith("智能体团队") ||
                    line.startsWith("智能体并行完成") -> Unit
                line.startsWith("<details") || line.startsWith("<summary") -> {
                    inDetails = true
                }
                line.startsWith("</details") -> inDetails = false
                line.startsWith("## ") -> Unit
                line.isNotEmpty() -> {
                    // 摘要和对话记录都收进来（用户点开就是为了看过程）
                    if (line.length <= 800) task.lines.add(line)
                }
            }
            if (inDetails && line.endsWith("</summary>")) Unit
        }
        if (!sawReport) return emptyList()
        return tasks.values.map { SubagentTaskDigest(it.index, it.title, it.status, it.lines.toList()) }
    }

    private class MutableTask(
        val index: Int,
        var title: String,
        var status: ToolStatus,
        val lines: MutableList<String>,
    )
}
