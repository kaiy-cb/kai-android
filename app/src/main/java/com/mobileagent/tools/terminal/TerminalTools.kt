package com.mobileagent.tools.terminal

import android.content.Context
import com.mobileagent.terminal.TerminalProtocol
import com.mobileagent.terminal.TerminalSessions
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.bool
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * 持久终端工具（对标 AiCode/Eta 的终端能力）。
 *
 * 与 `run_shell` 分工：
 * - 一次性命令（ls/下载/装包）→ 继续用 `run_shell`（有 CommandRisk 审批链）；
 * - 需要**保持状态**的活（cd/虚拟环境/后台服务/交互式程序）→ `terminal_open` + `terminal_run`。
 *
 * 风险：终端会话是常驻进程，命令的后果可能跨多条命令累积，所以 run/input 定为 HIGH 风险，
 * 逐次询问档会弹审批；自动审核档（AUTO）对 HIGH 仍会问（与现有审批体系一致）。
 */
@Singleton
class TerminalTools @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    fun all(): List<AgentTool> = listOf(
        OpenTool(),
        RunTool(),
        InputTool(),
        ReadTool(),
        ListTool(),
        CloseTool(),
    )

    /** 终端默认目录：用户工作区优先，否则 KAI/workspace。 */
    private fun defaultCwd(): String =
        WorkspaceHolder.workspace ?: KaiHome.sessionPath(context, RunContextHolder.conversationId)

    private suspend fun sessionOrCreate(id: Long?): TerminalSessions.Session? {
        TerminalSessions.get(id)?.let { return it }
        TerminalSessions.list().lastOrNull()?.let { return TerminalSessions.get(it.id) }
        return runCatching {
            TerminalSessions.create(context, defaultCwd(), preferRoot = true)
        }.getOrNull()
    }

    private suspend fun ensureUi(id: Long) {
        // 2026-10-30 用户反馈：AI 用终端工具时，终端页会突然跳到前台打断聊天。
        // 终端只是执行通道，不需要界面；界面由用户从入口自己打开（[TerminalSessions.launchUi] 保留）。
    }

    inner class OpenTool : AgentTool {
        override val name = "terminal_open"
        override val description =
            "打开一个持久终端会话。"
        override val parameters = schemaObject(
            properties = mapOf(
                "cwd" to prop("string"),
                "root" to prop("boolean"),
            ),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val cwd = args.str("cwd")?.trim()?.takeIf { it.isNotBlank() } ?: defaultCwd()
            val preferRoot = args.bool("root") ?: true
            val session = runCatching {
                TerminalSessions.create(context, cwd, preferRoot)
            }.getOrNull()
                ?: return ToolResult.error("无法创建终端会话（shell 启动失败）。")
            ensureUi(session.id)
            return ToolResult.ok(
                "已打开持久终端：${session.name}（id=${session.id}，" +
                    (if (session.root) "root" else "普通用户") + "，工作目录：${session.cwd}）。\n" +
                    "后续用 terminal_run 执行命令；cd/export 会保留；后台任务可用 terminal_read 续读。",
            )
        }
    }

    inner class RunTool : AgentTool {
        override val name = "terminal_run"
        override val description =
            "在持久终端里执行命令并等待结果。"
        override val parameters = schemaObject(
            properties = mapOf(
                "command" to prop("string"),
                "session_id" to prop("integer"),
                "timeout_ms" to prop("integer"),
            ),
            required = listOf("command"),
        )
        override val risk = ToolRisk.HIGH

        override suspend fun execute(args: JsonObject): ToolResult {
            val command = args.str("command")?.trim().orEmpty()
            if (command.isEmpty()) return ToolResult.error("缺少 command 参数")
            val session = sessionOrCreate(args.int("session_id")?.toLong())
                ?: return ToolResult.error("没有可用的终端会话，先 terminal_open。")
            val timeout = (args.int("timeout_ms")?.toLong() ?: 30_000L).coerceIn(1_000L, 120_000L)
            val result = TerminalSessions.run(session.id, command, timeout)
            val body = result.output.takeLast(8_000)
            val status = when {
                !result.completed -> "（超时：命令可能仍在运行，可用 terminal_read 续读）"
                result.exitCode == 0 -> "（exit=0）"
                else -> "（exit=${result.exitCode}）"
            }
            return ToolResult.ok(
                "session=${session.id} $status\n" + body.ifBlank { "(无输出)" },
            )
        }
    }

    inner class InputTool : AgentTool {
        override val name = "terminal_input"
        override val description =
            "向运行中的终端会话发送输入。"
        override val parameters = schemaObject(
            properties = mapOf(
                "text" to prop("string"),
                "include_enter" to prop("boolean"),
                "session_id" to prop("integer"),
            ),
            required = listOf("text"),
        )
        override val risk = ToolRisk.HIGH

        override suspend fun execute(args: JsonObject): ToolResult {
            val text = args.str("text") ?: return ToolResult.error("缺少 text 参数")
            val session = sessionOrCreate(args.int("session_id")?.toLong())
                ?: return ToolResult.error("没有可用的终端会话，先 terminal_open。")
            val enter = args.bool("include_enter") ?: true
            val ok = TerminalSessions.writeRaw(session.id, text + if (enter) "\n" else "")
            return if (ok) ToolResult.ok("已写入终端 session=${session.id}") else ToolResult.error("写入失败（会话可能已退出）")
        }
    }

    inner class ReadTool : AgentTool {
        override val name = "terminal_read"
        override val description =
            "读取终端会话的最近输出。"
        override val parameters = schemaObject(
            properties = mapOf(
                "session_id" to prop("integer"),
                "lines" to prop("integer"),
            ),
        )
        override val risk = ToolRisk.LOW

        override suspend fun execute(args: JsonObject): ToolResult {
            val session = TerminalSessions.get(args.int("session_id")?.toLong())
                ?: return ToolResult.error("没有这个终端会话。先 terminal_open。")
            val lines = (args.int("lines") ?: 200).coerceIn(1, 2_000)
            val tail = TerminalProtocol.tailLines(session.buffer(), lines)
            return ToolResult.ok(
                "session=${session.id} alive=${session.alive}\n" + tail.ifBlank { "(还没有输出)" },
            )
        }
    }

    inner class ListTool : AgentTool {
        override val name = "terminal_list"
        override val description = "列出终端会话。"
        override val parameters = schemaObject()
        override val risk = ToolRisk.LOW

        override suspend fun execute(args: JsonObject): ToolResult {
            val list = TerminalSessions.list()
            if (list.isEmpty()) return ToolResult.ok("当前没有终端会话。terminal_open 可以开一个。")
            return ToolResult.ok(
                list.joinToString("\n") { s ->
                    "id=${s.id} ${s.name} root=${s.root} alive=${s.alive} cwd=${s.cwd} buffer=${s.buffer.length}字"
                },
            )
        }
    }

    inner class CloseTool : AgentTool {
        override val name = "terminal_close"
        override val description = "关闭终端会话。"
        override val parameters = schemaObject(
            properties = mapOf(
                "session_id" to prop("integer"),
            ),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val session = TerminalSessions.get(args.int("session_id")?.toLong())
                ?: return ToolResult.ok("没有可关闭的终端会话。")
            TerminalSessions.close(session.id)
            return ToolResult.ok("已关闭终端会话 id=${session.id}（进程与其后台任务已终止）。")
        }
    }
}
