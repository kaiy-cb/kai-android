package com.mobileagent.tools

import com.mobileagent.agent.CloudText
import com.mobileagent.agent.SubagentRunner
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.llm.LlmDispatcher
import com.mobileagent.llm.StreamEvent
import com.mobileagent.util.truncateMiddle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * `spawn_agent`：派一个**只读子代理**去跑调研型子任务（对齐 Claude Code 的 Task tool）。
 *
 * 为什么要有它：一个"读 10 个文件才能回答"的问题，在主循环里就是 10 轮
 * 工具消息全部堆进上下文——主对话被过程占满，又贵又容易在压缩中丢需求。
 * 子代理带**独立消息链**跑（模型、只读工具、步数上限都受限），
 * 跑完只把最终文本摘要交回来，主上下文只长一条消息。
 *
 * 安全边界：
 * - 工具白名单在**代码里**定死（见 ToolRegistry.SUBAGENT_TOOL_WHITELIST），
 *   模型就算凭空调用 run_shell 也只会收到"不允许"；写操作在子代理里不存在；
 * - 子代理的每次工具调用照样写审计账（谁在什么时候读了什么）。
 */
class SpawnAgentTool(
    private val client: LlmDispatcher,
    private val settings: SettingsRepository,
    private val appContext: android.content.Context,
    /** 只读工具子集（名字 → 工具实例），由 ToolRegistry 传入。 */
    private val readOnlyTools: Map<String, AgentTool>,
    /** P1-2：服务端执行许可（free/未授权请求会被服务端拒绝）。 */
    private val runGuard: com.mobileagent.data.repo.RunGuard,
    private val maxSteps: Int = SubagentRunner.DEFAULT_MAX_STEPS,
) : AgentTool {

    override val name = "spawn_agent"
    override val description =
        "派一个只读子代理做独立调研，只回摘要。timeout_sec 可设时间预算（60-1800 秒，" +
            "默认 600）——到点强制收尾，回收已产出的部分进展。"
    override val parameters = schemaObject(
        properties = mapOf(
            "task" to prop("string"),
            "timeout_sec" to prop("number"),
        ),
        required = listOf("task"),
    )
    override val risk = ToolRisk.LOW

    override suspend fun execute(args: JsonObject): ToolResult {
        val task = args.str("task")?.trim().orEmpty()
        if (task.isEmpty()) return ToolResult.error("缺少 task 参数：请把子代理要做的事、背景与验收标准写全")
        val routes = runCatching { settings.failoverRoutes() }.getOrDefault(emptyList())
        if (routes.isEmpty()) return ToolResult.error("尚未配置模型，无法运行子代理")

        // 2026-11-07 用户拍板：子代理**全免费** —— 服务端执行许可改成"尽力而为"：
        // 拿到就用它的编排文本与 runToken（审计/限流仍在服务端生效）；拿不到（未登录/老服务端/
        // 免费政策切换期）就本地直连跑，**不再因为"不是会员"拒绝用户**。
        val authorization = runGuard.authorize("subagent", "spawn_agent").getOrNull()

        val toolDefs = readOnlyTools.values.map { cloudToolDef(it.name, it.description, it.parameters) }
        val routeConfig = routes.first().config

        // 2026-11-04 用户拍板：子代理模型调用**改本地直连**（用户自己的 Key），不再逐步走服务端代调；
        // 但派发前的会员校验仍然必须过服务端（非会员 100% 拿不到 runToken，见上面 authorize）。
        // 这样既不受服务端波动影响，又保证"不是会员就百分百用不了"。
        val runner = SubagentRunner(
            maxSteps = maxSteps,
            callModel = { messages, tools ->
                val completed = client.streamChat(routeConfig, messages, tools)
                    .filterIsInstance<StreamEvent.Completed>()
                    .firstOrNull()
                    ?: throw IllegalStateException("本地模型没有返回结果，请检查当前渠道是否可用")
                SubagentRunner.Reply(
                    text = completed.fullText,
                    toolCalls = completed.toolCalls,
                    usage = SubagentRunner.Usage(
                        promptTokens = completed.promptTokens ?: 0,
                        completionTokens = completed.completionTokens ?: 0,
                        cachedTokens = completed.cachedTokens ?: 0,
                    ),
                )
            },
            runTool = { call -> executeReadOnly(call.name, call.arguments) },
            truncate = { truncateMiddle(it) },
        )
        // 2026-11-19 用户拍板（真实用户投诉"卡 10 分钟无动静"）：任务要设时间预算，
        // 到点强制收尾。此前这里**没有任何超时保护**——模型流卡死时 spawn_agent 无限挂起。
        val timeoutSec = SubagentRunner.clampTimeoutSec(args.int("timeout_sec")?.toDouble(), defaultSec = 600L)
        val progress = SubagentRunner.Progress()
        val outcome = withTimeoutOrNull(timeoutSec * 1000L) {
            runner.run(systemPrompt(authorization?.orchestration?.subagentSystem.orEmpty()), task, toolDefs, progress)
        } ?: SubagentRunner.forceWrapOutcome(progress, timeoutSec)
        authorization?.let { runCatching { runGuard.finish(it.runToken) } }
        return ToolResult.ok(outcome.render())
    }

    /** 子代理系统提示词：服务端下发的编排优先；其次云端内容包；最后才用极短本地兜底。 */
    private fun systemPrompt(serverPrompt: String): String {
        val server = serverPrompt.trim()
        if (server.isNotEmpty()) return server
        // 2026-11-04：正文上云（`subagent.role`，会员包），APK 里只留一句中性兜底。
        return CloudText.text(
            "subagent.role",
            "你是主 Agent 派出的只读子代理：只能读、不能改；最多 <max_steps> 步；只输出可引用的中文结论（事实/路径/行号/链接），不要寒暄。",
            "max_steps" to maxSteps,
        )
    }

    /**
     * 执行一次子代理工具调用：只放行白名单，其余明确回绝。
     * 每次调用都写审计账（与主循环同一套账本），归属到当前会话。
     */
    private suspend fun executeReadOnly(name: String, argumentsJson: String): ToolResult {
        val tool = readOnlyTools[name]
            ?: return ToolResult.error(
                "子代理不允许调用「$name」。它只有只读工具：${readOnlyTools.keys.joinToString("、")}",
            )
        val argsObj = try {
            (subagentJson.parseToJsonElement(argumentsJson.ifBlank { "{}" })) as? JsonObject
        } catch (t: Throwable) {
            null
        } ?: return ToolResult.error("工具参数不是合法 JSON 对象：${argumentsJson.take(120)}")

        val startedAt = System.currentTimeMillis()
        val result = try {
            tool.execute(argsObj)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ToolResult.error(t.message ?: t.javaClass.simpleName)
        }
        runCatching {
            com.mobileagent.util.AuditLog.record(
                context = appContext,
                toolName = name,
                argumentsJson = argumentsJson,
                ok = result.ok,
                resultPreview = result.output,
                elapsedMs = System.currentTimeMillis() - startedAt,
                conversationId = RunContextHolder.conversationId,
            )
        }
        return result
    }

    private companion object {
        val subagentJson = Json { ignoreUnknownKeys = true }
    }
}
