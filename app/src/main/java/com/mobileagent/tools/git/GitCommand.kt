package com.mobileagent.tools.git

/**
 * git 工具组的**纯逻辑**（与 Android 无关，单测直接覆盖）：
 *
 * - 命令构造（`cd '<映射后路径>' && git ...`、单引号安全转义、limit/参数校验）；
 * - 宿主路径 → 内置 Linux（PRoot guest）等价路径（`/storage/emulated/0/...` → `/sdcard/...`，
 *   App 私有 `files/` → `/kai`，见 execution/LinuxEnv.kt 的 `-b` 绑定）；
 * - porcelain status / 单行 log / diff 的解析与输出截断；
 * - git 缺失、非仓库、未配置身份、无改动等失败归因。
 *
 * 为什么独立出来：这些规则决定"命令会不会跑错目录、把 `'` 拼坏、把 12 万字符塞回上下文"，
 * 必须能被单测锁住，而不是每台真机上试一遍。
 */
object GitCommand {

    /** 工具输出上限（工具卡展示 + 上下文预算）。 */
    const val MAX_OUTPUT_CHARS = 12_000

    const val DEFAULT_LOG_LIMIT = 10
    const val MAX_LOG_LIMIT = 50

    /** App 私有目录在 guest 里映射为 `/kai`（LinuxEnv 启动参数里的 `-b filesDir:/kai`）。 */
    private val APP_FILES_DIR_PREFIXES = listOf(
        "/data/user/0/com.KAI.ai/files",
        "/data/data/com.KAI.ai/files",
    )

    /**
     * guest 里**稳定可见**的目录前缀。
     * 注意 `/storage` 不在其中：真机 guest 里 `ls /storage` 可能 Permission denied，
     * 只有 `/sdcard` 是稳定入口（与 ShellTools 的判定一致）。
     */
    private val GUEST_VISIBLE_PREFIXES = listOf(
        "/sdcard",
        "/kai",
        "/data/local/tmp",
        "/root",
        "/home",
        "/tmp",
    )

    // ------------------------------------------------------------ 路径

    /**
     * 宿主路径 → 内置 Linux guest 等价路径；映射不了返回 null（调用方必须报错，不能硬塞宿主路径）。
     */
    fun toGuestPath(hostPath: String?): String? {
        val p = hostPath?.trim().orEmpty()
        if (p.isEmpty()) return null
        APP_FILES_DIR_PREFIXES.forEach { prefix ->
            if (p == prefix) return "/kai"
            if (p.startsWith("$prefix/")) return "/kai/" + p.removePrefix("$prefix/")
        }
        val guest = when {
            p == "/storage/emulated/0" -> "/sdcard"
            p.startsWith("/storage/emulated/0/") -> "/sdcard/" + p.removePrefix("/storage/emulated/0/")
            p == "/storage/self/primary" -> "/sdcard"
            p.startsWith("/storage/self/primary/") -> "/sdcard/" + p.removePrefix("/storage/self/primary/")
            else -> p.takeIf { candidate ->
                GUEST_VISIBLE_PREFIXES.any { prefix -> candidate == prefix || candidate.startsWith("$prefix/") }
            } ?: return null
        }
        return guest.trimEnd('/').ifEmpty { "/sdcard" }
    }

    /** 单引号安全引用（`it's` → `'it'\''s'`）。 */
    fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** 拼 `cd '<dir>' && <command>`；目录为空时只返回命令（让 git 用 guest 的默认目录）。 */
    fun withCd(guestDir: String?, command: String): String {
        val dir = guestDir?.trim().orEmpty()
        return if (dir.isEmpty()) command else "cd " + shQuote(dir) + " && " + command
    }

    /** 判断 [path] 是否相对 [guestDir]；在仓库内就转成相对路径（git pathspec 更稳）。 */
    fun relativeTo(guestDir: String, path: String): String {
        val dir = guestDir.trim().trimEnd('/')
        val p = path.trim().replace('\\', '/')
        if (dir.isEmpty() || p.isEmpty()) return p
        return when {
            p == dir -> "."
            p.startsWith("$dir/") -> p.removePrefix("$dir/")
            else -> p
        }
    }

    // ------------------------------------------------------------ 命令构造

    /** `git status --porcelain=v1 -b`：首行 `## 分支...上游 [ahead/behind]`，其余是 XY 变更。 */
    fun statusCommand(guestDir: String?): String = withCd(guestDir, "git status --porcelain=v1 -b")

    /**
     * `git --no-pager diff`（staged 时加 `--cached`）；[path] 非空时限定单文件。
     * 关掉 pager/external diff，避免输出里混进交互提示或调外部工具。
     */
    fun diffCommand(guestDir: String?, staged: Boolean, path: String?): String {
        val args = StringBuilder("git --no-pager diff --no-color")
        if (staged) args.append(" --cached")
        val p = path?.trim().orEmpty()
        if (p.isNotEmpty()) args.append(" -- ").append(shQuote(p))
        return withCd(guestDir, args.toString())
    }

