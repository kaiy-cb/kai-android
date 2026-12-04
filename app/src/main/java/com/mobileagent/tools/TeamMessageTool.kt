package com.mobileagent.tools

import com.mobileagent.agent.team.TeamBoardException
import com.mobileagent.agent.team.TeamTaskBoard
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 团队信箱工具（DSH `agent-team` mailbox 的 KAI 版，MIT）。
 *
 * 用途：多代理协作时交换**明确消息**（例如"我改了 #3 的文件，验收请注意 X"）。
 * 设计取舍（与 DSH 一致）：任务变更**不会**自动发消息、也不会唤醒谁；
 * 需要对方知道时发一条明确消息，收件方用 action=list 读取。
 *
 * 按会话隔离（= 团队根），跨子代理共享；消息只追加到本地 JSONL（可回放、不落云端）。
 */
class TeamMessageTool(private val board: TeamTaskBoard) : AgentTool {

    override val name = "team_message"

    override val description =
        "团队信箱：给队友发一条明确消息（to 省略=广播），或读取最近消息。" +
            "任务状态变化不会自动通知队友；需要对方知道时用它。" +
            "action=send 需要 text（可选 from/to）；action=list 读取最近消息（可选 limit/to）。"

    override val parameters = schemaObject(
        properties = mapOf(
            "action" to prop("string", enumValues = listOf("send", "list")),
            "from" to prop("string"),
            "to" to prop("string"),
            "text" to prop("string"),
            "limit" to prop("integer"),
        ),
        required = listOf("action"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val conversationId = RunContextHolder.conversationId
            ?: return ToolResult.error("当前不在会话中，无法使用团队信箱。")
        return when (val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()) {
            "send" -> send(conversationId, args)
            "list" -> list(conversationId, args)
            null, "" -> ToolResult.error("缺少 action 参数（send / list）。")
            else -> ToolResult.error("未知 action「$action」，可用：send / list。")
        }
    }

    private suspend fun send(conversationId: Long, args: JsonObject): ToolResult {
        val text = args.str("text")?.trim()
            ?: return ToolResult.error("send 需要 text（要发给队友的内容）。")
        val from = args.str("from")?.trim()?.takeIf { it.isNotBlank() } ?: "lead"
        val to = args.str("to")?.trim()?.takeIf { it.isNotBlank() }
        return board.sendMail(conversationId, from, to, text).fold(
            onSuccess = { mail ->
                ToolResult.ok(
                    "已发送信箱消息 #${mail.id}（${mail.from}" +
                        (if (mail.to != null) " → ${mail.to}" else " 广播") + "）。",
                )
            },
            onFailure = { error ->
                val message = (error as? TeamBoardException)?.message ?: "发送失败：${error.message}"
                ToolResult.error(message)
            },
        )
    }

    private suspend fun list(conversationId: Long, args: JsonObject): ToolResult {
        val limit = (args.int("limit") ?: 20).coerceIn(1, 50)
        val to = args.str("to")?.trim()?.takeIf { it.isNotBlank() }
        val mails = board.readMail(conversationId, limit = limit, to = to)
        return ToolResult.ok(TeamBoardText.renderMailList(mails))
    }
}
