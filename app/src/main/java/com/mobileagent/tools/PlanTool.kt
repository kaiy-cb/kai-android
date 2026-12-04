package com.mobileagent.tools

import android.content.Context
import com.mobileagent.agent.CloudText
import com.mobileagent.agent.PlanStore
import com.mobileagent.agent.TaskPlan
import com.mobileagent.agent.TaskPlanner
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * `plan`：会持久化的任务计划图（比 `todo_write` 重一档）。
 *
 * 为什么需要它（2026-10-27「多代理 + 长任务编排」）：
 * - `todo_write` 只是给界面看的临时清单，进程被杀/上下文压缩后就没了；
 * - 长任务真正需要的是「目标 + 步骤 + 每步验收标准 + 证据」，而且要能随时读回来
 *   （压缩后继续、多个子代理/verifier 按同一份标准核对、用户能看到进度）。
 *
 * 动作：
 * - `create`：写一份计划（goal + 2~12 步；steps 为空且有规划器时可自动生成）；
 * - `update`：改某一步状态（pending/in_progress/done/failed）；**done 必须带 evidence**；
 * - `show`：把当前计划渲染出来（step id 也在里面，update 时用）。
 *
 * 计划存 `context.filesDir/plans/conv-<会话id>.json`（见 [PlanStore]），与工作区文件无关。
 */