    /** `git log -n N` 单行格式：hash|date|author|subject（`|` 分隔，解析稳定）。 */
    fun logCommand(guestDir: String?, limit: Int): String =
        withCd(
            guestDir,
            "git --no-pager log -n ${clampLimit(limit)} --date=short --pretty=format:'%h|%ad|%an|%s'",
        )

    /**
     * 提交命令：不指定路径 → `git add -A` 后提交全部；指定路径 → 只 add/commit 这些路径
     * （`git commit -- <paths>` 只提交这些路径，不受别的暂存内容影响）。
     */
    fun commitCommand(guestDir: String?, message: String, paths: List<String>): String {
        val msg = shQuote(message)
        val clean = paths.map { it.trim() }.filter { it.isNotEmpty() }
        val command = if (clean.isEmpty()) {
            "git add -A && git commit -m $msg"
        } else {
            val list = clean.joinToString(" ") { shQuote(it) }
            "git add -- $list && git commit -m $msg -- $list"
        }
        return withCd(guestDir, command)
    }

    /** action → 规范值（list/create/switch）；非法/缺失返回 null。 */
    fun branchAction(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        null, "" -> "list"
        "list", "ls" -> "list"
        "create", "new", "add" -> "create"
        "switch", "checkout", "use" -> "switch"
        else -> null
    }

    /** 校验分支名（null = 合法；否则是给模型看的错误）。防 `-x` 被当成 git 选项。 */
    fun validateBranchName(raw: String?): String? {
        val name = raw?.trim().orEmpty()
        return when {
            name.isEmpty() -> "缺少 name 参数：create / switch 需要分支名"
            name.startsWith("-") -> "分支名不能以 - 开头（会被 git 当成选项）：$name"
            name.any { it.isWhitespace() } -> "分支名不能含空白：$name"
            name.contains("..") || name.contains("~") || name.contains("^") || name.contains(":") ||
                name.contains("?") || name.contains("*") || name.contains("[") || name.contains("\\") ->
                "分支名含 git 不允许的字符（.. ~ ^ : ? * [ \\）：$name"
            else -> null
        }
    }

    /** 分支命令（`git checkout -b`/`git checkout` 兼容老版本 git）。 */
    fun branchCommand(guestDir: String?, action: String, name: String?): String = when (action) {
        "create" -> withCd(guestDir, "git checkout -b " + shQuote(name?.trim().orEmpty()))
        "switch" -> withCd(guestDir, "git checkout " + shQuote(name?.trim().orEmpty()))
        else -> withCd(guestDir, "git branch -vv")
    }

    /** `git log` 条数：<=0 用默认；超过上限截断。 */
    fun clampLimit(limit: Int): Int = when {
        limit <= 0 -> DEFAULT_LOG_LIMIT
        limit > MAX_LOG_LIMIT -> MAX_LOG_LIMIT
        else -> limit
    }

    // ------------------------------------------------------------ 解析

    /** porcelain 里的一个变更（XY = 暂存区/工作区状态，`??` = 未跟踪）。 */
    data class StatusChange(
        val x: Char,
        val y: Char,
        val path: String,
        val originalPath: String? = null,
    ) {
        val isUntracked: Boolean get() = x == '?' && y == '?'
        val label: String get() = "" + x + y
    }

    data class StatusSummary(
        val branch: String = "",
        val upstream: String? = null,
        val ahead: Int = 0,
        val behind: Int = 0,
        val detached: Boolean = false,
        val noCommitsYet: Boolean = false,
        val changes: List<StatusChange> = emptyList(),
    )

    /** 解析 `git status --porcelain=v1 -b` 的输出。 */
    fun parseStatus(raw: String): StatusSummary {
        var branch = ""
        var upstream: String? = null
        var ahead = 0
        var behind = 0
        var detached = false
        var unborn = false
        val changes = ArrayList<StatusChange>()
        raw.split('\n').forEach { rawLine ->
            val line = rawLine.trimEnd('\r')
            if (line.isBlank()) return@forEach
            if (line.startsWith("## ")) {
                var head = line.substring(3).trim()
                when {
                    head.startsWith("HEAD (no branch)") -> {
                        detached = true
                        branch = "HEAD (detached)"
                        return@forEach
                    }

                    head.startsWith("No commits yet on ") -> {
                        unborn = true
                        branch = head.removePrefix("No commits yet on ").trim()
                    }

                    head.startsWith("Initial commit on ") -> {
                        unborn = true
                        branch = head.removePrefix("Initial commit on ").trim()
                    }
                }
                val bracket = head.indexOf(" [")
                if (bracket >= 0) {
                    val flags = head.substring(bracket + 2).trim().removeSuffix("]")
                    head = head.substring(0, bracket).trim()
                    Regex("ahead (\\d+)").find(flags)?.let { ahead = it.groupValues[1].toIntOrNull() ?: 0 }
                    Regex("behind (\\d+)").find(flags)?.let { behind = it.groupValues[1].toIntOrNull() ?: 0 }
                }
                val dots = head.indexOf("...")
                when {
                    dots >= 0 -> {
                        branch = head.substring(0, dots).trim()
                        upstream = head.substring(dots + 3).trim().ifEmpty { null }
                    }

                    branch.isEmpty() && head.isNotEmpty() && !unborn -> branch = head
                }
                return@forEach
            }
            if (line.length < 3) return@forEach
            val x = line[0]
            val y = line[1]
            var path = line.substring(3)
            var original: String? = null
            val arrow = path.indexOf(" -> ")
            if (arrow >= 0) {
                original = unquotePath(path.substring(0, arrow))
                path = path.substring(arrow + 4)
            }
            changes.add(StatusChange(x, y, unquotePath(path), original))
        }
        return StatusSummary(branch, upstream, ahead, behind, detached, unborn, changes)
    }

