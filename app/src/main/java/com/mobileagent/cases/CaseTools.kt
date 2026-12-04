package com.mobileagent.cases

import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * 案件工作台工具（逆向/安全/开发任务的专业骨架）。
 *
 * 用法约定（写进工具描述，模型自己会照做）：
 * 1. 逆向/渗透/破解/游戏安全这类任务**先** `case_start` 建工作区；
 * 2. 每拿到一条结论/命令输出/截图/样本，`case_note` 记一条证据（带文件路径会自动算 SHA-256）；
 * 3. 结束时 `case_finish` 生成 Markdown 报告（路径直接给用户，可分享/交付）。
 */
@Singleton
class CaseTools @Inject constructor(
    private val store: CaseStore,
) {

    fun all(): List<AgentTool> = listOf(CaseStartTool(store), CaseNoteTool(store), CaseFinishTool(store))
}

private class CaseStartTool(private val store: CaseStore) : AgentTool {
    override val name = "case_start"
    override val description = "为逆向/安全/开发任务建立案件工作区（证据链 + 报告）"
    override val parameters = schemaObject(
        properties = mapOf(
            "name" to prop("string"),
            "kind" to prop("string", listOf("reverse", "security", "game", "dev", "general")),
            "target" to prop("string"),
        ),
        required = listOf("name"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val name = args.str("name")?.trim().orEmpty()
        if (name.isEmpty()) return ToolResult.error("缺少 name 参数")
        val kind = args.str("kind")?.trim()?.takeIf { it.isNotBlank() } ?: "general"
        val target = args.str("target")?.trim()?.takeIf { it.isNotBlank() }
        val meta = store.start(name, kind, target)
        val dir = store.currentDir()?.absolutePath ?: store.root().absolutePath
        return ToolResult.ok(
            "案件已建立：${meta.name}（${meta.kind}）\n" +
                "id: ${meta.id}\n目录: $dir\n" +
                "后续用 case_note 记录证据（可带文件路径，自动算 SHA-256），结束时 case_finish 生成报告。",
        )
    }
}

private class CaseNoteTool(private val store: CaseStore) : AgentTool {
    override val name = "case_note"
    override val description = "向当前案件追加一条证据（命令/发现/截图/文件哈希）"
    override val parameters = schemaObject(
        properties = mapOf(
            "title" to prop("string"),
            "detail" to prop("string"),
            "kind" to prop("string", listOf("note", "finding", "tool", "artifact", "command", "screenshot")),
            "path" to prop("string"),
        ),
        required = listOf("title"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val current = store.current() ?: return ToolResult.error(
            "当前没有案件：先调用 case_start 建工作区（逆向/安全/破解/游戏类任务都应该建）。",
        )
        val title = args.str("title")?.trim().orEmpty()
        if (title.isEmpty()) return ToolResult.error("缺少 title 参数")
        val kind = args.str("kind")?.trim()?.takeIf { it.isNotBlank() } ?: "note"
        val detail = args.str("detail").orEmpty()
        val path = args.str("path")?.trim()?.takeIf { it.isNotBlank() }
        val saved = store.append(CaseEvidence(System.currentTimeMillis(), kind, title, detail, path))
        val hashLine = saved.sha256?.let { "\nSHA-256: $it（${saved.size ?: 0} B）" } ?: ""
        return ToolResult.ok("已记录第 ${store.evidence().size} 条证据：[$kind] $title$hashLine\n案件：${current.name}（${current.id}）")
    }
}

private class CaseFinishTool(private val store: CaseStore) : AgentTool {
    override val name = "case_finish"
    override val description = "结束当前案件并生成报告（摘要+结论+风险+证据链）"
    override val parameters = schemaObject(
        properties = mapOf(
            "summary" to prop("string"),
            "conclusion" to prop("string"),
            "risk" to prop("string"),
        ),
        required = listOf("summary"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val summary = args.str("summary").orEmpty().trim()
        if (summary.isEmpty()) return ToolResult.error("缺少 summary 参数")
        val conclusion = args.str("conclusion").orEmpty()
        val risk = args.str("risk")?.trim()?.takeIf { it.isNotBlank() } ?: "未评估"
        val pair = store.finish(summary, conclusion, risk)
            ?: return ToolResult.error("当前没有案件：先 case_start，再用 case_note 记录，最后 case_finish。")
        val (file, text) = pair
        return ToolResult.ok(
            "报告已生成：${file.absolutePath}\n\n" +
                "（可直接用文件管理器打开/分享；下面是报告预览）\n\n" +
                text.take(6_000),
        )
    }
}
