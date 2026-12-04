package com.mobileagent.tools.git

import android.content.Context
import com.mobileagent.execution.ShellExecutor
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 影子仓库里的一个快照（= 一条 checkpoint commit）。 */
data class ShadowEntry(
    val hash: String,
    val date: String,
    val subject: String,
)

/**
 * 影子 git 操作结果：成功时带 commit hash 与文件数，失败时带**可执行**错误（不是裸 stderr）。
 *
 * changedFiles 的含义随动作不同：
 * - snapshot：本次快照相对上一次快照的改动文件数（porcelain 行数）；
 * - restore：被恢复（写回工作区）的文件数 = 目标快照与最近快照的差异文件数。
 */
data class ShadowResult(
    val ok: Boolean,
    val commit: String? = null,
    val changedFiles: Int = 0,
    /** 失败原因（ok=false 时非空；给模型看的可执行提示）。 */
    val error: String? = null,
    /** 成功时的补充信息（git 输出尾部），可为空。 */
    val detail: String = "",
) {
    companion object {
        fun success(commit: String, changedFiles: Int, detail: String = ""): ShadowResult =
            ShadowResult(true, commit.trim(), changedFiles.coerceAtLeast(0), detail = detail)

        fun failure(message: String): ShadowResult = ShadowResult(false, error = message)
    }
}

/** restore 的 paths 参数规范化结果：paths 可直接拼进 git 命令；rejected 需要原样报错给模型。 */
data class ShadowPathspecs(val paths: List<String>, val rejected: List<String>) {
    val ok: Boolean get() = rejected.isEmpty()
}

/**
 * 影子 git 仓库（Shadow Git）：给 Agent 的「快照 / 回滚」checkpoint 能力，**不碰用户仓库自己的 .git**。
 *
 * 为什么不用用户仓库的 .git：
 * - 用户仓库可能根本不是 git 仓库，或者正处在未完成的 merge/rebase/冲突里；
 * - Agent 的任务性改动不应该写进用户的提交历史；
 * - 恢复前需要「先备份当前状态」，而用户仓库里可能严禁自动 commit。
 *
 * 做法：在 App 私有目录 `filesDir/shadow-git/<sha256(工作区绝对路径)>` 建一个 **bare 仓库**，
 * 用 `--git-dir=<影子仓库> --work-tree=<工作区>` 的方式把工作区快照进去（git 的「bare repo +
 * 外部工作树」标准用法，例如 dotfiles 管理）：
 * - 工作区里**不需要** .git，也**不会**产生任何 git 元数据；
 * - 每个工作区一个独立影子仓库（路径 = 工作区路径的 sha256，稳定可复现）；
 * - 全部命令经内置 Linux（PRoot）执行（[ShellExecutor.execLinux]），宿主路径用
 *   [GitCommand.toGuestPath] 映射成 guest 路径（files/ → /kai、/storage/emulated/0 → /sdcard）。
 *
 * 线程模型：同一实例上的操作用 [Mutex] 串行化——两个并发 snapshot 会抢 git 的 index.lock
 * （`Unable to create .../index.lock: File exists`），串行化比让模型看到这种报错便宜。
 *
 * 注意：路径 hash、命令构造、日志解析、commit 校验等**纯逻辑**都在 companion 里，单测直接覆盖，
 * 不依赖真实 Linux / 真机。
 */