class PlanTool(
    private val context: Context,
    /** 可选的规划器：create 没给 steps 时用它生成 3-8 步结构化计划（null = 只接受显式 steps）。 */
    private val planner: TaskPlanner? = null,
) : AgentTool {

    override val name = "plan"

    // 完整说明书随云端内容包下发（toolMeta.plan.description，登录后合并）；
    // 本地只留极短兜底，断网/首登时工具仍可用、只是指导变少。
    override val description =
        "Persistent task plan; a step can be done only with real evidence."

    override val parameters: JsonObject = schemaObject(
        properties = mapOf(
            "action" to prop(
                type = "string",
                description = "create / update / show.",
                enumValues = listOf("create", "update", "show"),
            ),
            "goal" to prop(
                type = "string",
                description = "create: overall goal.",
            ),
            "steps" to buildJsonObject {
                put("type", "array")
                put(
                    "description",
                    "create: 2-12 ordered steps (title required).",
                )
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("title") {
                            put("type", "string")
                            put("description", "步骤标题（动词开头，≤40 字）。")
                        }
                        putJsonObject("acceptance") {
                            put("type", "string")
                            put(
                                "description",
                                "验收标准：怎么核对这一步真的完成（看哪个文件、跑什么命令、看到什么输出）。",
                            )
                        }
                    }
                    putJsonArray("required") { add(JsonPrimitive("title")) }
                }
            },
            "id" to prop(
                type = "string",
                description = "update: step id (step-1, step-2…).",
            ),
            "status" to prop(
                type = "string",
                description = "update: new status (done requires evidence).",
                enumValues = PlanStore.ALL_STATUSES,
            ),
            "evidence" to prop(
                type = "string",
                description = "update: real evidence; required for done.",
            ),
        ),
        required = listOf("action"),
    )

    override val risk = ToolRisk.LOW

    override suspend fun execute(args: JsonObject): ToolResult {
        val action = args.str("action")?.trim()?.lowercase()
            ?: return ToolResult.error("缺少 action（create / update / show）")
        return when (action) {
            "create" -> createPlan(args)
            "update" -> updateStep(args)
            "show" -> showPlan()
            else -> ToolResult.error("未知 action「$action」：只能是 create / update / show")
        }
    }

    // ---------- create ----------

    private suspend fun createPlan(args: JsonObject): ToolResult {
        val goal = args.str("goal")?.trim().orEmpty()
        if (goal.isEmpty()) {
            return ToolResult.error("create 需要 goal（这次任务要达成的总体目标）")
        }
        val drafts = when (val parsed = parseStepDrafts(args)) {
            is StepDrafts.Failure -> return ToolResult.error(parsed.message)
            is StepDrafts.Success -> parsed.drafts
        }
        val finalDrafts = if (drafts.isNotEmpty()) {
            if (drafts.size < 2) {
                return ToolResult.error(
                    "计划至少要有 2 步（收到 ${drafts.size} 步）。单步任务不需要计划图，直接做即可",
                )
            }
            drafts
        } else {
            // 模型没给 steps：有规划器就让它生成一份结构化计划（3-8 步），没有就要求显式给。
            val planGenerator = planner
                ?: return ToolResult.error(
                    "steps 为空：请提供至少 2 步的 steps 数组（每项 {\"title\":\"…\",\"acceptance\":\"…\"}）",
                )
            val generated = planGenerator.planDetailed(goal)
            if (generated.size < 2) {
                return ToolResult.error(
                    "规划器没能生成有效计划（模型解析失败或步骤不足 2 步）；请手动给出 steps",
                )
            }
            generated.map { PlanStore.StepDraft(it.title, it.acceptance) }
        }
        if (finalDrafts.size > PlanStore.MAX_STEPS) {
            return ToolResult.error(
                "steps 太多（${finalDrafts.size} 步，最多 ${PlanStore.MAX_STEPS} 步）；请合并相近步骤",
            )
        }
        val conversationId = currentConversationId()
        val previous = PlanStore.load(context, conversationId)
        val plan = PlanStore.create(context, conversationId, goal, finalDrafts)
        val head = if (previous != null) "计划已创建（替换了该会话原有计划）" else "计划已创建"
        return ToolResult.ok(
            PlanStore.clip(
                buildString {
                    append(head).append('\n')
                    append(PlanStore.render(plan))
                    append('\n')
                    append(updateHint())
                },
            ),
        )
    }

    // ---------- update ----------

    private fun updateStep(args: JsonObject): ToolResult {
        val id = args.str("id")?.trim().orEmpty()
        if (id.isEmpty()) {
            return ToolResult.error("update 需要 id（步骤 id，见 show 输出的 step-N）")
        }
        val status = args.str("status")?.trim()?.lowercase().orEmpty()
        if (status.isEmpty()) {
            return ToolResult.error("update 需要 status（pending / in_progress / done / failed）")
        }
        if (status !in PlanStore.ALL_STATUSES) {
            return ToolResult.error("status 只能是 pending / in_progress / done / failed（收到：$status）")
        }
        val result = PlanStore.updateStep(
            context = context,
            conversationId = currentConversationId(),
            id = id,
            status = status,
            evidence = args.str("evidence"),
        )
        if (!result.ok) return ToolResult.error(result.error ?: "更新计划失败")
        val plan = result.plan ?: return ToolResult.error("更新计划失败：计划状态丢失")
        val head = buildString {
            append("步骤 ").append(id).append(" 已标记为 ").append(status)
            if (status == PlanStore.STATUS_DONE) append("（证据已记录）")
            if (plan.isFinished) {
                append("；全部步骤已结束（完成 ").append(plan.doneCount)
                if (plan.failedCount > 0) append(" / 失败 ").append(plan.failedCount)
                append("）")
            }
        }
        return ToolResult.ok(
            PlanStore.clip(
                buildString {
                    append(head).append('\n')
                    append(PlanStore.render(plan))
                    if (!plan.isFinished) append('\n').append(updateHint())
                },
            ),
        )
    }

    // ---------- show ----------

    private fun showPlan(): ToolResult {
        val plan: TaskPlan = PlanStore.load(context, currentConversationId())
            ?: return ToolResult.error("当前会话还没有计划；先用 action=create 创建（goal + 至少 2 步 steps）")
        return ToolResult.ok(PlanStore.render(plan))
    }

    // ---------- 内部 ----------

    private fun currentConversationId(): Long = RunContextHolder.conversationId ?: 0L

    private fun updateHint(): String =
        // 2026-10-28：说明正文搬云端（tool.plan.update_hint），本地只留短兜底。
        CloudText.text(
            "tool.plan.update_hint",
            "update 更新进度，done 必须带 evidence。",
        )

    private sealed class StepDrafts {
        data class Success(val drafts: List<PlanStore.StepDraft>) : StepDrafts()
        data class Failure(val message: String) : StepDrafts()
    }

    /** 解析 create.steps；空/缺省 → 空列表（交给规划器），结构非法的条目直接报错。 */
    private fun parseStepDrafts(args: JsonObject): StepDrafts {
        val element = args.raw("steps") ?: return StepDrafts.Success(emptyList())
        if (element is JsonNull) return StepDrafts.Success(emptyList())
        val array = element as? JsonArray
            ?: return StepDrafts.Failure(
                "steps 必须是数组，每项形如 {\"title\":\"…\",\"acceptance\":\"…\"}",
            )
        val drafts = ArrayList<PlanStore.StepDraft>(array.size)
        array.forEachIndexed { index, item ->
            val obj = item as? JsonObject
                ?: return StepDrafts.Failure("steps 第 ${index + 1} 项不是对象")
            val title = (obj["title"] as? JsonPrimitive)?.content?.trim().orEmpty()
            if (title.isEmpty()) {
                return StepDrafts.Failure("steps 第 ${index + 1} 项缺少 title（步骤标题）")
            }
            val acceptance = (obj["acceptance"] as? JsonPrimitive)?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
            drafts += PlanStore.StepDraft(title, acceptance)
        }
        return StepDrafts.Success(drafts)
    }
}
