package com.mobileagent.tools.git

import android.content.Context
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * git 工作流的「检查点 / 推送 / PR」工具组（AgentTool 实现）。
 *
 * - `git_checkpoint`：影子仓库快照 / 列表 / 恢复（见 [ShadowGit]）——不碰用户仓库的 .git；
 * - `git_push`：在**用户自己的仓库**里 `git push`（内置 Linux 里执行），失败按类型给可执行提示；
 * - `git_pr`：GitHub REST `POST /repos/{owner}/{repo}/pulls` 建 PR（token 只进请求头，绝不回显）。
 *
 * 注入方式（Lead 接线）：
 * ```
 * class ShadowGitTools(private val shell: ShellExecutor, private val context: Context)
 * shadowGitTools.all()   // List<AgentTool>
 * ```
 * 纯逻辑（推送失败归因、输出脱敏、PR URL/JSON 构造与响应解析）抽在 [GitPush] / [GitHubPr] 里，
 * 单测直接覆盖，不依赖真实 Linux / 真机 / 网络。
 */
class ShadowGitTools(
    private val shell: ShellExecutor,
    private val context: Context,
) {

    companion object {
        private const val PUSH_TIMEOUT_MS = 180_000L

        /** 推送/失败输出最多回显几行（git push 的进度行很多，全塞进上下文没意义）。 */
        private const val MAX_PUSH_OUTPUT_LINES = 8
    }

    private val shadowGit = ShadowGit(shell, context)

    /** 本工具组的全部工具（由 ToolRegistry / ToolCatalog 的 code 组接线）。 */
    fun all(): List<AgentTool> = listOf(
        GitCheckpointTool(),
        GitPushTool(),
        GitPullRequestTool(),
    )

    // ------------------------------------------------------------ 公共：目录解析 / 执行 / 输出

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
                ?: runCatching { KaiHome.base(context).absolutePath }.getOrNull()
                ?: return DirResult.Failed(
                    "没有可用的仓库目录：当前会话没有设置工作区，请显式传 dir（例如 /sdcard/Projects/my-app）。",
                )
        }
        val expanded = if (host == "~" || host.startsWith("~/")) {
            val home = runCatching { KaiHome.base(context).absolutePath }.getOrNull()
                ?: return DirResult.Failed("~ 无法展开（读取 KAI 家目录失败），请直接传绝对路径：$host")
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

    private suspend fun execLinux(command: String, timeoutMs: Long): ShellExecutor.ShellResult =
        shell.execLinux(command, timeoutMs = timeoutMs)

    private fun combined(result: ShellExecutor.ShellResult): String = buildString {
        if (result.stdout.isNotBlank()) append(result.stdout.trim())
        if (result.stderr.isNotBlank()) {
            if (isNotEmpty()) append('\n')
            append(result.stderr.trim())
        }
    }.trim()

    private fun tailLines(text: String, maxLines: Int): String =
        text.split('\n')
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .take(maxLines)
            .joinToString("\n")

    // ------------------------------------------------------------ git_checkpoint

    private inner class GitCheckpointTool : AgentTool {
        override val name = "git_checkpoint"
        override val description =
            "创建、列出或恢复工作区的影子快照。"
        override val parameters = schemaObject(
            properties = mapOf(
                "action" to prop("string", listOf("snapshot", "list", "restore")),
                "dir" to prop("string"),
                "commit" to prop("string"),
                "paths" to prop("string"),
            ),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val dir = resolveDir(args.str("dir"))
            if (dir is DirResult.Failed) return ToolResult.error(dir.message)
            val ok = dir as DirResult.Ok
            val action = args.str("action")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "snapshot"
            return when (action) {
                "snapshot", "save", "create" -> snapshot(ok)
                "list", "ls", "log" -> list(ok)
                "restore", "checkout", "reset" -> restore(ok, args)
                else -> ToolResult.error("action 只能是 snapshot / list / restore（收到：$action）")
            }
        }

        private suspend fun snapshot(dir: DirResult.Ok): ToolResult {
            val result = shadowGit.snapshot(dir.host)
            if (!result.ok) return ToolResult.error(result.error ?: "影子快照失败（没有更多信息）")
            val shadowPath = shadowGit.shadowRepoGuestDir(dir.host)
                ?: shadowGit.shadowRepoDir(dir.host)?.absolutePath
                ?: "（未知）"
            return ToolResult.ok(
                buildString {
                    append("已创建影子快照 ").append(result.commit).append('\n')
                    append("本次相对上次快照有 ").append(result.changedFiles)
                    append(" 个文件改动（新增/修改/删除/未跟踪）\n")
                    append("影子仓库：").append(shadowPath)
                    append("（独立 bare 仓库，不碰你项目里的 .git）\n")
                    if (result.detail.isNotBlank()) append("git：").append(result.detail).append('\n')
                    append("用 git_checkpoint action=list 查看历史；action=restore commit=<hash> 恢复。")
                },
            )
        }

        private suspend fun list(dir: DirResult.Ok): ToolResult {
            val entries = shadowGit.list(dir.host)
            if (entries.isEmpty()) {
                return ToolResult.ok(
                    "还没有影子快照（${dir.host}）：先执行 git_checkpoint action=snapshot 创建第一个快照。",
                )
            }
            val text = buildString {
                append("最近 ").append(entries.size).append(" 个影子快照（").append(dir.host).append("）：\n")
                entries.forEach { entry ->
                    append(entry.hash).append("  ").append(entry.date).append("  ")
                        .append(entry.subject).append('\n')
                }
                append("恢复：git_checkpoint action=restore commit=<hash>（可选 paths 只恢复部分文件）")
            }
            return ToolResult.ok(GitCommand.cap(text.trimEnd()))
        }

        private suspend fun restore(dir: DirResult.Ok, args: JsonObject): ToolResult {
            val commit = args.str("commit")?.trim().orEmpty()
            ShadowGit.validateCommit(commit)?.let { return ToolResult.error(it) }
            // 恢复前先把「还没进快照的改动」存成备份快照：否则 checkout 会直接覆盖掉它们（不可逆）。
            var backupNote = ""
            val dirty = shadowGit.status(dir.host)
            if (dirty.isNotBlank()) {
                val backup = shadowGit.snapshot(dir.host)
                if (!backup.ok) {
                    return ToolResult.error(
                        "恢复前需要先把当前未快照的改动存成备份快照，但备份失败；为了不丢数据已中止恢复。\n" +
                            (backup.error ?: "（备份失败，没有更多信息）"),
                    )
                }
                backupNote = "⚠️ 工作区有未快照的改动：已先存为备份快照 ${backup.commit}" +
                    "（${backup.changedFiles} 个文件），再执行恢复。\n"
            }
            val paths = args.str("paths")
                ?.split(',', '\n', ';')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            val result = shadowGit.restore(dir.host, commit, paths)
            if (!result.ok) return ToolResult.error(backupNote + (result.error ?: "恢复失败（没有更多信息）"))
            val scope = if (paths.isEmpty()) "整个工作区" else "${paths.size} 个路径"
            return ToolResult.ok(
                buildString {
                    append(backupNote)
                    append("已从影子快照 ").append(result.commit).append(" 恢复 ")
                        .append(result.changedFiles).append(" 个文件（").append(scope).append("）。\n")
                    append("说明：只写回快照里存在的文件内容；快照之后新增、且快照里没有的文件不会被删除。\n")
                    append("当前工作区已回到该快照的内容，可用 git_checkpoint action=list / snapshot 继续管理。")
                },
            )
        }
    }

    // ------------------------------------------------------------ git_push

    private inner class GitPushTool : AgentTool {
        override val name = "git_push"
        override val description =
            "把当前分支推送到远端仓库。"
        override val parameters = schemaObject(
            properties = mapOf(
                "dir" to prop("string"),
                "remote" to prop("string"),
                "branch" to prop("string"),
            ),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val dir = resolveDir(args.str("dir"))
            if (dir is DirResult.Failed) return ToolResult.error(dir.message)
            val ok = dir as DirResult.Ok
            val remote = args.str("remote")?.trim()?.takeIf { it.isNotEmpty() } ?: "origin"
            val branch = args.str("branch")?.trim()?.takeIf { it.isNotEmpty() }
            GitPush.validateRemote(remote)?.let { return ToolResult.error(it) }
            if (branch != null) {
                GitCommand.validateBranchName(branch)?.let { return ToolResult.error(it) }
            }
            val command = GitPush.pushCommand(ok.guest, remote, branch)
            val result = execLinux(command, PUSH_TIMEOUT_MS)
            // 凭据可能被写进 remote URL（https://<token>@github.com/...）：回显前统一打码，
            // 避免 token 经 git 的 stderr 进到上下文里。
            val output = GitPush.maskCredentials(combined(result))
            val target = "远程：$remote" + (branch?.let { "，分支：$it" } ?: "")
            if (result.ok) {
                val summary = when {
                    GitPush.isUpToDate(output) -> "已是最新：没有需要推送的提交（Everything up-to-date）。"
                    output.isBlank() -> "推送成功（git 没有输出）。"
                    else -> "推送成功：\n" + tailLines(output, MAX_PUSH_OUTPUT_LINES)
                }
                return ToolResult.ok("仓库：${ok.host}\n$target\n$summary")
            }
            val hint = GitPush.failureHint(result.exitCode, output)
            val header = buildString {
                append("推送失败（exit=").append(result.exitCode)
                if (result.timedOut) append("，超时")
                append("）：")
                if (hint != null) append('\n').append(hint)
                append('\n').append("仓库：").append(ok.host).append('\n').append(target)
            }
            val detail = GitCommand.cap(
                tailLines(output, MAX_PUSH_OUTPUT_LINES).ifBlank { "（git 没有输出）" },
            )
            return ToolResult.error(header + "\n" + detail)
        }
    }

    // ------------------------------------------------------------ git_pr

    private inner class GitPullRequestTool : AgentTool {
        override val name = "git_pr"
        override val description =
            "通过 GitHub API 创建 Pull Request。"
        override val parameters = schemaObject(
            properties = mapOf(
                "repo" to prop("string"),
                "title" to prop("string"),
                "head" to prop("string"),
                "body" to prop("string"),
                "base" to prop("string"),
                "token" to prop("string"),
            ),
            required = listOf("repo", "title", "head"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val token = args.str("token")?.trim().orEmpty()
            if (token.isEmpty()) return ToolResult.error(GitHubPr.TOKEN_MISSING)
            val repo = args.str("repo")?.trim().orEmpty()
            GitHubPr.validateRepo(repo)?.let { return ToolResult.error(it) }
            val title = args.str("title")?.trim().orEmpty()
            if (title.isEmpty()) return ToolResult.error("缺少 title 参数：PR 标题不能为空")
            val head = args.str("head")?.trim().orEmpty()
            if (head.isEmpty()) return ToolResult.error("缺少 head 参数：要并入的源分支名（例如 feature/login）")
            val base = args.str("base")?.trim()?.takeIf { it.isNotEmpty() } ?: "main"
            val body = args.str("body").orEmpty()
            val response = GitHubPr.create(repo, title, body, head, base, token)
            if (!response.ok) return ToolResult.error(response.message)
            val url = response.url ?: return ToolResult.error(response.message)
            val number = response.number?.let { " #$it" } ?: ""
            return ToolResult.ok("已创建 PR$number：$url\n（$repo：$head → $base）")
        }
    }
}

/**
 * `git_push` 的**纯逻辑**（与 Android 无关，单测直接覆盖）：
 * 命令构造、remote 校验、失败归因（无远程/无上游/凭据/网络/非快进）、输出里的凭据打码。
 */
internal object GitPush {

    private val CREDENTIALS_IN_URL = Regex("""(?i)(https?://)[^\s/@]+@""")

    /** remote 参数校验（null = 合法）：防 `-x` 被 git 当选项、防空白把参数拆开。 */
    fun validateRemote(raw: String?): String? {
        val remote = raw?.trim().orEmpty()
        return when {
            remote.isEmpty() -> "缺少 remote 参数：默认 origin"
            remote.startsWith("-") -> "remote 不能以 - 开头（会被 git 当成选项）：$remote"
            remote.any { it.isWhitespace() } -> "remote 不能含空白：$remote"
            remote.contains("..") -> "remote 不能含 ..：$remote"
            else -> null
        }
    }

    /**
     * `cd '<仓库>' && GIT_TERMINAL_PROMPT=0 GIT_SSH_COMMAND='ssh -o BatchMode=yes' git --no-pager push <remote> [branch]`。
     *
     * 两个环境变量都是为了**不让 Agent 卡住**：没有凭据时立刻失败并给出可执行提示，
     * 而不是等 git 在 username/password 提示上耗到超时（execLinux 是非交互的）。
     */
    fun pushCommand(guestDir: String?, remote: String, branch: String?): String {
        val ref = branch?.trim()?.takeIf { it.isNotEmpty() }
        val args = "git --no-pager push " + GitCommand.shQuote(remote.trim()) +
            (ref?.let { " " + GitCommand.shQuote(it) } ?: "")
        return GitCommand.withCd(
            guestDir,
            "GIT_TERMINAL_PROMPT=0 GIT_SSH_COMMAND='ssh -o BatchMode=yes' $args",
        )
    }

    /** 是否"没有需要推送的提交"（git push 成功但什么也没做）。 */
    fun isUpToDate(output: String): Boolean =
        output.contains("Everything up-to-date", ignoreCase = true)

    /** 推送失败归因：返回给模型的可执行提示；成功或未识别返回 null。 */
    fun failureHint(exitCode: Int, output: String): String? {
        if (exitCode == 0) return null
        val lower = output.lowercase()
        return when {
            GitCommand.isLinuxMissing(exitCode, output) ->
                "内置 Linux 环境未安装：git 跑在它里面。请先到「设置 → Linux 终端环境」下载安装后重试。"

            GitCommand.isGitMissing(exitCode, output) ->
                "找不到 git：先在 run_shell(env=linux) 里执行 apt-get update && apt-get install -y git" +
                    "（或 linux_toolchain mode=install profile=dev），再重试。"

            lower.contains("not a git repository") ->
                "当前目录不是 git 仓库：确认 dir 指向仓库根目录，或先 git init。"

            isAuthFailure(lower) ->
                "没有可用的推送凭据：HTTPS 需要 Personal Access Token（可把 token 写进 remote URL，或在 " +
                    "guest 里配置 credential.helper store 后手动推一次）；SSH 需要把公钥加到 GitHub。" +
                    "（已设置 GIT_TERMINAL_PROMPT=0，git 不会在提示符上等待输入。）"

            isNoUpstream(lower) ->
                "当前分支没有上游：用 git_push branch=<分支名> 指定要推的分支（等价 git push origin <分支>），" +
                    "或先在 run_shell(env=linux) 执行 git push -u origin <分支> 建立跟踪。"

            isNoRemote(lower) ->
                "没有可用的远程仓库：先在 run_shell(env=linux) 里执行 git remote add <名称> <url>，" +
                    "或检查 remote 参数。"

            isNetworkFailure(lower) ->
                "网络不通：确认手机能联网、guest 里能解析并访问 github.com" +
                    "（run_shell env=linux：curl -I https://github.com）。"

            isRejected(lower) ->
                "推送被拒绝（远端有本地没有的提交）：先在 run_shell(env=linux) 里 git pull --rebase，再重试推送。"

            else -> null
        }
    }

    /** 输出脱敏：remote URL 里的 userinfo（可能含 token）统一替换成脱敏占位符后再回显。 */
    fun maskCredentials(text: String): String =
        CREDENTIALS_IN_URL.replace(text) { match -> match.groupValues[1] + "***@" }

    private fun isAuthFailure(lower: String): Boolean =
        lower.contains("authentication failed") ||
            lower.contains("could not read username") ||
            lower.contains("terminal prompts disabled") ||
            lower.contains("support for password authentication was removed") ||
            lower.contains("bad credentials") ||
            lower.contains("permission denied (publickey)") ||
            lower.contains("could not read from remote repository") ||
            (lower.contains("permission to") && lower.contains("denied")) ||
            lower.contains("returned error: 401") ||
            lower.contains("returned error: 403")

    private fun isNoUpstream(lower: String): Boolean =
        lower.contains("has no upstream branch") || lower.contains("no upstream configured")

    private fun isNoRemote(lower: String): Boolean =
        lower.contains("does not appear to be a git repository") ||
            lower.contains("no such remote") ||
            lower.contains("no configured push destination")

    private fun isNetworkFailure(lower: String): Boolean =
        lower.contains("could not resolve host") ||
            lower.contains("network is unreachable") ||
            lower.contains("connection timed out") ||
            lower.contains("connection refused") ||
            lower.contains("failed to connect") ||
            (lower.contains("unable to access") && (lower.contains("timed out") || lower.contains("resolve")))

    private fun isRejected(lower: String): Boolean =
        lower.contains("non-fast-forward") ||
            lower.contains("fetch first") ||
            lower.contains("updates were rejected") ||
            lower.contains("remote rejected") ||
            lower.contains("[rejected]")
}

/**
 * `git_pr` 的**纯逻辑 + HTTP**：
 * GitHub REST URL/JSON 构造、响应解析、错误归因（单测覆盖纯逻辑；网络调用不打真网）。
 *
 * 安全约束：token 只出现在 `Authorization: Bearer <token>` 请求头里，
 * 不进 URL、不进返回值、不打日志——所有错误文案都由不含 token 的参数拼出来。
 */
internal object GitHubPr {

    const val TOKEN_MISSING = "需要 GitHub token；可在参数 token 提供，或先 gh auth login"

    const val API_BASE = "https://api.github.com"

    private val REPO_PART = Regex("[A-Za-z0-9_.-]+")

    /** `create` 的结果：成功带 html_url/number，失败带可执行 message。 */
    data class PrResponse(
        val ok: Boolean,
        val url: String? = null,
        val number: Int? = null,
        val message: String = "",
    )

    /** repo 参数校验（null = 合法）：必须是 `owner/name`，只允许 URL 安全字符。 */
    fun validateRepo(raw: String?): String? {
        val repo = raw?.trim().orEmpty()
        return when {
            repo.isEmpty() ->
                "缺少 repo 参数：格式 owner/name（例如 octocat/Hello-World）"
            repo.count { it == '/' } != 1 ->
                "repo 必须是 owner/name 两段（收到：$repo）"
            else -> {
                val (owner, name) = repo.split('/')
                when {
                    owner.isBlank() || name.isBlank() ->
                        "repo 的 owner 和 name 都不能为空（收到：$repo）"
                    owner == "." || owner == ".." || name == "." || name == ".." ->
                        "repo 不能包含 . / .. 段（收到：$repo）"
                    !owner.matches(REPO_PART) || !name.matches(REPO_PART) ->
                        "repo 只能包含字母、数字与 . _ -（收到：$repo）"
                    else -> null
                }
            }
        }
    }

    /** PR 创建接口 URL；repo 非法返回 null。 */
    fun apiUrl(repo: String): String? =
        if (validateRepo(repo) != null) null else "$API_BASE/repos/${repo.trim()}/pulls"

    /**
     * PR 请求体 JSON：`{title, head, base, body?}`（body 为空时省略）。
     * 用 kotlinx.serialization 构造，标题/正文里的引号、换行、反斜杠、Unicode 都会被正确转义。
     */
    fun buildBody(title: String, body: String, head: String, base: String): String =
        buildJsonObject {
            put("title", title)
            put("head", head)
            put("base", base)
            if (body.isNotBlank()) put("body", body)
        }.toString()

    /** 从 201 响应里取 PR 的 html_url；没有/不是 http(s) 返回 null。 */
    fun parseHtmlUrl(response: String): String? {
        val root = runCatching { Json.parseToJsonElement(response) as? JsonObject }.getOrNull()
            ?: return null
        val url = (root["html_url"] as? JsonPrimitive)?.content?.trim().orEmpty()
        return url.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }

    /** 从 201 响应里取 PR number。 */
    fun parseNumber(response: String): Int? {
        val root = runCatching { Json.parseToJsonElement(response) as? JsonObject }.getOrNull()
            ?: return null
        return (root["number"] as? JsonPrimitive)?.content?.trim()?.toIntOrNull()
    }

    /**
     * 从 GitHub 错误 JSON 里取可读信息：`message` + `errors[].field/code`。
     * 非 JSON（网关 HTML 等）返回 null，由 [errorMessage] 走原文兜底。
     */
    fun parseErrorMessage(response: String): String? {
        val root = runCatching { Json.parseToJsonElement(response) as? JsonObject }.getOrNull()
            ?: return null
        val message = (root["message"] as? JsonPrimitive)?.content?.trim().orEmpty()
        val errors = (root["errors"] as? JsonArray).orEmpty()
            .mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val field = (item["field"] as? JsonPrimitive)?.content
                val code = (item["code"] as? JsonPrimitive)?.content
                listOfNotNull(field, code).joinToString(": ").ifBlank { null }
            }
        return buildString {
            if (message.isNotEmpty()) append(message)
            if (errors.isNotEmpty()) {
                if (isNotEmpty()) append("（")
                append(errors.joinToString("；"))
                append("）")
            }
        }.ifBlank { null }
    }

    /** HTTP 错误 → 可执行提示（含 GitHub 原文，截断）。 */
    fun errorMessage(httpCode: Int, response: String): String {
        val hint = when (httpCode) {
            401 -> "token 无效或已过期：检查 token 是否正确、是否有 repo 权限（GitHub 返回 401）。"
            403 -> "权限不足或触发限流（GitHub 403）：token 需要 repo 权限；同账号高频请求也可能被限流。"
            404 -> "仓库不存在或 token 无权访问（GitHub 404）：检查 repo=owner/name 是否正确、token 是否有该仓库权限。"
            422 -> "参数被拒绝（GitHub 422）：常见原因是 head 分支不存在/没有新提交、base 分支名不对" +
                "（默认 main，仓库默认分支也可能是 master/develop）、同名 PR 已存在。"
            else -> "GitHub 返回 HTTP $httpCode。"
        }
        val server = parseErrorMessage(response)
            ?: response.trim().takeIf { it.isNotEmpty() }?.let { GitCommand.cap(it, 400) }
        return buildString {
            append("创建 PR 失败（HTTP ").append(httpCode).append("）：").append(hint)
            if (!server.isNullOrBlank()) append('\n').append("GitHub 返回：").append(server)
        }
    }

    /**
     * 真正发请求（网络；单测不覆盖）。token 只在请求头里，异常信息也不会包含它。
     *
     * 注意：这里刻意用 HttpURLConnection（而不是共享 OkHttpClient）——目标 URL 是硬编码的
     * api.github.com，不存在 SSRF/重定向攻击面，也不该继承共享 client 的安装包签名头等拦截器。
     */
    suspend fun create(
        repo: String,
        title: String,
        body: String,
        head: String,
        base: String,
        token: String,
    ): PrResponse = withContext(Dispatchers.IO) {
        val endpoint = apiUrl(repo)
            ?: return@withContext PrResponse(false, message = validateRepo(repo) ?: "repo 参数不合法")
        var connection: HttpURLConnection? = null
        try {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "KAI-Android-Agent")
            }
            connection = conn
            val payload = buildBody(title, body, head, base).toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val text = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    .orEmpty()
            }.getOrDefault("")
            if (code in 200..299) {
                val url = parseHtmlUrl(text)
                if (url == null) {
                    PrResponse(
                        false,
                        message = "GitHub 已收到请求（HTTP $code），但响应里没有可用的 html_url：" +
                            GitCommand.cap(text, 500),
                    )
                } else {
                    PrResponse(true, url, parseNumber(text), "HTTP $code")
                }
            } else {
                PrResponse(false, message = errorMessage(code, text))
            }
        } catch (e: Exception) {
            PrResponse(
                false,
                message = "请求 GitHub 失败：${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}",
            )
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}