class ShadowGit(
    private val shell: ShellExecutor,
    private val context: Context,
) {

    companion object {
        /** 影子仓库根目录名（filesDir 下）。 */
        const val ROOT_DIR_NAME = "shadow-git"

        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 50

        /** 快照 commit message 前缀（`KAI checkpoint <时间戳>`）。 */
        const val CHECKPOINT_MESSAGE_PREFIX = "KAI checkpoint "

        private const val PREPARE_TIMEOUT_MS = 120_000L
        private const val SNAPSHOT_TIMEOUT_MS = 120_000L
        private const val RESTORE_TIMEOUT_MS = 120_000L

        private val COMMIT_HASH_REGEX = Regex("[0-9a-fA-F]{4,40}")

        // ------------------------------------------------------------ 纯逻辑：路径与 hash

        /**
         * 规范化工作区路径（快照身份与命令参数共用）：
         * 去首尾空白、反斜杠→正斜杠、合并重复 `/`、去尾部 `/`。空路径返回 null。
         *
         * 为什么要规范化：`/sdcard/proj` 与 `/sdcard/proj/` 必须命中**同一个**影子仓库，
         * 否则模型换个写法就看不到自己刚做的快照。
         */
        fun normalizeWorkspace(path: String?): String? {
            var normalized = path?.trim().orEmpty()
            if (normalized.isEmpty()) return null
            normalized = normalized.replace('\\', '/')
            while (normalized.contains("//")) normalized = normalized.replace("//", "/")
            normalized = normalized.trimEnd('/')
            return normalized.ifEmpty { null }
        }

        /** SHA-256（小写十六进制）。影子仓库目录名 = sha256(规范化后的工作区路径)。 */
        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { byte -> "%02x".format(byte) }
        }

        /** 工作区 → 影子仓库目录名；非法工作区返回 null。 */
        fun shadowDirName(workspace: String): String? =
            normalizeWorkspace(workspace)?.let { sha256Hex(it) }

        /** 影子仓库根目录（宿主路径）：`filesDir/shadow-git`。 */
        fun shadowRoot(filesDir: File): File = File(filesDir, ROOT_DIR_NAME)

        /** 某工作区的影子仓库目录（宿主路径）：`filesDir/shadow-git/<sha256>`。 */
        fun shadowDir(filesDir: File, workspace: String): File? =
            shadowDirName(workspace)?.let { File(shadowRoot(filesDir), it) }

        /**
         * 工作区是否**包含**影子仓库目录（异常配置防御）。
         *
         * 只有当用户把工作区设成 App 私有 files 目录（或它的祖先）时才会发生；那时
         * `git add -A` 会把影子仓库自己也提交进去（快照越滚越大，甚至递归）。这种情况直接拒绝，
         * 比"看起来能跑但快照里全是影子仓库"诚实。
         */
        fun shadowIsInsideWorkspace(workspaceHost: String, shadowHost: File): Boolean {
            val workspace = runCatching { File(workspaceHost).canonicalFile }.getOrNull() ?: return false
            val shadow = runCatching { shadowHost.canonicalFile }.getOrNull() ?: return false
            val workspacePath = workspace.path.trimEnd(File.separatorChar)
            val shadowPath = shadow.path
            return shadowPath == workspacePath || shadowPath.startsWith(workspacePath + File.separator)
        }

        // ------------------------------------------------------------ 纯逻辑：校验 / 解析 / 消息

        /**
         * 校验 restore 的 commit 参数：只允许 4~40 位十六进制（**防命令注入**：commit 会拼进
         * guest shell，绝不能接受 `HEAD; rm -rf` 之类的输入）。null = 合法；否则是给模型看的错误。
         */
        fun validateCommit(raw: String?): String? {
            val commit = raw?.trim().orEmpty()
            return when {
                commit.isEmpty() ->
                    "缺少 commit 参数：restore 需要快照 hash（先 action=list 查可用快照）"
                !commit.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } ->
                    "commit 只能包含十六进制字符 0-9 / a-f（防止命令注入），收到：$commit"
                commit.length !in 4..40 ->
                    "commit 必须是 4~40 位十六进制 hash（例如 a1b2c3d），收到：$commit"
                else -> null
            }
        }

        /** 是否是合法的（短）commit hash。 */
        fun isCommitHash(value: String): Boolean = value.trim().matches(COMMIT_HASH_REGEX)

        /**
         * 从 commit 命令输出里取 hash：命令链最后一步是 `git rev-parse --short HEAD`，
         * 所以取**最后一个非空行**；不是 hex 就当解析失败返回 null。
         */
        fun extractCommitHash(gitOutput: String): String? = gitOutput
            .split('\n')
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() }
            ?.takeIf { it.matches(COMMIT_HASH_REGEX) }

        /** porcelain 行数 = 改动文件数（`??`/` M`/`A ` 都算一行一个文件）。 */
        fun countPorcelainChanges(porcelain: String): Int =
            porcelain.split('\n').count { line -> line.trimEnd('\r').isNotBlank() }

        /**
         * 解析 `git log --pretty=format:'%h|%ad|%s'`：`hash|date|subject`。
         * subject 里可能有 `|`，所以只按前两个 `|` 切。空行/坏行直接跳过。
         */
        fun parseLog(raw: String): List<ShadowEntry> = raw.split('\n').mapNotNull { line ->
            val text = line.trimEnd('\r').trim()
            if (text.isEmpty()) return@mapNotNull null
            val parts = text.split("|", limit = 3)
            if (parts.size < 3) return@mapNotNull null
            val hash = parts[0].trim()
            if (hash.isEmpty()) return@mapNotNull null
            ShadowEntry(hash, parts[1].trim(), parts[2].trim())
        }

        /** list 条数：<=0 用默认；超过上限截断。 */
        fun clampListLimit(limit: Int): Int = when {
            limit <= 0 -> DEFAULT_LIST_LIMIT
            limit > MAX_LIST_LIMIT -> MAX_LIST_LIMIT
            else -> limit
        }

        /** 快照 commit message：`KAI checkpoint <时间戳>`（时间戳由调用方给，便于单测）。 */
        fun checkpointMessage(timestamp: String): String =
            CHECKPOINT_MESSAGE_PREFIX + timestamp.trim()

        /** 时间戳（影子快照 message 用）：`yyyy-MM-dd HH:mm:ss`；[timeZone] 可注入便于单测。 */
        fun formatTimestamp(epochMillis: Long, timeZone: TimeZone = TimeZone.getDefault()): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .apply { this.timeZone = timeZone }
                .format(Date(epochMillis))

        /**
         * restore 的 paths 规范化：统一斜杠、宿主/guest 绝对路径转相对工作区的 pathspec、
         * 合并 `./`、去重；`..`（越界）与工作区外的绝对路径进 rejected（由调用方报错）。
         */
        fun normalizePathspecs(workspaceGuest: String, rawPaths: List<String>): ShadowPathspecs {
            val accepted = ArrayList<String>()
            val rejected = ArrayList<String>()
            rawPaths.forEach { raw ->
                var path = raw.trim().replace('\\', '/')
                if (path.isEmpty()) return@forEach
                // 绝对路径：先试着映射成 guest（/storage/emulated/0/... → /sdcard/...；files/ → /kai）
                val guest = if (path.startsWith("/")) GitCommand.toGuestPath(path) else null
                if (path.startsWith("/") && guest == null) {
                    rejected.add(raw.trim())
                    return@forEach
                }
                var relative = GitCommand.relativeTo(workspaceGuest, guest ?: path)
                while (relative.startsWith("./")) relative = relative.removePrefix("./")
                relative = relative.trimEnd('/')
                when {
                    relative.isEmpty() -> Unit
                    relative == "." -> accepted.add(".")
                    relative.startsWith("/") -> rejected.add(raw.trim())
                    relative.split('/').any { it == ".." } -> rejected.add(raw.trim())
                    else -> accepted.add(relative)
                }
            }
            return ShadowPathspecs(accepted.distinct(), rejected.distinct())
        }

        /**
         * 影子仓库里是否已有提交（空 bare 仓库 `git log`/`checkout` 都没有意义）。
         *
         * 直接读宿主文件（Git 的 loose refs 布局）：HEAD → `ref: refs/heads/xxx`，再看该 ref 文件
         * 是否存在；`git gc` 之后 ref 可能被收进 packed-refs，也一并认。比多跑一次 git 便宜。
         */
        fun hasCommits(shadowDir: File): Boolean {
            val head = File(shadowDir, "HEAD")
            if (!head.isFile) return false
            val text = runCatching { head.readText() }.getOrNull()?.trim().orEmpty()
            if (text.isEmpty()) return false
            if (!text.startsWith("ref: ")) {
                // detached HEAD：HEAD 里直接是 commit hash
                return text.matches(Regex("[0-9a-fA-F]{40,64}"))
            }
            val ref = text.removePrefix("ref: ").trim()
            if (ref.isEmpty() || ref.contains("..")) return false
            if (File(shadowDir, ref).isFile) return true
            val packedRefs = File(shadowDir, "packed-refs")
            if (!packedRefs.isFile) return false
            return runCatching {
                packedRefs.readLines().any { line ->
                    val entry = line.trim()
                    !entry.startsWith("#") && !entry.startsWith("^") && entry.endsWith(" $ref")
                }
            }.getOrDefault(false)
        }

        // ------------------------------------------------------------ 纯逻辑：命令构造

        /**
         * 「bare 仓库 + 外部工作树」的 git 前缀。
         *
         * 2026-10-28 真机修正：不要用 `-c core.bare=false --git-dir=... --work-tree=...`
         * —— 在 bare 仓库上这会触发 `fatal: this operation must be run in a work tree`
         * 或 `core.bare and core.worktree do not make sense`。改为 git 官方支持的环境变量
         * `GIT_DIR` + `GIT_WORK_TREE`（bare 仓库仍是 bare=true，不写 core.worktree）。
         */
        fun worktreeGit(shadowGuest: String, workspaceGuest: String): String =
            "GIT_DIR=" + GitCommand.shQuote(shadowGuest) +
                " GIT_WORK_TREE=" + GitCommand.shQuote(workspaceGuest) + " git"

        /** 清理历史坏配置（曾经写过 core.worktree / core.bare=false 的影子仓库）。 */
        private fun repairConfig(shadowGuest: String): String =
            "git --git-dir=" + GitCommand.shQuote(shadowGuest) + " config --unset core.worktree >/dev/null 2>&1 || true; " +
                "git --git-dir=" + GitCommand.shQuote(shadowGuest) + " config core.bare true"

        /**
         * 第一步：确保 bare 仓库存在（`git init -q --bare`，幂等、-q 不产生输出），
         * 修复可能残留的坏配置，然后打印**相对上次快照**的 porcelain 改动（此时还没 add）。
         */
        fun prepareCommand(shadowGuest: String, workspaceGuest: String): String =
            GitCommand.withCd(
                workspaceGuest,
                "git init -q --bare " + GitCommand.shQuote(shadowGuest) +
                    " && " + repairConfig(shadowGuest) +
                    " && " + worktreeGit(shadowGuest, workspaceGuest) +
                    " status --porcelain --untracked-files=normal",
            )

        /**
         * 第二步：`add -A` → `commit --allow-empty` → `rev-parse --short HEAD`。
         *
         * - 身份用 `-c user.name/kai@local` 固定：不依赖 guest 里用户的 git 全局配置
         *   （没配身份时 commit 会直接失败，这是首次使用最常见的坑）；
         * - `-c commit.gpgsign=false`：用户全局开了 GPG 签名时，影子仓库没有 key 会提交失败；
         * - `--allow-empty`：工作区没改动时也留一个「检查点标记」，方便用户回滚到"这一刻"；
         * - `--no-verify`：跳过可能存在的 pre-commit hook（影子仓库不应该受用户仓库钩子影响）。
         */
        fun commitCommand(shadowGuest: String, workspaceGuest: String, message: String): String =
            GitCommand.withCd(
                workspaceGuest,
                worktreeGit(shadowGuest, workspaceGuest) + " add -A" +
                    " && " + worktreeGit(shadowGuest, workspaceGuest) +
                    " -c user.name=KAI -c user.email=kai@local -c commit.gpgsign=false" +
                    " commit --allow-empty --no-verify -m " + GitCommand.shQuote(message) +
                    " && git --git-dir=" + GitCommand.shQuote(shadowGuest) + " rev-parse --short HEAD",
            )

        /** 最近快照：`git log -n N --date=short --pretty=format:'%h|%ad|%s'`。 */
        fun listCommand(shadowGuest: String, limit: Int): String =
            "git --no-pager --git-dir=" + GitCommand.shQuote(shadowGuest) +
                " log -n " + clampListLimit(limit) +
                " --date=short --pretty=format:'%h|%ad|%s'"

        /** 影子仓库相对上次快照的 porcelain 状态（工具用它判断恢复前是否需要先备份）。 */
        fun statusCommand(shadowGuest: String, workspaceGuest: String): String =
            worktreeGit(shadowGuest, workspaceGuest) + " status --porcelain --untracked-files=normal"

        /**
         * 恢复：`git checkout <commit> -- <paths 或 .>`。
         * 在**工作区目录**里执行，让 pathspec 相对工作区解析（绝对路径已由 [normalizePathspecs] 处理）。
         */
        fun checkoutCommand(
            shadowGuest: String,
            workspaceGuest: String,
            commit: String,
            paths: List<String>,
        ): String {
            val spec = if (paths.isEmpty()) "." else paths.joinToString(" ") { GitCommand.shQuote(it) }
            return GitCommand.withCd(
                workspaceGuest,
                worktreeGit(shadowGuest, workspaceGuest) +
                    " checkout " + GitCommand.shQuote(commit) + " -- " + spec,
            )
        }

        /**
         * 两个快照之间的差异文件（`diff --name-only <from> <to> [-- paths]`）。
         * restore 后用它算「恢复文件数」：工具在恢复前会先把未快照改动打成备份快照，
         * 于是最近快照 == 恢复前工作区，差异数就是真正被写回的文件数。
         */
        fun diffCommand(
            shadowGuest: String,
            workspaceGuest: String,
            from: String,
            to: String,
            paths: List<String>,
        ): String {
            val spec = if (paths.isEmpty()) "" else " -- " +
                paths.joinToString(" ") { GitCommand.shQuote(it) }
            return GitCommand.withCd(
                workspaceGuest,
                "git --no-pager --git-dir=" + GitCommand.shQuote(shadowGuest) +
                    " diff --name-only " + GitCommand.shQuote(from) + " " + GitCommand.shQuote(to) + spec,
            )
        }
    }

    // ------------------------------------------------------------ 实例：目标解析 / 执行

    /** 解析后的目标：宿主/guest 的工作区与影子仓库路径。 */
    private sealed interface Target {
        data class Ready(
            val workspaceHost: String,
            val workspaceGuest: String,
            val shadowHost: File,
            val shadowGuest: String,
        ) : Target

        data class Failed(val message: String) : Target
    }

    /** 影子仓库宿主目录（工具展示用）；工作区非法返回 null。 */
    fun shadowRepoDir(workspace: String): File? =
        normalizeWorkspace(workspace)?.let { shadowDir(context.filesDir, it) }

    /** 影子仓库 guest 路径（工具展示用）；映射不了返回 null。 */
    fun shadowRepoGuestDir(workspace: String): String? =
        shadowRepoDir(workspace)?.absolutePath?.let { GitCommand.toGuestPath(it) }

    private fun resolveTarget(rawWorkspace: String): Target {
        val workspaceHost = normalizeWorkspace(rawWorkspace)
            ?: return Target.Failed(
                "缺少工作区目录：请传 dir，或先为当前会话设置工作区（git_checkpoint 不知道要快照哪里）。",
            )
        val workspaceGuest = GitCommand.toGuestPath(workspaceHost)
            ?: return Target.Failed(
                "工作区在内置 Linux 里不可见：$workspaceHost。" +
                    "请把工作区放在 /sdcard、/kai 或 /data/local/tmp 下" +
                    "（宿主 /storage/emulated/0/... 会自动映射成 /sdcard/...）。",
            )
        val shadowHost = shadowDir(context.filesDir, workspaceHost)
            ?: return Target.Failed("无法计算影子仓库目录：工作区路径为空。")
        val shadowGuest = GitCommand.toGuestPath(shadowHost.absolutePath)
            ?: return Target.Failed(
                "影子仓库在 App 私有目录（${shadowHost.absolutePath}），无法映射到内置 Linux 的 /kai。" +
                    "请确认内置 Linux 环境正常（filesDir 会挂载到 /kai）。",
            )
        if (shadowIsInsideWorkspace(workspaceHost, shadowHost)) {
            return Target.Failed(
                "工作区包含了 KAI 的影子仓库目录（${shadowHost.absolutePath}）：" +
                    "把它当工作区会把影子仓库自己也快照进去（快照会越滚越大）。" +
                    "请把工作区设成你的项目目录（例如 /sdcard/Projects/xxx），不要设成 App 私有 files 目录。",
            )
        }
        // 宿主侧先建父目录（App 自己能写）；guest 里 git init 也能建，但提前建少一种失败可能。
        runCatching { shadowHost.parentFile?.mkdirs() }
        return Target.Ready(workspaceHost, workspaceGuest, shadowHost, shadowGuest)
    }

    private suspend fun exec(command: String, timeoutMs: Long): ShellExecutor.ShellResult =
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

    /** 失败归因：Linux 没装 / git 没装 / 目录不可达 / 普通失败（各给可执行提示 + 真实输出）。 */
    private fun failure(result: ShellExecutor.ShellResult, phase: String): String {
        val out = combined(result)
        val detail = tailLines(out, 6)
        return when {
            GitCommand.isLinuxMissing(result.exitCode, out) ->
                "内置 Linux 环境未安装：影子 git 跑在它里面。请先到「设置 → Linux 终端环境」下载安装后重试。" +
                    "（装好后影子快照离线可用。）"

            GitCommand.isGitMissing(result.exitCode, out) ->
                "找不到 git：先在 run_shell(env=linux) 里执行 apt-get update && apt-get install -y git" +
                    "（或 linux_toolchain mode=install profile=dev），再重试。"

            out.contains("can't cd to") || out.contains("No such file or directory") ->
                "工作区目录不存在或不可访问：$phase 之前 cd 失败。先确认 dir/工作区是否正确" +
                    "（宿主 /storage/emulated/0/... 会自动映射成 guest /sdcard/...）。" +
                    if (detail.isNotEmpty()) "\n$detail" else ""

            result.timedOut ->
                "影子 git 的 $phase 步骤超时（120 秒）：工作区可能太大（快照会遍历整个工作区）。" +
                    "请把工作区缩小到项目目录后重试。" +
                    if (detail.isNotEmpty()) "\n$detail" else ""

            else ->
                "影子 git 的 $phase 步骤失败（exit=${result.exitCode}）：" +
                    if (detail.isNotEmpty()) "\n$detail" else "（git 没有输出）"
        }
    }

    // ------------------------------------------------------------ 实例：公开动作

    /**
     * 创建快照：确保 bare 仓库存在 → add -A → commit（--allow-empty）→ 取 commit hash。
     *
     * @return 成功时 [ShadowResult.commit] = 短 hash，[ShadowResult.changedFiles] = 相对上次快照的改动文件数。
     */
    suspend fun snapshot(workspace: String): ShadowResult = mutex.withLock {
        when (val target = resolveTarget(workspace)) {
            is Target.Failed -> ShadowResult.failure(target.message)
            is Target.Ready -> {
                val prepared = exec(
                    prepareCommand(target.shadowGuest, target.workspaceGuest),
                    PREPARE_TIMEOUT_MS,
                )
                if (!prepared.ok) {
                    return@withLock ShadowResult.failure(failure(prepared, "创建影子仓库"))
                }
                val changedFiles = countPorcelainChanges(prepared.stdout)
                val message = checkpointMessage(formatTimestamp(System.currentTimeMillis()))
                val committed = exec(
                    commitCommand(target.shadowGuest, target.workspaceGuest, message),
                    SNAPSHOT_TIMEOUT_MS,
                )
                if (!committed.ok) {
                    return@withLock ShadowResult.failure(failure(committed, "提交快照"))
                }
                val hash = extractCommitHash(committed.stdout)
                    ?: return@withLock ShadowResult.failure(
                        "快照已提交，但没能从 git 输出里解析出 commit hash：" +
                            tailLines(combined(committed), 4).ifBlank { "（git 没有输出）" },
                    )
                ShadowResult.success(hash, changedFiles, tailLines(combined(committed), 2))
            }
        }
    }

    /**
     * 最近快照列表（新的在前）。还没有快照 / 影子仓库不存在 / git 失败时返回**空列表**
     * （工具层统一提示"先 snapshot"；错误详情由 snapshot/restore 的返回给出）。
     */
    suspend fun list(workspace: String, limit: Int = DEFAULT_LIST_LIMIT): List<ShadowEntry> =
        mutex.withLock {
            val target = when (val resolved = resolveTarget(workspace)) {
                is Target.Failed -> return@withLock emptyList()
                is Target.Ready -> resolved
            }
            if (!hasCommits(target.shadowHost)) return@withLock emptyList()
            val result = exec(listCommand(target.shadowGuest, limit), RESTORE_TIMEOUT_MS)
            if (!result.ok) return@withLock emptyList()
            parseLog(result.stdout)
        }

    /**
     * 从快照恢复到工作区：`checkout <commit> -- <paths 或 .>`。
     *
     * 语义与 git 一致：只写回快照里存在的文件内容；快照之后新增、且快照里没有的文件**不会**被删除。
     * 调用方（git_checkpoint 工具）负责在恢复前先把未快照的改动打成备份快照。
     *
     * @return 成功时 [ShadowResult.changedFiles] = 恢复文件数（目标快照与最近快照的差异文件数）。
     */
    suspend fun restore(
        workspace: String,
        commit: String,
        paths: List<String> = emptyList(),
    ): ShadowResult = mutex.withLock {
        validateCommit(commit)?.let { return@withLock ShadowResult.failure(it) }
        val target = when (val resolved = resolveTarget(workspace)) {
            is Target.Failed -> return@withLock ShadowResult.failure(resolved.message)
            is Target.Ready -> resolved
        }
        if (!hasCommits(target.shadowHost)) {
            return@withLock ShadowResult.failure(
                "还没有任何影子快照：先执行 git_checkpoint action=snapshot 创建第一个快照。",
            )
        }
        val pathspecs = normalizePathspecs(target.workspaceGuest, paths)
        if (!pathspecs.ok) {
            return@withLock ShadowResult.failure(
                "paths 不合法：${pathspecs.rejected.joinToString("、")}。" +
                    "只接受工作区内相对路径（或宿主/guest 绝对路径）；不能含 ..、不能指向工作区外。",
            )
        }
        val hash = commit.trim()
        val restored = exec(
            checkoutCommand(target.shadowGuest, target.workspaceGuest, hash, pathspecs.paths),
            RESTORE_TIMEOUT_MS,
        )
        if (!restored.ok) {
            return@withLock ShadowResult.failure(restoreFailure(restored, hash))
        }
        val diff = exec(
            diffCommand(target.shadowGuest, target.workspaceGuest, "HEAD", hash, pathspecs.paths),
            RESTORE_TIMEOUT_MS,
        )
        val restoredFiles = if (diff.ok) countPorcelainChanges(diff.stdout) else 0
        ShadowResult.success(hash, restoredFiles, tailLines(combined(restored), 3))
    }

    /**
     * 影子仓库相对上次快照的 porcelain 改动（空串 = 没有未快照改动 / 还没有快照 / 查询失败）。
     * 工具用 `isNotBlank()` 判断恢复前是否需要先备份。
     */
    suspend fun status(workspace: String): String = mutex.withLock {
        val target = when (val resolved = resolveTarget(workspace)) {
            is Target.Failed -> return@withLock ""
            is Target.Ready -> resolved
        }
        if (!hasCommits(target.shadowHost)) return@withLock ""
        val result = exec(statusCommand(target.shadowGuest, target.workspaceGuest), RESTORE_TIMEOUT_MS)
        if (!result.ok) "" else result.stdout.trim()
    }

    private fun restoreFailure(result: ShellExecutor.ShellResult, commit: String): String {
        val out = combined(result)
        val lower = out.lowercase()
        return when {
            lower.contains("pathspec") && lower.contains("did not match") ->
                "快照 $commit 里没有指定的路径（git pathspec did not match）。" +
                    "检查 paths 是否相对工作区，且该文件在目标快照中存在。\n" +
                    tailLines(out, 6)

            lower.contains("reference is not a tree") ||
                lower.contains("not a valid object name") ||
                lower.contains("bad object") ->
                "快照不存在：$commit 不是可用的 commit。用 git_checkpoint action=list 查看可用快照 hash。\n" +
                    tailLines(out, 6)

            else -> failure(result, "恢复")
        }
    }

    private val mutex = Mutex()
}