    /** porcelain 里带特殊字符的路径会用 C 风格引号包起来；这里还原成普通路径。 */
    private fun unquotePath(raw: String): String {
        val s = raw.trim()
        if (s.length < 2 || !s.startsWith("\"") || !s.endsWith("\"")) return s
        val sb = StringBuilder()
        var i = 1
        val end = s.length - 1
        while (i < end) {
            val c = s[i]
            if (c == '\\' && i + 1 < end) {
                when (val n = s[i + 1]) {
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    else -> sb.append(n)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** `git log --pretty=format:'%h|%ad|%an|%s'` 的一行。 */
    data class LogEntry(val hash: String, val date: String, val author: String, val subject: String)

    fun parseLog(raw: String): List<LogEntry> = raw.split('\n').mapNotNull { line ->
        val text = line.trimEnd('\r').trim()
        if (text.isEmpty()) return@mapNotNull null
        val parts = text.split("|", limit = 4)
        if (parts.size < 4) return@mapNotNull null
        LogEntry(parts[0].trim(), parts[1].trim(), parts[2].trim(), parts[3].trim())
    }

    /** diff 摘要：文件数 + 增删行数（hunk 内才计数，避免把 `+++`/`---` 头算进去）。 */
    data class DiffStat(val files: Int, val added: Int, val removed: Int)

    fun summarizeDiff(raw: String): DiffStat {
        var files = 0
        var added = 0
        var removed = 0
        var inHunk = false
        raw.split('\n').forEach { rawLine ->
            val line = rawLine.trimEnd('\r')
            when {
                line.startsWith("diff --git ") -> {
                    files++
                    inHunk = false
                }

                line.startsWith("@@") -> inHunk = true
                !inHunk -> Unit
                line.startsWith("+") -> added++
                line.startsWith("-") -> removed++
            }
        }
        return DiffStat(files, added, removed)
    }

    // ------------------------------------------------------------ 输出/失败归因

    /** 输出截断（越界时给出可执行的缩小范围提示）。 */
    fun cap(text: String, maxChars: Int = MAX_OUTPUT_CHARS): String {
        val clean = text.trimEnd()
        val max = if (maxChars <= 0) MAX_OUTPUT_CHARS else maxChars
        if (clean.length <= max) return clean
        return clean.take(max) + "\n…（输出已截断：原 ${clean.length} 字符，上限 $max；缩小 path/limit 再看）"
    }

    /** 本机（guest）没有 git：命令找不到 / exit 127。 */
    fun isGitMissing(exitCode: Int, output: String): Boolean {
        if (exitCode == 127) return true
        val t = output.lowercase()
        return t.contains("git: not found") ||
            t.contains("git: command not found") ||
            t.contains("command not found: git") ||
            t.contains("apt-get install") && t.contains("git") && t.contains("not found")
    }

    /** 内置 Linux 环境没装（ShellExecutor.execLinux 会返回 exit=-1 与这条说明）。 */
    fun isLinuxMissing(exitCode: Int, output: String): Boolean =
        output.contains("内置 Linux 环境未安装") ||
            (exitCode == -1 && output.contains("Linux 环境"))

    /** 当前目录不是 git 仓库。 */
    fun isNotGitRepo(output: String): Boolean =
        output.lowercase().contains("not a git repository")

    /** 没配置 user.name / user.email（首次提交最常见）。 */
    fun isIdentityMissing(output: String): Boolean {
        val t = output.lowercase()
        return t.contains("please tell me who you are") ||
            t.contains("unable to auto-detect email address") ||
            t.contains("empty ident name") ||
            t.contains("author identity unknown")
    }

    /** 没有增量可提交（工作区干净 / 指定路径无改动）。 */
    fun isNothingToCommit(output: String): Boolean {
        val t = output.lowercase()
        return t.contains("nothing to commit") ||
            t.contains("no changes added to commit") ||
            t.contains("nothing added to commit") ||
            t.contains("nothing to commit, working tree clean")
    }

    /** 空仓库（还没有任何提交）：git log 会报 "does not have any commits yet"。 */
    fun isNoCommitsYet(output: String): Boolean {
        val t = output.lowercase()
        return t.contains("does not have any commits yet") ||
            t.contains("your current branch") && t.contains("no commits yet") ||
            t.contains("bad default revision")
    }

    /** 当前分支没有上游（ahead/behind 无从谈起）。 */
    fun isNoUpstream(output: String): Boolean {
        val t = output.lowercase()
        return t.contains("has no upstream branch") || t.contains("no upstream configured")
    }
}
