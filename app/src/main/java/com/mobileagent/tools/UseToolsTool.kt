package com.mobileagent.tools

import com.mobileagent.tools.RunContextHolder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray

/**
 * 「本轮已启用的扩展工具组」状态（按会话隔离）。
 *
 * 生命周期：AgentLoop 在每轮任务开始时 [begin]，之后 `use_tools` 往里加组；
 * 每步组装 toolDefs 时读 [groups]。任务结束 [clear]，下一轮重新从核心集合开始。
 */
object ToolScopeState {

    private val state = ConcurrentHashMap<Long, MutableSet<String>>()

    private fun key(id: Long?): Long = id ?: 0L

    fun begin(conversationId: Long?) {
        state[key(conversationId)] = java.util.Collections.synchronizedSet(LinkedHashSet())
    }

    fun enable(conversationId: Long?, groups: Collection<String>): Set<String> {
        val set = state.getOrPut(key(conversationId)) {
            java.util.Collections.synchronizedSet(LinkedHashSet())
        }
        groups.forEach { set.add(it) }
        return set.toSet()
    }

    fun groups(conversationId: Long?): Set<String> =
        state[key(conversationId)]?.toSet() ?: emptySet()

    fun clear(conversationId: Long?) {
        state.remove(key(conversationId))
    }
}

/**
 * `use_tools mcp:<服务器名>` 的结果。
 *
 * 为什么需要这座桥：`ToolRegistry`（不归本次改动）只会用 `hasMembership` 构造 UseToolsTool，
 * 不注入 McpRepository/ApprovalGate；又不能在 ToolRegistry 里注册新工具。
 * 因此由**已经拿到仓库与审批门的** McpListToolsTool 在构造时把处理器注册进来，
 * 启用动作仍然走 ApprovalGate，不静默连接第三方服务器。
 */
data class McpEnableResult(
    val ok: Boolean,
    val message: String,
    val serverName: String? = null,
)

object McpEnableBridge {

    @Volatile
    var handler: (suspend (name: String) -> McpEnableResult)? = null

