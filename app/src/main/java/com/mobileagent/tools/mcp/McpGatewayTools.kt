package com.mobileagent.tools.mcp

import com.mobileagent.mcp.McpRepository
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ApprovalGate
import com.mobileagent.tools.McpEnableBridge
import com.mobileagent.tools.McpEnableResult
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * mcp_call 的风险等级（纯逻辑，可单测）：必须与内联 `mcp__server__tool` 工具同级 HIGH。
 * 锁成常量并有单测，避免以后又悄悄降回 MEDIUM 变成 MCP 审批旁路（审计 SEC-03）。
 */
internal val MCP_CALL_RISK = com.mobileagent.tools.ToolRisk.HIGH

/**
 * MCP 网关的两把钥匙。
 *
 * 为什么需要它们：工具多的 MCP 服务器（agg 184 个、mt 49 个）如果把全部参数结构内联，
 * 每轮请求要带上几万 token 的 schema。现在改成「清单常驻 + schema 按需」：
 * 模型先用 [McpListToolsTool] 看某台服务器上有哪些工具（或某个工具的完整参数结构），
 * 再用 [McpCallTool] 按名字调用 —— 调用次数不变，每轮 payload 从 229KB 降到几万字符。
 *
 * 2026-11-10：`use_tools mcp:<名字>` 由本工具注册处理器实现（见 [McpEnableBridge]）。
 * 启用只做两件事：用户确认 + 记到会话级白名单；**不连接服务器、不写全局开关**。
 * 真正访问第三方仍在 `mcp_call`（HIGH，每次单独审批）。
 */
@Singleton
class McpListToolsTool @Inject constructor(
    private val repository: McpRepository,
    private val approvalGate: ApprovalGate,
) : AgentTool {

    init {
        McpEnableBridge.handler = { name -> enableForAgent(name) }
    }

    override val name = "mcp_list_tools"

    override val description =
        "查看某个 MCP 服务器上有哪些工具，或某个工具的完整参数。服务器关闭时也能看缓存清单，" +
            "结果会标「当前关闭」。要用关闭的服务器：先 use_tools mcp:<服务器名>（会请你确认，只在本会话启用）。"

    override val parameters = schemaObject(
        properties = mapOf(
            "server" to prop("string"),
            "tool" to prop("string"),
        ),
        required = listOf("server"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val server = args.str("server")?.trim().orEmpty()
        if (server.isEmpty()) return ToolResult.error("缺少 server 参数")
        return ToolResult.ok(
            repository.describeServer(server, args.str("tool"), RunContextHolder.conversationId),
        )
    }

    /**
     * `use_tools mcp:<名字>` 的落点：会话级启用 + 用户确认。
     *
     * 安全边界：
     * - 只把服务器记进会话白名单，不修改数据库里的 `enabled`（下次启动/新会话仍是关闭）；
     * - 启用时不发起任何网络连接（清单来自本地缓存）；
     * - 之后每次 `mcp_call` 仍是 HIGH，会再次经过 ApprovalGate —— 不存在"一次确认后静默调用"。
     */
    private suspend fun enableForAgent(query: String): McpEnableResult {
        val q = query.trim()
        if (q.isEmpty()) {
            return McpEnableResult(false, "缺少服务器名。先用 mcp_list_tools 查名字。")
        }
        val server = repository.findAnyServer(q)
            ?: return McpEnableResult(
                false,
                "没有找到匹配「$q」的 MCP 服务器。已配置的服务器可先用 mcp_list_tools 查名字。",
            )
        val convId = RunContextHolder.conversationId
        if (server.enabled || repository.isSessionEnabled(server.name, convId)) {
            return McpEnableResult(
                true,
                "MCP 服务器「${server.name}」已可用；调用其工具用 mcp_call。",
                server.name,
            )
        }
        val approved = approvalGate.requestApproval(
            toolName = "use_tools",
            summary = "启用 MCP 服务器「${server.name}」",
            reason = "这是第三方服务器。启用后本轮可以查看并调用它的工具；只在本会话有效，不修改全局设置。",
            ifApproved = "只在本会话启用「${server.name}」；之后每次调用仍会单独确认。",
            ifRejected = "保持关闭，本轮不会访问这台服务器。",
            conversationId = convId,
        )
        if (!approved) {
            return McpEnableResult(false, "已取消启用 MCP 服务器「${server.name}」。")
        }
        repository.markSessionEnabled(server.name, convId)
        return McpEnableResult(
            true,
            "已在本会话启用 MCP 服务器「${server.name}」；调用其工具用 mcp_call（每次仍会单独确认）。",
            server.name,
        )
    }
}

@Singleton
class McpCallTool @Inject constructor(
    private val repository: McpRepository,
) : AgentTool {

    override val name = "mcp_call"

    override val description =
        "调用某个 MCP 服务器上的真实工具（第三方调用，每次都会请你确认）。" +
            "先 mcp_list_tools 确认服务器名与参数结构；服务器关闭时先 use_tools mcp:<名字> 启用。"

    override val parameters = schemaObject(
        properties = mapOf(
            "server" to prop("string"),
            "tool" to prop("string"),
            "arguments" to prop("object"),
        ),
        required = listOf("server", "tool"),
    )

    // 审计 SEC-03：原来这里是 MEDIUM（AUTO 档免审），而内联 mcp__server__tool 是 HIGH 必问，
    // 于是 mcp_call 成了审批旁路——模型可以先 mcp_list_tools（LOW 免审）拿到 schema，
    // 再用 mcp_call 静默调用任意第三方工具。两者必须同级。
    override val risk = MCP_CALL_RISK

    override suspend fun execute(args: JsonObject): ToolResult {
        val server = args.str("server")?.trim().orEmpty()
        val tool = args.str("tool")?.trim().orEmpty()
        if (server.isEmpty() || tool.isEmpty()) return ToolResult.error("需要 server 与 tool 两个参数")
        val payload = (args["arguments"] as? JsonObject)?.toString() ?: "{}"
        val (isError, text) = repository.callByName(server, tool, payload, RunContextHolder.conversationId)
        return if (isError) ToolResult.error(text) else ToolResult.ok(text)
    }
}
