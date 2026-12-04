package com.mobileagent.frida

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 检测点审计的纯汇总逻辑（可单测）：把 [KAI] 事件按类别统计，给出"查了什么/有没有命中"。 */
object DetectionSummary {

    data class Finding(val check: String, val hits: Int, val detail: String)

    fun fromEvents(events: List<String>): List<Finding> {
        val byCheck = LinkedHashMap<String, MutableList<String>>()
        events.forEach { line ->
            val obj = runCatching { Json.parseToJsonElement(line) as JsonObject }.getOrNull() ?: return@forEach
            val tpl = (obj["tpl"] as? JsonPrimitive)?.content ?: return@forEach
            if (!tpl.startsWith("detect-")) return@forEach
            val data = obj["data"] as? JsonObject ?: return@forEach
            val check = (data["check"] as? JsonPrimitive)?.content ?: return@forEach
            val hit = (data["hit"] as? JsonPrimitive)?.content == "true"
            val extra = (data["extra"] as? JsonPrimitive)?.content.orEmpty()
            val list = byCheck.getOrPut(check) { mutableListOf() }
            if (hit) list.add(extra.ifBlank { "命中" })
        }
        return byCheck.map { (check, hits) ->
            Finding(check = check, hits = hits.size, detail = hits.take(3).joinToString("；"))
        }
    }

    fun category(check: String): String = when {
        check.startsWith("root") -> "Root 检测"
        check.startsWith("frida") -> "Frida 检测"
        check.startsWith("emulator") -> "模拟器检测"
        check.startsWith("debug") -> "调试检测"
        check.startsWith("signature") || check.startsWith("tamper") -> "重打包/签名检测"
        else -> "其他"
    }

    fun render(findings: List<Finding>): String {
        if (findings.isEmpty()) return "检测点：未发现（可能脚本未触发，或 App 没有对应检测）"
        val sb = StringBuilder("检测点清单（命中次数）：\n")
        findings.groupBy { category(it.check) }.forEach { (cat, list) ->
            sb.appendLine("## $cat")
            list.forEach { f ->
                sb.appendLine("- ${f.check}：${f.hits} 次" + if (f.detail.isNotBlank()) "（${f.detail}）" else "")
            }
        }
        return sb.toString().trimEnd()
    }
}

/**
 * 检测点体检：先审计（App 查了什么）→ 再绕过（授权研究），结果全部进案件证据链。
 *
 * 与普通 frida_run 的区别：一次跑两个方向的模板、按类别汇总、直接产出可写进报告的清单。
 */
@Singleton
class DetectTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) {

    fun all(): List<AgentTool> = listOf(DetectionAuditTool(shell, cases))
}

private class DetectionAuditTool(
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) : AgentTool {
    override val name = "frida_detection_audit"
    override val description = "授权范围内做反检测体检（审计/绕过）。"
    override val parameters = schemaObject(
        properties = mapOf(
            "package" to prop("string", ""),
            "mode" to prop("string", "", listOf("audit", "bypass", "both")),
            "timeout_ms" to prop("integer", ""),
        ),
        required = listOf("package"),
    )

    override val risk = ToolRisk.HIGH

    override suspend fun execute(args: JsonObject): ToolResult {
        val pkg = args.str("package")?.trim() ?: return ToolResult.error("缺少 package")
        val mode = args.str("mode")?.trim()?.lowercase() ?: "both"
        if (mode !in listOf("audit", "bypass", "both")) return ToolResult.error("mode 只能是 audit/bypass/both")
        val timeout = (args["timeout_ms"]?.toString()?.toIntOrNull() ?: 20_000).coerceIn(5_000, 90_000)
        if (shell.exec("command -v frida", timeoutMs = 10_000).stdout.isBlank()) {
            return ToolResult.error("设备上没有 frida CLI（见 frida_env 的说明；也可用电脑端执行模板）。")
        }
        if (cases.current() == null) {
            cases.start("检测点体检 · $pkg", "security", pkg)
        }
        val auditTpl = FridaTemplates.byId("detect-audit")!!
        val bypassTpl = FridaTemplates.byId("detect-bypass")!!
        val tamperTpl = FridaTemplates.byId("tamper-bypass")!!
        val auditPath = cases.saveScript(auditTpl.fileName, auditTpl.script)!!
        val bypassPath = cases.saveScript(bypassTpl.fileName, bypassTpl.script)!!
        val tamperPath = cases.saveScript(tamperTpl.fileName, tamperTpl.script)!!
        val sb = StringBuilder("检测点体检：$pkg（mode=$mode）\n\n")
        var allEvents = mutableListOf<String>()

        suspend fun run(label: String, script: java.io.File): List<String> {
            val cmd = FridaCommands.spawn(pkg, script.absolutePath, device = "-H 127.0.0.1:27042")
            cases.append(CaseEvidence(System.currentTimeMillis(), "command", "frida_detection_audit: $label", cmd))
            val r = shell.exec(cmd, asRoot = false, timeoutMs = timeout.toLong())
            val out = (r.stdout + "\n" + r.stderr).trim()
            val events = FridaOutput.extract(out)
            val saved = cases.saveRaw("detect-$label-" + System.currentTimeMillis() + ".jsonl", FridaOutput.toJsonl(events))
            saved?.let {
                cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "检测点：$label（${events.size} 事件）", FridaOutput.summary(events), it.absolutePath))
            }
            sb.append("== $label ==\n")
            sb.append(out.take(1_500).ifBlank { "(无输出)" })
            sb.append("\n")
            if (out.contains("Failed to spawn") || out.contains("unable to find")) {
                sb.append("（spawn 失败：确认包名已安装、frida 服务端在跑、未被反调试拦截）\n")
            }
            return events
        }

        if (mode == "audit" || mode == "both") {
            val ev = run("audit", auditPath)
            allEvents.addAll(ev)
            sb.append("\n审计结果：\n").append(DetectionSummary.render(DetectionSummary.fromEvents(ev))).append("\n")
        }
        if (mode == "bypass" || mode == "both") {
            val ev = run("bypass", bypassPath)
            allEvents.addAll(ev)
            sb.append("\n绕过结果：\n").append(DetectionSummary.render(DetectionSummary.fromEvents(ev))).append("\n")
            sb.append("签名/重打包校验模板已备好：$tamperPath（需要时用 frida_run 执行）\n")
        }
        // 检测面矩阵 + MASVS 映射：把散点事件变成可交付的专业报告结构
        val findings = DetectionSummary.fromEvents(allEvents)
        val rows = DetectionMatrix.evaluate(findings)
        sb.append("\n").append(DetectionMatrix.render(rows)).append("\n")
        sb.append("\n结论摘要：").append(DetectionMatrix.summarize(rows)).append("\n")
        val matrixFile = cases.saveRaw("detection-matrix-" + System.currentTimeMillis() + ".md", DetectionMatrix.render(rows))
        matrixFile?.let {
            cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "检测面矩阵（MASVS）", DetectionMatrix.summarize(rows), it.absolutePath))
        }
        val reportFile = cases.saveRaw("detection-report-" + System.currentTimeMillis() + ".md", sb.toString())
        reportFile?.let {
            cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "检测点体检报告", "mode=$mode", it.absolutePath))
        }
        sb.append("\n报告草稿：${reportFile?.absolutePath ?: "(未保存)"}\n")
        sb.append("下一步：case_finish 生成正式 report.md（把结论/风险写进 summary/conclusion）。\n")
        return ToolResult.ok(sb.toString().take(10_000))
    }
}