    suspend fun enable(name: String): McpEnableResult {
        val h = handler
            ?: return McpEnableResult(false, "MCP 启用通道未就绪（重启 App 后再试）。")
        return runCatching { h(name) }.getOrElse { e ->
            McpEnableResult(false, "启用 MCP 服务器失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }
}

/**
 * 按需加载扩展工具。
 *
 * 背景：每轮把 70 个工具的说明都给模型，光 schema 就 2 万 token，而且弱模型会选错。
 * 现在默认只给 20 个核心工具；需要逆向/构建/浏览器/终端/子代理时，先调这个工具启用。
 *
 * 设计要点：
 * - 返回值必须明确告诉模型"现在能用了什么"，否则它下一步还会犹豫要不要再启用；
 * - 已启用/未知组要给出可执行的纠正信息，而不是一句"失败"；
 * - 不改变权限与审批：启用只是"让模型看见"，该审批的照样审批；
 * - 2026-10-28 会员体系：subagent 组是**专家档 + 会员**双条件，缺一个都要明确拒绝
 *   （只在目录里藏起来不够——模型会"嘴硬说能开"）。
 * - 2026-11-10：支持 `mcp:<服务器名>` 启用第三方 MCP（会话级 + 用户确认，不写全局开关）。
 *
 * @param hasMembership 会员权益是否可用（默认 true 仅兼容单测/无账号调试；生产由 ToolRegistry 注入）。
 */
class UseToolsTool(
    private val hasMembership: () -> Boolean = { true },
) : AgentTool {

    override val name = "use_tools"
    override val description =
        "按任务启用扩展工具组（同一轮有效）。按任务挑：reverse=APK/SO/脱壳/Frida/内存/协议；" +
            "build=构建打包；browser=网页；verify=交付验收；code=仓库 git；terminal=持久终端；" +
            "subagent=并行调研；mcp=第三方工具（写 mcp:<服务器名>，会先请你确认）。先 list 查看全部。"
    override val parameters = schemaObject(
        properties = mapOf(
            "group" to prop("string", "组名，多个用逗号分隔；mcp:<服务器名> 启用某个 MCP；list 查看全部"),
        ),
        required = listOf("group"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val raw = (args["group"] as? JsonPrimitive)?.content?.trim().orEmpty()
        // 兼容数组写法
        val tokens = runCatching {
            args["group"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.content }
        }.getOrNull() ?: raw.split(',', '，', ' ')

        val cleaned = tokens.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ToolResult.error("缺少 group 参数。可传 list 查看全部组。")

        if (cleaned.any { it.equals("list", true) || it == "全部" }) {
            return ToolResult.ok(
                ToolCatalog.catalogText(
                    // 2026-11-07 用户拍板：子代理不再收费，能力目录只看"档位是否开放子代理"。
                    includeSubagent = AgentRunLevelHolder.subagentAllowed(RunContextHolder.conversationId),
                ),
            )
        }

        val convId = RunContextHolder.conversationId
        val resolvedAll = LinkedHashSet<String>()
        val unknown = ArrayList<String>()
        val mcpEnabled = LinkedHashSet<String>()
        val mcpDone = ArrayList<String>()
        val mcpErrors = ArrayList<String>()
        cleaned.forEach { token ->
            if (token.startsWith("mcp:", ignoreCase = true)) {
                val serverName = token.substringAfter(':').trim()
                if (serverName.isEmpty()) {
                    unknown.add(token)
                    return@forEach
                }
                val result = McpEnableBridge.enable(serverName)
                if (result.ok) {
                    mcpDone.add(result.message)
                    mcpEnabled.add("mcp:" + (result.serverName ?: serverName))
                } else {
                    mcpErrors.add(result.message)
                }
                return@forEach
            }
            if (token.equals("mcp", ignoreCase = true)) {
                mcpErrors.add("要启用 MCP 服务器请写 mcp:<服务器名>（名字可先 mcp_list_tools 查）。")
                return@forEach
            }
            val group = ToolCatalog.resolveGroup(token)
            if (group != null) resolvedAll.add(group) else unknown.add(token)
        }
        // 2026-11-07 用户拍板：子代理**免费**，只剩"档位/域"这一能力边界（日常/快速/标准不开放）。
        // 只在暴露层隐藏不够——模型会"嘴硬说可以开"，这里明确拒绝并说清怎么切档。
        val asksSubagent = "subagent" in resolvedAll
        val subagentDenied = asksSubagent && !AgentRunLevelHolder.subagentAllowed(convId)
        if (subagentDenied) resolvedAll.remove("subagent")
        if (resolvedAll.isEmpty() && mcpDone.isEmpty() && mcpErrors.isEmpty()) {
            return ToolResult.error(
                if (subagentDenied) {
                    AgentRunLevelHolder.SUBAGENT_LOCKED_MESSAGE
                } else {
                    "没有匹配的工具组：${unknown.joinToString("、")}。\n" +
                        ToolCatalog.catalogText(includeSubagent = false)
                },
            )
        }
        if (resolvedAll.isEmpty() && mcpDone.isEmpty()) {
            return ToolResult.error(mcpErrors.joinToString("\n"))
        }
        val resolved = resolvedAll

        val now = if (resolved.isEmpty()) {
            ToolScopeState.groups(convId)
        } else {
            ToolScopeState.enable(convId, resolved)
        }
        val tools = resolved.flatMap { ToolCatalog.GROUPS[it].orEmpty() }.distinct().sorted()
        return ToolResult.ok(
            buildString {
                append("已启用：")
                append(
                    (resolved.toList() + mcpEnabled)
                        .joinToString("、")
                        .ifEmpty { "（仅 MCP）" },
                )
                append("。本轮后续步骤可直接调用这些工具")
                if (tools.isNotEmpty()) {
                    append("（共 ${tools.size} 个）：")
                    append(tools.joinToString("、"))
                } else {
                    append("：MCP 工具不直接进本轮 schema，用 mcp_call(server=…, tool=…) 调用。")
                }
                mcpDone.forEach { append("\nMCP：").append(it) }
                if (mcpErrors.isNotEmpty()) append("\nMCP 未启用：").append(mcpErrors.joinToString("；"))
                if (unknown.isNotEmpty()) {
                    append("\n未识别（已忽略）：").append(unknown.joinToString("、"))
                }
                append("\n当前已启用组：").append(now.joinToString("、").ifEmpty { "（仅核心）" })
            },
        )
    }
}
