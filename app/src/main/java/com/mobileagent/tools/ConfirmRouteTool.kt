package com.mobileagent.tools

import com.mobileagent.agent.RouteGate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 路线确认工具：昂贵/不可逆动作前，把 2~3 条候选路线摆给用户选。
 *
 * 与 ask_user 的区别：这是"方案选择"的结构化入口，选项带代价/风险/依据；
 * 用户选完后 [RouteGate] 放行本轮昂贵动作（否则 AgentLoop 会继续拦截）。
 */
@Singleton
class ConfirmRouteTool @Inject constructor(
    private val gate: QuestionGate,
) : AgentTool {

    override val name = "confirm_route"

    override val description =
        "昂贵或不可逆操作前，让用户确认执行路线。"

    override val parameters: JsonObject = schemaObject(
        properties = mapOf(
            "goal" to prop("string"),
            "recommended" to prop("string"),
            "reason" to prop("string"),
            "options" to buildJsonObject {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("label") { put("type", "string") }
                        putJsonObject("description") { put("type", "string") }
                        putJsonObject("cost") { put("type", "string") }
                        putJsonObject("risk") { put("type", "string") }
                        putJsonObject("evidence") { put("type", "string") }
                    }
                    putJsonArray("required") {
                        add(JsonPrimitive("label"))
                    }
                }
            },
        ),
        required = listOf("goal", "recommended", "reason", "options"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val goal = (args["goal"] as? JsonPrimitive)?.content?.trim().orEmpty()
        val recommended = (args["recommended"] as? JsonPrimitive)?.content?.trim().orEmpty()
        val reason = (args["reason"] as? JsonPrimitive)?.content?.trim().orEmpty()
        if (goal.isEmpty()) return ToolResult.error("缺少 goal 参数")

        // 用户要求：定方案前先联网做参考，而不是凭模型记忆/技能文本直接选路
        RouteGate.researchError(RunContextHolder.conversationId, reason)?.let { return ToolResult.error(it) }

        val options = (args["options"] as? JsonArray)?.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val label = (obj["label"] as? JsonPrimitive)?.content?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            val parts = listOfNotNull(
                text(obj, "description"),
                text(obj, "cost")?.let { "代价：" + it },
                text(obj, "risk")?.let { "风险：" + it },
                text(obj, "evidence")?.let { "依据：" + it },
            )
            QuestionGate.Option(label, parts.joinToString(" · "))
        }.orEmpty().take(4)
        if (options.size < 2) return ToolResult.error("至少给 2 条候选路线（带 label）")

        val question = buildString {
            appendLine("路线确认：" + goal)
            if (recommended.isNotEmpty()) appendLine("推荐：" + recommended)
            if (reason.isNotEmpty()) appendLine("理由：" + reason)
        }.trim()

        val answer = gate.askForAnswer(question, options)
        // 2026-10 复审 P0-4③：只有**用户真的作答**才放行本轮的昂贵动作。
        // 任务被停止/问题被取代时 Gate 返回 answered=false——以前无条件 markConfirmed，
        // 等于"用户取消 = 自动同意"，是安全语义反转。
        if (!answer.answered) {
            return ToolResult.error(
                "路线确认未完成（用户取消了确认/未作答）：本轮昂贵动作**不会**执行。" +
                    "需要时先向用户说明要做什么、为什么必须做，再重新发起；不要绕路用别的命令实现同一动作。",
            )
        }
        RouteGate.markConfirmed()
        return ToolResult.ok("用户选择：${answer.text}")
    }

    private fun text(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
}
