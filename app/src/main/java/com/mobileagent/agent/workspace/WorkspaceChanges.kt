package com.mobileagent.agent.workspace

import java.io.File

/**
 * 工作区变更（移植自 DeepSeek Harness `packages/deliverables` 的
 * `WorkspaceChangedFile` / `WorkspaceChangesSummary` / `WorkspaceFileDiff` 设计，MIT；
 * 见 `THIRD_PARTY_NOTICES.md` 与 `docs/DESIGN-WORKSPACE-CHANGES.md`）。
 *
 * KAI 版按 git 工作区实现：轮开始记基线（stash create / HEAD）+ 已有未跟踪文件集合，
 * 轮结束用 `git diff --numstat` 对比得到变更清单；逐文件 diff 用 `git diff -U3` 或文件读取。
 * 非 git 工作区 v1 不支持（返回 null，不猜）。
 */

/** 一个改动的文件（行数为 0 的文件可能是二进制/超大）。 */
data class WorkspaceChangedFile(
    /** 相对工作区的路径（或工作区外的绝对路径），统一 '/' 分隔。 */
    val path: String,
    /** 排序/展示用：主要就是 path（保留字段便于以后 `../`、`~` 归一）。 */
    val display: String,
    val added: Long,
    val deleted: Long,
    val binary: Boolean = false,
    val oversized: Boolean = false,
)

/** 一轮的改动摘要。 */
data class WorkspaceChangesSummary(
    val turn: Int,
    val cwd: String,
    val files: List<WorkspaceChangedFile>,
    /** 完整文件数（含被 maxFiles 截掉的）。 */
    val total: Int,
    val added: Long,
    val deleted: Long,
)

/** unified diff 的一个 hunk（3 行上下文；每行保留 '+'/'-'/空格前缀）。 */
data class WorkspaceDiffHunk(
    val oldStart: Int,
    val oldLines: Int,
    val newStart: Int,
    val newLines: Int,
    val lines: List<String>,
)

/** 单个文件的 diff 结果。 */
sealed interface WorkspaceFileDiff {
    data class Text(
        val path: String,
        val display: String,
        val before: Boolean,
        val after: Boolean,
        val hunks: List<WorkspaceDiffHunk>,
        /** 行数比较超限/超时 → 所有行按"整体替换"展示。 */
        val coarse: Boolean,
    ) : WorkspaceFileDiff

    data class Binary(val path: String, val display: String) : WorkspaceFileDiff
    data class Oversized(val path: String, val display: String) : WorkspaceFileDiff
}

object WorkspaceChanges {

    /** 每个会话最近一轮的改动摘要（UI/后续交付卡片读取；按会话隔离）。 */
    private val latestByConversation = java.util.concurrent.ConcurrentHashMap<Long, WorkspaceChangesSummary>()

    fun putLatest(conversationId: Long, summary: WorkspaceChangesSummary) {
        latestByConversation[conversationId] = summary
    }

    fun latest(conversationId: Long): WorkspaceChangesSummary? = latestByConversation[conversationId]

    fun clearLatest(conversationId: Long) {
        latestByConversation.remove(conversationId)
    }

    const val MAX_FILES = 200
    const val MAX_FILE_BYTES = 2 * 1024 * 1024
    const val MAX_DIFF_CHARS = 40_000
    const val MAX_DIFF_LINES = 4_000
    const val CONTEXT_LINES = 3

    /** 解析 `git diff --numstat`（二进制文件显示 `-`）。 */
    fun parseNumstat(output: String): List<WorkspaceChangedFile> {
        if (output.isBlank()) return emptyList()
        val result = ArrayList<WorkspaceChangedFile>()
        for (raw in output.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (line.isBlank()) continue
            val parts = line.split('\t')
            if (parts.size < 3) continue
            val addedRaw = parts[0].trim()
            val deletedRaw = parts[1].trim()
            // 重命名：`old => new` / `a/{b => c}/d`；取箭头右侧作为展示路径
            val rawPath = parts.drop(2).joinToString("\t")
            val path = normalizeRenamePath(rawPath)
            if (path.isBlank()) continue
            val binary = addedRaw == "-" || deletedRaw == "-"
            result += WorkspaceChangedFile(
                path = path,
                display = path,
                added = addedRaw.toLongOrNull() ?: 0,
                deleted = deletedRaw.toLongOrNull() ?: 0,
                binary = binary,
            )
        }
        return result
    }

