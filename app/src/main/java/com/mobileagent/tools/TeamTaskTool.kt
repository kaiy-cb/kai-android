package com.mobileagent.tools

import com.mobileagent.agent.team.SharedTask
import com.mobileagent.agent.team.SharedTaskLogic
import com.mobileagent.agent.team.SharedTaskStatus
import com.mobileagent.agent.team.SharedTaskView
import com.mobileagent.agent.team.TeamBoardException
import com.mobileagent.agent.team.TeamTaskBoard
import com.mobileagent.tools.RunContextHolder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 团队共享任务板工具（DSH `agent-team` 的 `team_task_*` 三件套合并成单工具，MIT）。
 *
 * 为什么合并成一个工具：KAI 每步请求都带工具 schema，三个工具会让 schema 明显变大；
 * 用一个 `action` 枚举（create/list/get/update）覆盖同样能力，弱模型也只需要记一个名字。
 *
 * 语义（与 DSH 对齐，v1）：
 * - 任务有稳定 id（#1, #2…）与 revision（CAS，改前必须带 expected_revision）；
 * - `blocked_by` 形成 DAG：依赖未完成时不能 claim；
 * - 状态：pending / in_progress / completed / deleted（墓碑不显示）；
 * - `write_scopes` 只是**提示性**路径前缀（不是锁），与其它任务重叠时在列表里给警示；
 * - 任务板按会话（=团队根）持久化，**跨子代理、跨进程**都可回放（JSONL 只追加）。
 *
 * 不面向用户的内部实现（revision/JSONL 等）只出现在工具结果里给模型看，不进 UI 文案。
 */
class TeamTaskTool(private val board: TeamTaskBoard) : AgentTool {

    override val name = "team_task"

    override val description =
        "团队共享任务板（跨子代理、跨进程可回放的任务 DAG）。" +
            "action=create 建任务（可给 blocked_by 依赖与 write_scopes 写范围）；" +
            "action=list 看全部；action=get 看单个；" +
            "action=update 用 expected_revision 做 CAS 变更（update_action=claim/release/complete/reopen/delete/edit）。" +
            "多代理协作时先用它认领任务、做完标完成，避免重复劳动。"

