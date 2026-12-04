package com.mobileagent.tools

import com.mobileagent.agent.normalizeTodoStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 任务清单工具（参考 Claude Code 的 TodoWrite）：
 * 让模型把多步任务显式列出来并随时更新状态，长任务不容易跑偏，用户也能看到进度意图。
 */
class TodoTool : AgentTool {

    override val name = "todo_write"
    override val description =
        "创建或更新多步任务清单。"
    override val parameters = schemaObject(
        properties = mapOf(
            "todos" to buildJsonObject {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("text") {
                            put("type", "string")
                            put("description", "Short description of the step.")
                        }
                        putJsonObject("status") {
                            put("type", "string")
                            putJsonArray("enum") {
                                add(JsonPrimitive("pending"))
                                add(JsonPrimitive("in_progress"))
                                add(JsonPrimitive("done"))
                            }
                        }
                    }
                    putJsonArray("required") {
                        add(JsonPrimitive("text"))
                        add(JsonPrimitive("status"))
                    }
                }
            },
            // 2026-11-10 完成判定加固：删除未完成的待办必须显式确认（由 AgentLoop 的 Todo 闸门校验）。
            "confirm_delete" to buildJsonObject {
                put("type", "boolean")
                put("description", "Set true only when the user confirmed deleting unfinished todo items.")
            },
        ),
        required = listOf("todos"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val array = args["todos"] as? JsonArray
            ?: return ToolResult.error("缺少 todos 数组")
        if (array.isEmpty()) return ToolResult.error("todos 不能为空")

        val items = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val text = (obj["text"] as? JsonPrimitive)?.content?.trim().orEmpty()
            val status = normalizeTodoStatus((obj["status"] as? JsonPrimitive)?.content)
            if (text.isEmpty()) null else text to status
        }
        if (items.isEmpty()) return ToolResult.error("todos 里没有有效的条目")

        // 计划契约：同时只允许一个 in_progress（多余的降级为待办，而不是整单打回）
        val normalized = ArrayList<Pair<String, String>>(items.size)
        var inProgressIndex = -1
        items.forEachIndexed { index, item ->
            var status = item.second
            if (status == "in_progress") {
                if (inProgressIndex >= 0) status = "pending" else inProgressIndex = index
            }
            normalized += item.first to status
        }
        val demoted = items.count { it.second == "in_progress" } - normalized.count { it.second == "in_progress" }
        val rendered = normalized.joinToString("\n") { (text, status) ->
            val mark = when (status) {
                "done" -> "[x]"
                "in_progress" -> "[>]"
                else -> "[ ]"
            }
            "$mark $text"
        }
        val done = normalized.count { it.second == "done" }
        val note = buildString {
            append("任务清单已更新（$done/${normalized.size} 完成）")
            if (demoted > 0) append("；已把 $demoted 个多余的进行中步骤改回待办（同时只允许一个）")
            if (inProgressIndex > 0) {
                val unfinishedBefore = normalized.take(inProgressIndex).count { it.second != "done" }
                if (unfinishedBefore > 0) {
                    append("；注意：前面还有 $unfinishedBefore 个未完成步骤，却已开始第 ${inProgressIndex + 1} 步")
                }
            }
            if (normalized.size == 1) append("；单步任务不需要清单，建议直接执行")
        }
        return ToolResult.ok("$note\n$rendered")
    }
}
