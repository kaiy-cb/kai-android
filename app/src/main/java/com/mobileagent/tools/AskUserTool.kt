package com.mobileagent.tools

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
 * ask_user 工具：Agent 遇到需要用户决策的岔路时，给出 2-4 个选项让用户点选，
 * 用户也可以自由输入其他意见（直接在输入框回复即可）。
 *
 * 典型用法：计划模式下先探索、给出计划，然后 ask_user 询问「按此计划执行 / 调整 / 取消」。
 */
@Singleton
class AskUserTool @Inject constructor(
    private val gate: QuestionGate,
) : AgentTool {

    override val name = "ask_user"
    override val description =
        "需要用户做决定时提问（2-4 个选项）。"
    override val parameters: JsonObject = schemaObject(
        properties = mapOf(
            "question" to prop("string"),
            "options" to buildJsonObject {
                put("type", "array")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("label") {
                            put("type", "string")
                            put("description", "Short option label, e.g. '按此计划执行'.")
                        }
                        putJsonObject("description") {
                            put("type", "string")
                            put("description", "One sentence explaining what this choice does.")
                        }
                    }
                    putJsonArray("required") { add(JsonPrimitive("label")) }
                }
            },
            // 2026-10-27：支持"一次整理多个问题、逐个问"。
            // 调研结论（agenticuxpatterns / agentic-ux）：结构化澄清要把 2–6 个相关未知项
            // 打包成一次会话，但**逐题呈现**，避免一次性甩一张长表单（Hick's law）。
            // 所以这里给一个数组，客户端按顺序一题一题问，答完自动下一题。
            "questions" to buildJsonObject {
            put("type", "array")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("title") {
                        put("type", "string")
                        put("description", "The question, in the user's language. One sentence.")
                    }
                    putJsonObject("multiple") {
                        put("type", "boolean")
                        put(
                            "description",
                            "true = user may pick several (e.g. 'which features?'); " +
                                "false/default = single choice (mutually exclusive).",
                        )
                    }
                    putJsonObject("default") {
                        put("type", "string")
                        put(
                            "description",
                            "Label of the recommended option. Used as the answer when the user " +
                                "skips this question, and shown as '推荐' in the UI.",
                        )
                    }
                    putJsonObject("options") {
                        put("type", "array")
                        put("description", "2-4 concrete options. Always include a sensible default first.")
                        putJsonObject("items") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("label") { put("type", "string") }
                                putJsonObject("description") { put("type", "string") }
                            }
                            putJsonArray("required") { add(JsonPrimitive("label")) }
                        }
                    }
                }
                    putJsonArray("required") { add(JsonPrimitive("title")); add(JsonPrimitive("options")) }
                }
            },
        ),
        required = emptyList(),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        // 新格式优先：questions 数组 → 逐个问（每答完一题自动弹下一题，标题带 [1/3]）
        (args["questions"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { arr ->
            // 2026-11-01 审计 P1：数组路径也必须清洗（U+FFFD/DSML），与旧单问题路径同一口径。
            val items = AskUserSanitizer.parseQuestions(arr)
            if (items.isEmpty()) return ToolResult.error("questions 里没有有效的问题")

            // 2026-10-27：改成**一次性呈现、一次性提交**。
            // 之前的实现是 forEach 逐题 ask —— 用户答完一题才弹下一题，不能回看、不能改。
            // 现在把整组问题交给卡片，用户左右切换着答，最后一次提交。
            val answer = gate.askMany(items)
            if (!answer.answered) {
                // 取消/被取代：明确告诉模型"没得到答案"，别把它当成用户同意
                return ToolResult.ok("用户没有回答：${answer.text}")
            }
            return ToolResult.ok("用户回答：\n" + answer.text)
        }

        val question = (args["question"] as? JsonPrimitive)?.content?.trim().orEmpty()
        if (question.isEmpty()) return ToolResult.error("缺少 question 或 questions 参数")

        val options = (args["options"] as? JsonArray)?.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val label = (obj["label"] as? JsonPrimitive)?.content?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            val desc = (obj["description"] as? JsonPrimitive)?.content?.trim().orEmpty()
            QuestionGate.Option(label, desc)
        }.orEmpty().take(4)

        // 模型有时把选项写成 DSML 标记塞进 question：清洗掉标记、把选项捞回来，
        // 否则用户会看到一串原始标记、而且没有可点的选项（真机 0.1.10 踩到）。
        val sanitized = AskUserSanitizer.sanitize(question, options)
        val finalQuestion = sanitized.question.takeIf { it.isNotBlank() } ?: "请选择一个选项"
        val answer = gate.ask(finalQuestion, sanitized.options)
        return ToolResult.ok("用户回答：$answer")
    }
}