    override val parameters = schemaObject(
        properties = mapOf(
            "action" to prop("string", enumValues = listOf("create", "list", "get", "update")),
            "id" to prop("integer"),
            "expected_revision" to prop("integer"),
            "subject" to prop("string"),
            "description" to prop("string"),
            "blocked_by" to buildJsonObject {
                put("type", "array")
                putJsonObject("items") { put("type", "integer") }
            },
            "write_scopes" to buildJsonObject {
                put("type", "array")
                putJsonObject("items") { put("type", "string") }
            },
            "owner" to prop("string"),
            "update_action" to prop(
                "string",
                enumValues = listOf("claim", "release", "complete", "reopen", "delete", "edit"),
            ),
        ),
        required = listOf("action"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val conversationId = RunContextHolder.conversationId
            ?: return ToolResult.error("当前不在会话中，无法使用团队任务板。")
        return when (val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()) {
            "create" -> create(conversationId, args)
            "list" -> list(conversationId)
            "get" -> get(conversationId, args)
            "update" -> update(conversationId, args)
            null, "" -> ToolResult.error("缺少 action 参数（create / list / get / update）。")
            else -> ToolResult.error("未知 action「$action」，可用：create / list / get / update。")
        }
    }

    private suspend fun create(conversationId: Long, args: JsonObject): ToolResult {
        val subject = args.str("subject")?.trim()
            ?: return ToolResult.error("create 需要 subject（任务标题）。")
        val request = SharedTaskLogic.CreateRequest(
            subject = subject,
            description = args.str("description").orEmpty(),
            blockedBy = intList(args, "blocked_by"),
            writeScopes = stringList(args, "write_scopes"),
        )
        return board.create(conversationId, request).fold(
            onSuccess = { task ->
                ToolResult.ok(
                    "已创建任务 #${task.id}（revision=${task.revision}，pending）。" +
                        "认领用 team_task action=update update_action=claim expected_revision=${task.revision} id=${task.id}。",
                )
            },
            onFailure = { failure(it) },
        )
    }

    private suspend fun list(conversationId: Long): ToolResult {
        val views = board.list(conversationId)
        return ToolResult.ok(TeamBoardText.renderList(views))
    }

    private suspend fun get(conversationId: Long, args: JsonObject): ToolResult {
        val id = args.int("id") ?: return ToolResult.error("get 需要 id（任务编号）。")
        val view = board.get(conversationId, id)
            ?: return ToolResult.error("任务 #$id 不存在（或已删除）。先 action=list 看现有任务。")
        return ToolResult.ok(TeamBoardText.renderTask(view))
    }

    private suspend fun update(conversationId: Long, args: JsonObject): ToolResult {
        val id = args.int("id") ?: return ToolResult.error("update 需要 id（任务编号）。")
        val expected = args.int("expected_revision")
            ?: return ToolResult.error("update 需要 expected_revision（先 get/list 看当前 revision）。")
        val rawAction = args.str("update_action")?.trim()?.lowercase()
            ?: return ToolResult.error("update 需要 update_action（claim/release/complete/reopen/delete/edit）。")
        val action = SharedTaskLogic.UpdateAction.entries.firstOrNull { it.name.equals(rawAction, true) }
            ?: return ToolResult.error("未知 update_action「$rawAction」，可用：claim/release/complete/reopen/delete/edit。")
        val request = SharedTaskLogic.UpdateRequest(
            id = id,
            expectedRevision = expected,
            action = action,
            subject = args.str("subject"),
            description = args.str("description"),
            owner = args.str("owner"),
            blockedBy = if (args.containsKey("blocked_by")) intList(args, "blocked_by") else null,
            writeScopes = if (args.containsKey("write_scopes")) stringList(args, "write_scopes") else null,
        )
        return board.update(conversationId, request).fold(
            onSuccess = { task ->
                ToolResult.ok(
                    "任务 #${task.id} → ${TeamBoardText.statusLabel(task.status)}" +
                        "（revision=${task.revision}${task.owner?.let { "，owner=$it" } ?: ""}）。",
                )
            },
            onFailure = { failure(it) },
        )
    }

    private fun failure(error: Throwable): ToolResult =
        ToolResult.error((error as? TeamBoardException)?.message ?: "团队任务板操作失败：${error.message}")

    private fun intList(args: JsonObject, key: String): List<Int> =
        (args[key] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.toIntOrNull() }
            ?: emptyList()

    private fun stringList(args: JsonObject, key: String): List<String> =
        (args[key] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            ?: emptyList()
}

/**
 * 团队任务板/信箱的**模型可读文本**（纯函数，可单测）。
 *
 * 原则：短、信息密度高、可直接行动（状态 + revision + 依赖 + 写范围冲突）；
 * 不出现 JSONL/内部字段名等实现细节（R12：只给模型看事实，UI 另有卡片）。
 */
internal object TeamBoardText {

    fun statusLabel(status: SharedTaskStatus): String = when (status) {
        SharedTaskStatus.PENDING -> "pending"
        SharedTaskStatus.IN_PROGRESS -> "in_progress"
        SharedTaskStatus.COMPLETED -> "completed"
        SharedTaskStatus.DELETED -> "deleted"
    }

    fun renderList(views: List<SharedTaskView>): String {
        if (views.isEmpty()) {
            return "团队任务板是空的。用 team_task action=create 建第一个任务（可给 blocked_by 依赖）。"
        }
        val sb = StringBuilder()
        sb.append("团队任务板（").append(views.size).append(" 个任务，未删除）：")
        views.forEach { view ->
            val task = view.task
            sb.append('\n').append('#').append(task.id).append(' ')
                .append('[').append(statusLabel(task.status)).append(']')
                .append(' ').append(task.subject.take(120))
            sb.append("  rev=").append(task.revision)
            if (view.ready) sb.append(" · ready")
            task.owner?.let { sb.append(" · owner=").append(it) }
            if (task.blockedBy.isNotEmpty()) {
                sb.append(" · 依赖 ").append(task.blockedBy.joinToString(",") { "#$it" })
            }
            view.writeScopeWarnings.forEach { warning -> sb.append("\n  ⚠ ").append(warning) }
        }
        sb.append("\n变更前先 get/list 拿当前 revision，再带 expected_revision 调 update。")
        return sb.toString()
    }

    fun renderTask(view: SharedTaskView): String {
        val task: SharedTask = view.task
        val sb = StringBuilder()
        sb.append('#').append(task.id).append(" [").append(statusLabel(task.status)).append("] ")
            .append(task.subject)
        sb.append("\nrevision=").append(task.revision)
        sb.append(" · ready=").append(view.ready)
        task.owner?.let { sb.append(" · owner=").append(it) }
        if (task.blockedBy.isNotEmpty()) {
            sb.append("\n依赖：").append(task.blockedBy.joinToString("、") { "#$it" })
        }
        if (task.writeScopes.isNotEmpty()) {
            sb.append("\n写范围：").append(task.writeScopes.joinToString("、"))
        }
        if (task.description.isNotBlank()) {
            sb.append("\n说明：").append(task.description.take(1500))
        }
        view.writeScopeWarnings.forEach { sb.append("\n⚠ ").append(it) }
        sb.append("\n可用 update_action：claim / release / complete / reopen / delete / edit。")
        return sb.toString()
    }

    fun renderMailList(mails: List<com.mobileagent.agent.team.TeamMail>): String {
        if (mails.isEmpty()) return "团队信箱是空的。"
        val sb = StringBuilder("团队信箱（最近 ").append(mails.size).append(" 条）：")
        mails.forEach { mail ->
            val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                .format(java.util.Date(mail.at))
            sb.append('\n').append('#').append(mail.id).append(' ').append(time)
                .append(' ').append(mail.from)
                .append(if (mail.to != null) "→${mail.to}" else "（广播）")
                .append("：").append(mail.text.take(600))
        }
        return sb.toString()
    }
}