    private fun normalizeRenamePath(raw: String): String {
        var p = raw
        // 先处理 git 的 `a/{old => new}/b` 花括号形态（箭头可能出现在花括号里）
        if (p.contains('{') && p.contains('}')) {
            p = p.replace(Regex("\\{[^}]*=>\\s*([^}]*)}"), "$1")
        } else {
            val arrow = p.lastIndexOf(" => ")
            if (arrow >= 0) p = p.substring(arrow + 4)
        }
        return p.replace("//", "/").trim().trim('"')
    }

    /** 解析 `git status --porcelain --untracked-files=all` 里的未跟踪路径（`?? path`）。 */
    fun parseUntracked(output: String): Set<String> {
        if (output.isBlank()) return emptySet()
        val result = LinkedHashSet<String>()
        for (raw in output.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (line.length < 4) continue
            if (!line.startsWith("?? ")) continue
            var path = line.substring(3).trim()
            if (path.length >= 2 && path.startsWith('"') && path.endsWith('"')) {
                path = path.substring(1, path.length - 1)
            }
            if (path.isNotBlank()) result += path
        }
        return result
    }

    /** 文件是否二进制（含 NUL 字节）。 */
    fun isBinary(bytes: ByteArray): Boolean = bytes.any { it == 0.toByte() }

    /** 按 '\n' 切行（保留空行；末尾换行不额外多算一行）。 */
    fun splitLines(text: String): List<String> =
        if (text.isEmpty()) emptyList() else text.split('\n').let { lines ->
            if (lines.isNotEmpty() && lines.last().isEmpty()) lines.dropLast(1) else lines
        }

    /** 文件字节 → 行文本；超大/二进制返回 null 由调用方标记。 */
    fun readTextLines(file: File): Pair<List<String>, Boolean>? {
        if (!file.isFile) return null
        if (file.length() > MAX_FILE_BYTES) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (isBinary(bytes)) return null
        return String(bytes, Charsets.UTF_8).let { splitLines(it) to false }
    }

    /**
     * 纯文本 diff → hunks（带 [context] 行上下文；改动间隔 ≤ 2*context 时合并）。
     * 超过行数/规模上限时退化为"整体替换"一个 hunk（coarse）。
     */
    fun buildHunks(
        before: List<String>,
        after: List<String>,
        context: Int = CONTEXT_LINES,
    ): Pair<List<WorkspaceDiffHunk>, Boolean> {
        if (before.size > MAX_DIFF_LINES || after.size > MAX_DIFF_LINES ||
            before.size.toLong() * after.size.toLong() > 2_000_000L
        ) {
            return listOf(coarseHunk(before, after)) to true
        }
        val ops = diffOps(before, after)
        if (ops.isEmpty()) return emptyList<WorkspaceDiffHunk>() to false

        // 把编辑脚本切成若干"改动块"，前后各补 context 行，再合并重叠块
        val runs = ArrayList<IntRange>() // 在 ops 中的索引区间
        var i = 0
        while (i < ops.size) {
            if (ops[i].kind == OpKind.EQUAL) { i++; continue }
            var j = i
            while (j + 1 < ops.size && ops[j + 1].kind != OpKind.EQUAL) j++
            runs += i..j
            i = j + 1
        }

        val hunks = ArrayList<WorkspaceDiffHunk>()
        var runIdx = 0
        while (runIdx < runs.size) {
            var start = (runs[runIdx].first - context).coerceAtLeast(0)
            var end = (runs[runIdx].last + context).coerceAtMost(ops.lastIndex)
            var next = runIdx + 1
            while (next < runs.size && runs[next].first <= end + 1) {
                end = (runs[next].last + context).coerceAtMost(ops.lastIndex)
                next++
            }
            val segment = ops.subList(start, end + 1)
            hunks += hunkFromOps(segment, context)
            runIdx = next
            if (hunks.size >= MAX_FILES) break
        }
        return hunks to false
    }

    /** 退化：整文件按"删除旧行 + 增加新行"展示，行数受 MAX_DIFF_CHARS 截断。 */
    fun coarseHunk(before: List<String>, after: List<String>): WorkspaceDiffHunk {
        val lines = ArrayList<String>()
        before.take(MAX_DIFF_LINES).forEach { lines += "-$it" }
        after.take(MAX_DIFF_LINES).forEach { lines += "+$it" }
        val capped = capLines(lines)
        return WorkspaceDiffHunk(
            oldStart = if (before.isEmpty()) 1 else 1,
            oldLines = before.size,
            newStart = if (after.isEmpty()) 1 else 1,
            newLines = after.size,
            lines = capped,
        )
    }

