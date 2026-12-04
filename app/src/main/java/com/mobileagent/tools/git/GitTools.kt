package com.mobileagent.tools.git

import android.content.Context
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.tools.bool
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import kotlinx.serialization.json.JsonObject

/**
 * git 工具组：`git_status` / `git_diff` / `git_log` / `git_commit` / `git_branch`。
 *
 * 全部在**内置 Linux（PRoot Ubuntu）**里执行（[ShellExecutor.execLinux]）——手机自带 shell
 * 一般没有 git，而 guest 里有（`linux_toolchain` 可补装）。宿主路径自动翻译成 guest 路径
 * （`/storage/emulated/0/...` → `/sdcard/...`，App 私有 `files/` → `/kai`）；映射不了就明确报错，
 * 绝不把宿主路径硬塞进 guest 命令（那只会得到一堆 `No such file or directory`）。
 *
 * 注入方式（Lead 接线）：
 * ```
 * class GitTools(private val shell: ShellExecutor, private val context: Context? = null)
 * gitTools.all()   // List<AgentTool>
 * ```
 * `context` 可选：只用于 `~` 展开与"没有工作区时回退 KAI 家目录"；不传也能用（此时默认目录
 * 取当前会话工作区，没有工作区则要求显式传 dir）。
 */
class GitTools(
    private val shell: ShellExecutor,
    private val context: Context? = null,
) {

    companion object {
        private const val TIMEOUT_MS = 60_000L
        private const val COMMIT_TIMEOUT_MS = 120_000L

        /** 状态里最多列多少个变更（其余截断，防止 10 万文件仓库撑爆上下文）。 */
        private const val MAX_STATUS_CHANGES = 60
    }

    fun all(): List<AgentTool> = listOf(
        GitStatusTool(),
        GitDiffTool(),
        GitLogTool(),
        GitCommitTool(),
        GitBranchTool(),
    )

    // ------------------------------------------------------------ 公共：目录解析 / 执行 / 失败归因

    private sealed interface DirResult {
        data class Ok(val host: String, val guest: String) : DirResult
        data class Failed(val message: String) : DirResult
    }

    /** 参数 dir（可选）→ 宿主目录 + guest 等价目录；两者任一不可用都返回可执行的错误。 */
    private fun resolveDir(raw: String?): DirResult {
        val explicit = raw?.trim().orEmpty()
        val host = if (explicit.isNotEmpty()) {
            explicit
        } else {
            WorkspaceHolder.workspace?.trim()?.takeIf { it.isNotEmpty() }
                ?: context?.let { runCatching { KaiHome.base(it).absolutePath }.getOrNull() }
                ?: return DirResult.Failed(
                    "没有可用的仓库目录：当前会话没有设置工作区，请显式传 dir（例如 /sdcard/KAI/...）。",
                )
        }
        val expanded = if (host == "~" || host.startsWith("~/")) {
            val home = context?.let { runCatching { KaiHome.base(it).absolutePath }.getOrNull() }
                ?: return DirResult.Failed("~ 无法展开（缺少上下文），请直接传绝对路径：$host")
            if (host == "~") home else home.trimEnd('/') + host.removePrefix("~")
        } else {
            host
        }
        val guest = GitCommand.toGuestPath(expanded)
            ?: return DirResult.Failed(
                "目录在内置 Linux 里不可见：$expanded。请把仓库放在 /sdcard、/kai 或 /data/local/tmp 下" +
                    "（宿主 /storage/emulated/0/... 会自动映射成 /sdcard/...）。",
            )
        return DirResult.Ok(expanded, guest)
    }

    private suspend fun exec(
        guestDir: String,
        command: String,
        timeoutMs: Long = TIMEOUT_MS,
    ): ShellExecutor.ShellResult = shell.execLinux(command, timeoutMs = timeoutMs)

    private fun combined(result: ShellExecutor.ShellResult): String = buildString {
        if (result.stdout.isNotBlank()) append(result.stdout.trim())
        if (result.stderr.isNotBlank()) {
            if (isNotEmpty()) append('\n')
            append(result.stderr.trim())
        }
    }.trim()

    /**
     * 失败归因：git 没装 / 环境没装 / 不是仓库 / 身份没配 / 普通失败，各给一条**可执行**提示，
     * 并回显真实 stderr 的前几行（不让模型猜）。
     */
    private fun failure(result: ShellExecutor.ShellResult, guestDir: String): String {
        val out = combined(result)
        val sb = StringBuilder()
        when {
            GitCommand.isLinuxMissing(result.exitCode, out) -> {
                return "内置 Linux 环境未安装：git 跑在它里面。请先到「设置 → Linux 终端环境」" +
                    "下载安装（一次即可，之后离线可用），装好后重试。"
            }

            GitCommand.isGitMissing(result.exitCode, out) -> {
                sb.append("找不到 git：先在终端/工具链安装 git（linux_toolchain mode=install profile=dev），")
                    .append("或在 run_shell(env=linux) 里执行 apt-get update && apt-get install -y git。")
            }

            GitCommand.isNotGitRepo(out) -> {
                sb.append("$guestDir 不是 git 仓库：先在 run_shell(env=linux) 里 git init，")
                    .append("或对已存在的仓库目录调用。")
            }

            GitCommand.isIdentityMissing(out) -> {
                sb.append("git 身份未配置：先设置 user.name / user.email（run_shell env=linux：")
                    .append("git config --global user.name \"Your Name\" && ")
                    .append("git config --global user.email you@example.com）。")
            }

            out.contains("No such file or directory") -> {
                sb.append("$guestDir 不存在或不可访问（cd 失败）：先确认目录/工作区是否正确，")
                    .append("宿主路径会自动映射成 guest 路径（/storage/emulated/0/... → /sdcard/...）。")
            }

            else -> sb.append("git 执行失败（exit=${result.exitCode}）：")
        }
        val detail = out.split('\n')
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .take(6)
            .joinToString("\n")
        if (detail.isNotEmpty()) sb.append('\n').append(detail)
        return sb.toString()
    }

    // ------------------------------------------------------------ git_status

    private inner class GitStatusTool : AgentTool {
        override val name = "git_status"
        override val description =
            "查看仓库当前分支与改动状态。"
        override val parameters = schemaObject(
            properties = mapOf("dir" to prop("string")),
        )
        override val risk = ToolRisk.LOW

        override suspend fun execute(args: JsonObject): ToolResult {
            val dir = resolveDir(args.str("dir"))
            if (dir is DirResult.Failed) return ToolResult.error(dir.message)
            val ok = dir as DirResult.Ok
            val result = exec(ok.guest, GitCommand.statusCommand(ok.guest))
            if (!result.ok) return ToolResult.error(failure(result, ok.guest))
            return ToolResult.ok(formatStatus(ok.host, GitCommand.parseStatus(result.stdout)))
        }
    }

    private fun formatStatus(host: String, summary: GitCommand.StatusSummary): String = GitCommand.cap(
        buildString {
            append("仓库：").append(host).append('\n')
            append("分支：").append(summary.branch.ifBlank { "（未知）" })
            if (summary.detached) append("（detached HEAD：不在任何分支上）")
            if (summary.noCommitsYet) append("（还没有任何提交）")
            append('\n')
            val upstream = summary.upstream
            if (upstream != null) {
                append("上游：").append(upstream)
                    .append("（ahead ").append(summary.ahead)
                    .append(" / behind ").append(summary.behind).append("）\n")
            } else {
                append("上游：未设置（首次推送：git push -u origin <分支>）\n")
            }
            if (summary.changes.isEmpty()) {
                append("工作区干净：没有未提交的改动。")
            } else {
                append("改动（").append(summary.changes.size)
                    .append(" 个；XY：第一位=暂存区 第二位=工作区，?? = 未跟踪）：\n")
                summary.changes.take(MAX_STATUS_CHANGES).forEach { change ->
                    append("  ").append(change.label).append(' ')
                    change.originalPath?.let { append(it).append(" -> ") }
                    append(change.path).append('\n')
                }
                if (summary.changes.size > MAX_STATUS_CHANGES) {
                    append("  …（还有 ").append(summary.changes.size - MAX_STATUS_CHANGES)
                        .append(" 个，已截断）\n")
                }
            }
        }.trimEnd(),
    )

    // ------------------------------------------------------------ git_diff

    private inner class GitDiffTool : AgentTool {
        override val name = "git_diff"
        override val description =
            "查看仓库的未暂存/已暂存差异。"
        override val parameters = schemaObject(
            properties = mapOf(
                "staged" to prop("boolean"),
                "path" to prop("string"),
                "max_chars" to prop("integer"),
                "dir" to prop("string"),
            ),
        )
        override val risk = ToolRisk.LOW

        override suspend fun execute(args: JsonObject): ToolResult {
            val dir = resolveDir(args.str("dir"))
            if (dir is DirResult.Failed) return ToolResult.error(dir.message)
            val ok = dir as DirResult.Ok
            val staged = args.bool("staged") ?: false
            val maxChars = (args.int("max_chars") ?: GitCommand.MAX_OUTPUT_CHARS)
                .coerceIn(200, GitCommand.MAX_OUTPUT_CHARS)
            val rawPath = args.str("path")?.trim()?.takeIf { it.isNotEmpty() }
            val path = rawPath?.let { p ->
                if (!p.startsWith("/")) {
                    p
                } else {
                    val guest = GitCommand.toGuestPath(p)
                        ?: return ToolResult.error(
                            "path 在内置 Linux 里不可见：$p（请放在 /sdcard、/kai 或 /data/local/tmp 下）",
                        )
                    GitCommand.relativeTo(ok.guest, guest)
                }
            }
            val result = exec(ok.guest, GitCommand.diffCommand(ok.guest, staged, path))
            if (!result.ok) return ToolResult.error(failure(result, ok.guest))
            val body = result.stdout.trimEnd()
            if (body.isBlank()) {
                return ToolResult.ok(
                    "没有" + (if (staged) "已暂存" else "未暂存") + "的改动" +
                        (if (rawPath != null) "（path=$rawPath）" else "") +
                        "。可用 git_status 看当前状态。",
                )
            }
            val stat = GitCommand.summarizeDiff(body)
            val header = "git diff（" + (if (staged) "已暂存" else "未暂存") + "）：" +
                "${stat.files} 个文件，+${stat.added} / -${stat.removed}"
            return ToolResult.ok(GitCommand.cap(header + "\n\n" + body, maxChars))
        }
    }

    // ------------------------------------------------------------ git_log

    private inner class GitLogTool : AgentTool {
        override val name = "git_log"
        override val description =
            "查看仓库最近的提交记录。"
        override val parameters = schemaObject(
            properties = mapOf(
                "limit" to prop("integer"),
                "dir" to prop("string"),
            ),
        )
        override val risk = ToolRisk.LOW

        override suspend fun execute(args: JsonObject): ToolResult {
            val dir = resolveDir(args.str("dir"))
            if (dir is DirResult.Failed) return ToolResult.error(dir.message)
            val ok = dir as DirResult.Ok
            val limit = GitCommand.clampLimit(args.int("limit") ?: GitCommand.DEFAULT_LOG_LIMIT)
            val result = exec(ok.guest, GitCommand.logCommand(ok.guest, limit))
            if (!result.ok) {
                if (GitCommand.isNoCommitsYet(combined(result))) {
                    return ToolResult.ok("还没有任何提交（空仓库，或该分支还没有历史）。")
                }
                return ToolResult.error(failure(result, ok.guest))
            }
            val entries = GitCommand.parseLog(result.stdout)
            if (entries.isEmpty()) {
                return ToolResult.ok("最近没有提交（空仓库，或该分支还没有历史）。")
            }
            val text = "最近 ${entries.size} 个提交：\n" + entries.joinToString("\n") {
                "${it.hash}  ${it.date}  ${it.author}  ${it.subject}"
            }
            return ToolResult.ok(GitCommand.cap(text))
        }
    }

    // ------------------------------------------------------------ git_commit

    private inner class GitCommitTool : AgentTool {
        override val name = "git_commit"
        override val description =
            "暂存并提交仓库改动。"
        override val parameters = schemaObject(
            properties = mapOf(
                "message" to prop("string"),
                "paths" to prop("string"),
                "dir" to prop("string"),
            ),
            required = listOf("message"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val dir = resolveDir(args.str("dir"))
            if (dir is DirResult.Failed) return ToolResult.error(dir.message)
            val ok = dir as DirResult.Ok
            val message = args.str("message")?.trim().orEmpty()
            if (message.isEmpty()) {
                return ToolResult.error("缺少 message 参数：提交必须带一条说明（清晰描述这次改了什么）")
            }
            val paths = args.str("paths")
                ?.split(',', '\n', ';')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            val result = exec(
                ok.guest,
                GitCommand.commitCommand(ok.guest, message, paths),
                timeoutMs = COMMIT_TIMEOUT_MS,
            )
            val out = combined(result)
            if (GitCommand.isNothingToCommit(out)) {
                return ToolResult.error("没有可提交的改动（工作区干净或被忽略）：未生成提交。")
            }
            if (!result.ok) return ToolResult.error(failure(result, ok.guest))
            val head = out.split('\n')
                .map { it.trimEnd() }
                .filter { it.isNotBlank() }
                .take(5)
                .joinToString("\n")
            return ToolResult.ok(
                "已提交" + (if (paths.isNotEmpty()) "（只含 ${paths.size} 个路径）" else "（全部改动）") +
                    "：\n" + GitCommand.cap(head.ifBlank { "commit 成功（git 没有输出）" }),
            )
        }
    }

    // ------------------------------------------------------------ git_branch

    private inner class GitBranchTool : AgentTool {
        override val name = "git_branch"
        override val description =
            "列出、创建或切换仓库分支。"
        override val parameters = schemaObject(
            properties = mapOf(
                "action" to prop("string", listOf("list", "create", "switch")),
                "name" to prop("string"),
                "dir" to prop("string"),
            ),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val dir = resolveDir(args.str("dir"))
            if (dir is DirResult.Failed) return ToolResult.error(dir.message)
            val ok = dir as DirResult.Ok
            val action = GitCommand.branchAction(args.str("action"))
                ?: return ToolResult.error("action 只能是 list / create / switch")
            val name = args.str("name")?.trim()?.takeIf { it.isNotEmpty() }
            if (action != "list") {
                GitCommand.validateBranchName(name)?.let { return ToolResult.error(it) }
            }
            var dirtyWarning = ""
            if (action == "switch") {
                val status = exec(ok.guest, GitCommand.statusCommand(ok.guest))
                if (status.ok) {
                    val changeCount = GitCommand.parseStatus(status.stdout).changes.size
                    if (changeCount > 0) {
                        dirtyWarning = "⚠️ 工作区有 $changeCount 个未提交改动：切换可能被拒绝，" +
                            "或把改动带到新分支。建议先 git_commit（或 stash）。\n"
                    }
                }
            }
            val result = exec(ok.guest, GitCommand.branchCommand(ok.guest, action, name))
            if (!result.ok) return ToolResult.error(dirtyWarning + failure(result, ok.guest))
            val out = combined(result)
            val body = if (action == "list") {
                if (out.isBlank()) "当前没有任何分支（空仓库？）" else "分支（* 为当前分支）：\n$out"
            } else {
                "已" + (if (action == "create") "创建并切换到" else "切换") +
                    "分支 $name：\n" + out.ifBlank { "（git 没有输出）" }
            }
            return ToolResult.ok(dirtyWarning + GitCommand.cap(body))
        }
    }
}
