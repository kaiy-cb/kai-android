package com.mobileagent.agent.workspace

import com.mobileagent.execution.ShellExecutor
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** 一条工作区命令的结果（与 ShellExecutor 解耦，便于单测注入假实现）。 */
data class WorkspaceCommandOutput(
    val exitCode: Int,
    val stdout: String,
    val stderr: String = "",
) {
    val ok: Boolean get() = exitCode == 0
}

/** 执行 git 命令的最小接口（真实实现走 ShellExecutor；测试用假实现）。 */
fun interface WorkspaceCommandRunner {
    suspend fun run(cwd: String, command: String): WorkspaceCommandOutput
}

/** 真实实现：`cd <cwd> && <command>`，普通权限（不用 root 碰用户仓库）。 */
class ShellWorkspaceCommandRunner(
    private val shell: ShellExecutor,
) : WorkspaceCommandRunner {

    override suspend fun run(cwd: String, command: String): WorkspaceCommandOutput {
        val quoted = shellQuote(cwd)
        val result = shell.exec("cd $quoted && $command", asRoot = false, timeoutMs = 20_000)
        return WorkspaceCommandOutput(result.exitCode, result.stdout, result.stderr)
    }

    companion object {
        /** POSIX 单引号转义（工作区路径可能带空格/中文/单引号）。 */
        fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}

/** 非 git 工作区的一处文件改动来源（来自 RunCheckpointStore 的写前备份）。 */
data class CheckpointFileRef(
    /** 被写入/编辑的文件绝对路径。 */
    val path: String,
    /** 写之前原内容的备份路径；新建文件为 null。 */
    val backupPath: String?,
    /** 写之前文件是否已存在。 */
    val existedBefore: Boolean,
)

/**
 * 非 git 回退的数据来源：本轮（runStartedAt 之后开始）检查点清单里的文件。
 * 由 AppModule 用 `RunCheckpointStore` 实现；单测用假实现。
 *
 * 为什么需要它：手机 PATH 里通常没有 git（真机实测），git 版追踪会静默跳过；
 * 而 KAI 的文件工具本来就在每次写盘前做备份（RunCheckpointStore），
 * 用它就能在不装 git 的前提下算出"本轮改了哪些文件、加删多少行、具体 diff"。
 */
fun interface WorkspaceCheckpointSource {
    fun latestRunFiles(conversationId: Long, runStartedAt: Long): List<CheckpointFileRef>?
}

/**
 * 轮次工作区变更追踪（移植自 DSH `workspace-changes` 设计，MIT）：
 *
 * - **git 模式**（优先）：[begin] 用 `git stash create` 记工作树基线（无改动退回 `HEAD`）；
 *   [finish] 用 `git diff --numstat` 出摘要、按需 `-U3` 出 hunks。
 * - **非 git 回退**（真机无 git 时）：[begin] 记开始时间；[finish] 读检查点清单
 *   （[WorkspaceCheckpointSource]），用"写前备份 vs 当前文件"算 diff。
 * - 两者失败都返回 null/false，不抛异常（S11：旁路能力不能拖垮主流程）。
 */
class WorkspaceChangeTracker(
    private val runner: WorkspaceCommandRunner,
    private val checkpointSource: WorkspaceCheckpointSource? = null,
) {

    private data class Baseline(
        val cwd: String,
        val ref: String,
        val untrackedAtStart: Set<String>,
        val turn: Int,
        val startedAt: Long,
        /** true = git 基线；false = 非 git 回退（用检查点）。 */
        val git: Boolean,
    )

    private data class Finished(
        val baseline: Baseline,
        val summary: WorkspaceChangesSummary,
        /** 非 git 回退时预先算好的逐文件 diff（git 模式按需现算）。 */
        val fallbackDiffs: Map<String, WorkspaceFileDiff> = emptyMap(),
    )

    private val baselines = ConcurrentHashMap<Long, Baseline>()
    private val finished = ConcurrentHashMap<Long, Finished>()

    /** 开始一轮：git 工作区记 git 基线；非 git 但配置了检查点来源则进回退模式。 */
    suspend fun begin(conversationId: Long, cwd: String?, turn: Int = 1): Boolean = runCatching {
        if (cwd.isNullOrBlank()) return false
        if (!File(cwd).isDirectory) return false
        val startedAt = System.currentTimeMillis()
        val root = git(conversationId, cwd, "rev-parse --show-toplevel")
        if (!root.ok || root.stdout.isBlank()) {
            // 非 git：有检查点来源才进回退模式，否则明确不支持（不猜、不 silently 空摘要）
            if (checkpointSource == null) return false
            baselines[conversationId] = Baseline(
                cwd = cwd,
                ref = "",
                untrackedAtStart = emptySet(),
                turn = turn,
                startedAt = startedAt,
                git = false,
            )
            finished.remove(conversationId)
            return true
        }
        val stash = git(conversationId, cwd, "stash create kai-turn-baseline")
        val ref = stash.stdout.trim().ifBlank {
            git(conversationId, cwd, "rev-parse HEAD").stdout.trim()
        }
        if (ref.isBlank()) return false
        val untracked = WorkspaceChanges.parseUntracked(
            git(conversationId, cwd, "status --porcelain --untracked-files=all").stdout,
        )
        baselines[conversationId] = Baseline(
            cwd = cwd,
            ref = ref,
            untrackedAtStart = untracked,
            turn = turn,
            startedAt = startedAt,
            git = true,
        )
        finished.remove(conversationId)
        true
    }.getOrDefault(false)

    /** 结束一轮：git 模式走 numstat；回退模式走检查点清单。 */
    suspend fun finish(conversationId: Long): WorkspaceChangesSummary? = runCatching {
        val baseline = baselines.remove(conversationId) ?: return null
        if (baseline.git) finishGit(conversationId, baseline) else finishFromCheckpoints(conversationId, baseline)
    }.getOrNull()

    /** 取摘要里第 [index] 个文件的 diff；越界/不可读返回 null。 */
    suspend fun diffFile(conversationId: Long, index: Int): WorkspaceFileDiff? = runCatching {
        val done = finished[conversationId] ?: return null
        val file = done.summary.files.getOrNull(index) ?: return null
        if (!done.baseline.git) return done.fallbackDiffs[file.path]
        if (file.oversized) return WorkspaceFileDiff.Oversized(file.path, file.display)
        if (file.binary) return WorkspaceFileDiff.Binary(file.path, file.display)

        val out = git(
            conversationId,
            done.baseline.cwd,
            "diff -U3 --no-color ${done.baseline.ref} -- ${quoteArg(file.path)}",
        )
        val hunks = WorkspaceChanges.parseUnifiedDiff(out.stdout)
        if (hunks.isNotEmpty()) {
            return WorkspaceFileDiff.Text(
                path = file.path,
                display = file.display,
                before = true,
                after = true,
                hunks = hunks,
                coarse = false,
            )
        }
        // git diff 为空：可能是本轮新增的未跟踪文件 → 读当前内容构造"全新增"
        val abs = File(done.baseline.cwd, file.path)
        if (!abs.isFile) return null
        if (abs.length() > WorkspaceChanges.MAX_FILE_BYTES) {
            return WorkspaceFileDiff.Oversized(file.path, file.display)
        }
        val bytes = abs.readBytes()
        if (WorkspaceChanges.isBinary(bytes)) return WorkspaceFileDiff.Binary(file.path, file.display)
        val lines = WorkspaceChanges.splitLines(String(bytes, Charsets.UTF_8))
        WorkspaceFileDiff.Text(
            path = file.path,
            display = file.display,
            before = false,
            after = true,
            hunks = listOf(insertHunk(lines)),
            coarse = false,
        )
    }.getOrNull()

    /** 清理某会话的追踪状态（会话删除/收尾时调用）。 */
    fun clear(conversationId: Long) {
        baselines.remove(conversationId)
        finished.remove(conversationId)
    }

    // ---------- git 模式 ----------

    private suspend fun finishGit(conversationId: Long, baseline: Baseline): WorkspaceChangesSummary {
        val changed = ArrayList(
            WorkspaceChanges.parseNumstat(
                git(conversationId, baseline.cwd, "diff --numstat ${baseline.ref} --").stdout,
            ),
        )
        val nowUntracked = WorkspaceChanges.parseUntracked(
            git(conversationId, baseline.cwd, "status --porcelain --untracked-files=all").stdout,
        )
        for (path in nowUntracked - baseline.untrackedAtStart) {
            if (changed.any { it.path == path }) continue
            changed += countNewFile(baseline.cwd, path)
        }
        val files = changed.sortedBy { it.display }.take(WorkspaceChanges.MAX_FILES)
        val summary = WorkspaceChangesSummary(
            turn = baseline.turn,
            cwd = baseline.cwd,
            files = files,
            total = changed.size,
            added = changed.sumOf { it.added },
            deleted = changed.sumOf { it.deleted },
        )
        finished[conversationId] = Finished(baseline, summary)
        return summary
    }

    // ---------- 非 git 回退（检查点） ----------

    private fun finishFromCheckpoints(
        conversationId: Long,
        baseline: Baseline,
    ): WorkspaceChangesSummary? {
        val source = checkpointSource ?: return null
        val refs = source.latestRunFiles(conversationId, baseline.startedAt) ?: return null
        val changed = ArrayList<WorkspaceChangedFile>()
        val diffs = HashMap<String, WorkspaceFileDiff>()
        for (ref in refs.take(WorkspaceChanges.MAX_FILES * 4)) {
            val current = File(ref.path)
            val backup = ref.backupPath?.let(::File)?.takeIf { it.isFile }
            val currentBytes = if (current.isFile) runCatching { current.readBytes() }.getOrNull() else null
            val oversized = (currentBytes?.size ?: 0) > WorkspaceChanges.MAX_FILE_BYTES ||
                (backup?.length() ?: 0) > WorkspaceChanges.MAX_FILE_BYTES
            if (oversized) {
                changed += WorkspaceChangedFile(ref.path, ref.path, 0, 0, oversized = true)
                diffs[ref.path] = WorkspaceFileDiff.Oversized(ref.path, ref.path)
                continue
            }
            val binary = currentBytes?.let(WorkspaceChanges::isBinary) == true
            if (binary) {
                changed += WorkspaceChangedFile(ref.path, ref.path, 0, 0, binary = true)
                diffs[ref.path] = WorkspaceFileDiff.Binary(ref.path, ref.path)
                continue
            }
            val beforeText = backup?.let { runCatching { it.readText() }.getOrNull() }.orEmpty()
            val afterText = currentBytes?.let { String(it, Charsets.UTF_8) }.orEmpty()
            if (beforeText == afterText) continue // 写完又改回去了 → 不算改动
            val beforeLines = WorkspaceChanges.splitLines(beforeText)
            val afterLines = WorkspaceChanges.splitLines(afterText)
            val (hunks, coarse) = WorkspaceChanges.buildHunks(beforeLines, afterLines)
            val added = hunks.sumOf { hunk -> hunk.lines.count { it.startsWith("+") }.toLong() }
            val deleted = hunks.sumOf { hunk -> hunk.lines.count { it.startsWith("-") }.toLong() }
            changed += WorkspaceChangedFile(ref.path, ref.path, added, deleted)
            diffs[ref.path] = WorkspaceFileDiff.Text(
                path = ref.path,
                display = ref.path,
                before = ref.existedBefore,
                after = current.isFile,
                hunks = hunks,
                coarse = coarse,
            )
        }
        val sorted = changed.sortedBy { it.display }.take(WorkspaceChanges.MAX_FILES)
        val summary = WorkspaceChangesSummary(
            turn = baseline.turn,
            cwd = baseline.cwd,
            files = sorted,
            total = changed.size,
            added = changed.sumOf { it.added },
            deleted = changed.sumOf { it.deleted },
        )
        finished[conversationId] = Finished(baseline, summary, diffs)
        return summary
    }

    // ---------- 内部 ----------

    private suspend fun git(conversationId: Long, cwd: String, args: String): WorkspaceCommandOutput =
        runCatching { runner.run(cwd, "git $args") }
            .getOrDefault(WorkspaceCommandOutput(-1, "", "runner failed"))

    private fun quoteArg(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun countNewFile(cwd: String, path: String): WorkspaceChangedFile {
        val abs = File(cwd, path)
        if (!abs.isFile) return WorkspaceChangedFile(path, path, 0, 0)
        if (abs.length() > WorkspaceChanges.MAX_FILE_BYTES) {
            return WorkspaceChangedFile(path, path, 0, 0, oversized = true)
        }
        val bytes = runCatching { abs.readBytes() }.getOrNull()
            ?: return WorkspaceChangedFile(path, path, 0, 0)
        if (WorkspaceChanges.isBinary(bytes)) {
            return WorkspaceChangedFile(path, path, 0, 0, binary = true)
        }
        val lines = WorkspaceChanges.splitLines(String(bytes, Charsets.UTF_8))
        return WorkspaceChangedFile(path, path, added = lines.size.toLong(), deleted = 0)
    }

    private fun insertHunk(lines: List<String>): WorkspaceDiffHunk {
        val body = ArrayList<String>()
        var chars = 0
        for (line in lines) {
            if (chars + line.length > WorkspaceChanges.MAX_DIFF_CHARS) {
                body += "…[diff truncated]"
                break
            }
            body += "+$line"
            chars += line.length + 1
        }
        return WorkspaceDiffHunk(
            oldStart = 1,
            oldLines = 0,
            newStart = 1,
            newLines = lines.size,
            lines = body,
        )
    }
}