    private fun capLines(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        var chars = 0
        for (line in lines) {
            if (chars + line.length > MAX_DIFF_CHARS) {
                out += "…[diff truncated]"
                break
            }
            out += line
            chars += line.length + 1
        }
        return out
    }

    private fun hunkFromOps(segment: List<Op>, context: Int): WorkspaceDiffHunk {
        var oldStart = -1
        var newStart = -1
        var oldCount = 0
        var newCount = 0
        val lines = ArrayList<String>()
        for (op in segment) {
            when (op.kind) {
                OpKind.EQUAL -> {
                    if (oldStart < 0) { oldStart = op.oldIndex + 1; newStart = op.newIndex + 1 }
                    lines += " ${op.text}"
                    oldCount++; newCount++
                }
                OpKind.DELETE -> {
                    if (oldStart < 0) { oldStart = op.oldIndex + 1; newStart = op.newIndex + 1 }
                    lines += "-${op.text}"
                    oldCount++
                }
                OpKind.INSERT -> {
                    if (oldStart < 0) { oldStart = op.oldIndex + 1; newStart = op.newIndex + 1 }
                    lines += "+${op.text}"
                    newCount++
                }
            }
        }
        return WorkspaceDiffHunk(
            oldStart = if (oldStart < 0) 1 else oldStart,
            oldLines = oldCount,
            newStart = if (newStart < 0) 1 else newStart,
            newLines = newCount,
            lines = capLines(lines),
        )
    }

    private enum class OpKind { EQUAL, DELETE, INSERT }

    private data class Op(val kind: OpKind, val text: String, val oldIndex: Int, val newIndex: Int)

    /** LCS 编辑脚本（O(n*m)，受 buildHunks 的上限保护）。 */
    private fun diffOps(a: List<String>, b: List<String>): List<Op> {
        val n = a.size
        val m = b.size
        val lcs = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1
                else maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
        }
        val ops = ArrayList<Op>(n + m)
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                a[i] == b[j] -> { ops += Op(OpKind.EQUAL, a[i], i, j); i++; j++ }
                lcs[i + 1][j] >= lcs[i][j + 1] -> { ops += Op(OpKind.DELETE, a[i], i, j); i++ }
                else -> { ops += Op(OpKind.INSERT, b[j], i, j); j++ }
            }
        }
        while (i < n) { ops += Op(OpKind.DELETE, a[i], i, j); i++ }
        while (j < m) { ops += Op(OpKind.INSERT, b[j], i, j); j++ }
        return ops
    }

    /**
     * 解析 `git diff -U3 --no-color` 的输出为 hunks。
     * 只取每个 `@@ -a,b +c,d @@` 到下一个 hunk 头之间的内容。
     */
    fun parseUnifiedDiff(output: String): List<WorkspaceDiffHunk> {
        if (output.isBlank()) return emptyList()
        val header = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@")
        val hunks = ArrayList<WorkspaceDiffHunk>()
        var current: WorkspaceDiffHunk? = null
        var body = ArrayList<String>()
        fun flush() {
            current?.let { h -> hunks += h.copy(lines = capLines(body)) }
            body = ArrayList()
        }
        for (raw in output.lineSequence()) {
            val line = raw.trimEnd('\r')
            val match = header.find(line)
            if (match != null) {
                flush()
                val oldStart = match.groupValues[1].toIntOrNull() ?: 1
                val oldLines = match.groupValues[2].toIntOrNull() ?: 1
                val newStart = match.groupValues[3].toIntOrNull() ?: 1
                val newLines = match.groupValues[4].toIntOrNull() ?: 1
                current = WorkspaceDiffHunk(oldStart, oldLines, newStart, newLines, emptyList())
                continue
            }
            if (current == null) continue
            if (line.startsWith("diff --git ") || line.startsWith("index ") ||
                line.startsWith("--- ") || line.startsWith("+++ ") ||
                line.startsWith("new file mode") || line.startsWith("deleted file mode")
            ) continue
            body += line
        }
        flush()
        return hunks
    }
}
