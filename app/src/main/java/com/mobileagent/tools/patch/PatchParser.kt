package com.mobileagent.tools.patch

import java.io.File

/** 补丁格式错误（解析阶段：这段文本不是合法的 unified diff）。 */
class PatchFormatException(message: String) : Exception(message)

/** 补丁与磁盘内容不一致（应用阶段：上下文行对不上、文件不存在、路径越界等）。 */
class PatchConflictException(message: String) : Exception(message)

/**
 * `apply_patch` 的**纯逻辑**（与 Android 无关，单测直接覆盖）：
 *
 * 1. [parse]：解析多文件 unified diff（`--- /dev/null` 新增、`+++ /dev/null` 删除、
 *    多个 `@@ -l,c +l,c @@` 块、`\ No newline at end of file`）；
 * 2. [applyTo]：**先全量校验、再落盘**——任何一个 hunk 对不上就一个字节都不写，
 *    写盘中途失败会回滚已经写过的文件（原子性）；
 * 3. 路径安全：[resolveTarget] 严格拒绝 `..` 越界与越出 base 的绝对路径。
 *
 * 为什么拆出来：真正决定"会不会把用户文件改坏"的是 hunk 匹配与原子性，
 * 这两条必须有单测锁住，不能只靠真机点按。
 */
object PatchParser {

    private const val DEV_NULL = "/dev/null"

    /** 一个文件补丁的类型。 */
    enum class Kind { MODIFY, ADD, DELETE }

    /** hunk 里的一行：`' '`=上下文、`'-'`=删除、`'+'`=新增。 */
    data class HunkLine(val type: Char, val text: String)

    /** 一个 `@@ -l,c +l,c @@` 块。 */
    data class Hunk(
        val oldStart: Int,
        val oldCount: Int,
        val newStart: Int,
        val newCount: Int,
        val lines: List<HunkLine>,
        /** 该 hunk 末尾是否有 `\ No newline at end of file`。 */
        val noNewlineAtEnd: Boolean = false,
    )

    /** 一个文件的补丁。 */
    data class FilePatch(
        /** `---` 后的路径；新增文件为 null（/dev/null）。 */
        val oldPath: String?,
        /** `+++` 后的路径；删除文件为 null（/dev/null）。 */
        val newPath: String?,
        /** 目标相对路径（新增取 +++，其余取 ---）。 */
        val path: String,
        val kind: Kind,
        val hunks: List<Hunk>,
    ) {
        val added: Int get() = hunks.sumOf { h -> h.lines.count { it.type == '+' } }
        val removed: Int get() = hunks.sumOf { h -> h.lines.count { it.type == '-' } }
    }

    // ------------------------------------------------------------ 解析

    data class Parsed(val patches: List<FilePatch> = emptyList(), val error: String? = null)

    /** 解析多文件补丁；格式错误抛 [PatchFormatException]（供单测/调用方捕获）。 */
    fun parse(patch: String): List<FilePatch> {
        val parsed = parseSafely(patch)
        parsed.error?.let { throw PatchFormatException(it) }
        return parsed.patches
    }

    /** 不抛异常的解析（工具层用：错误直接回给模型）。 */
    fun parseSafely(patch: String): Parsed {
        if (patch.isBlank()) {
            return Parsed(error = "patch 为空：需要一段 unified diff（---/+++ 文件头 + @@ hunk）")
        }
        return try {
            Parsed(parseInternal(patch))
        } catch (e: PatchFormatException) {
            Parsed(error = e.message ?: "补丁格式错误")
        } catch (e: Exception) {
            Parsed(error = "补丁格式错误：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun parseInternal(patch: String): List<FilePatch> {
        // 末尾换行不是 hunk 的一行：不去掉的话，被截断的补丁最后那个空串会被当成
        // "空 context 行" 把 hunk 计数凑满，截断错误就被吞掉了。
        val normalized = patch.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
        val lines = normalized.split('\n')
        val out = ArrayList<FilePatch>()
        var pendingOld: String? = null
        var pendingNew: String? = null
        var haveHeader = false
        var renameOrCopy = false
        var hunks = ArrayList<Hunk>()

        fun flushPending() {
            if (!haveHeader) return
            val oldPath = pendingOld
            val newPath = pendingNew
            val kind = when {
                oldPath == null && newPath == null -> Kind.MODIFY
                oldPath == null -> Kind.ADD
                newPath == null -> Kind.DELETE
                else -> Kind.MODIFY
            }
            val path = newPath ?: oldPath ?: ""
            if (path.isBlank()) throw PatchFormatException("补丁里的文件路径为空（---/+++ 头）")
            if (newPath != null && oldPath != null && newPath != oldPath) {
                throw PatchFormatException(
                    "不支持重命名补丁：$oldPath → $newPath（请拆成删除 + 新增两个补丁块）",
                )
            }
            if (renameOrCopy) {
                throw PatchFormatException("不支持重命名/复制补丁（rename/copy），请拆成删除 + 新增")
            }
            if (hunks.isEmpty()) {
                throw PatchFormatException("文件 $oldPath${newPath ?: ""} 没有任何 @@ hunk（补丁可能被截断）")
            }
            out.add(
                FilePatch(
                    oldPath = oldPath,
                    newPath = newPath,
                    path = path,
                    kind = kind,
                    hunks = hunks.toList(),
                ),
            )
            pendingOld = null
            pendingNew = null
            haveHeader = false
            renameOrCopy = false
            hunks = ArrayList()
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.startsWith("diff --git ") || line.startsWith("diff --cc ") || line.startsWith("diff --combined ") -> {
                    flushPending()
                    i++
                }

                line.startsWith("--- ") -> {
                    flushPending()
                    val next = lines.getOrNull(i + 1)
                    if (next == null || !next.startsWith("+++ ")) {
                        throw PatchFormatException(
                            "第 ${i + 1} 行是 --- 文件头，但下一行不是 +++ 头（unified diff 需要成对出现）",
                        )
                    }
                    val old = headerPath(line.substring(4))
                    val nw = headerPath(next.substring(4))
                    pendingOld = if (old == DEV_NULL) null else old
                    pendingNew = if (nw == DEV_NULL) null else nw
                    haveHeader = true
                    i += 2
                }

                line.startsWith("@@") -> {
                    if (!haveHeader) {
                        throw PatchFormatException("第 ${i + 1} 行出现 @@ hunk，但前面没有 ---/+++ 文件头")
                    }
                    val (hunk, consumed) = parseHunk(lines, i)
                    hunks.add(hunk)
                    i += consumed
                }

                line.startsWith("new file mode") || line.startsWith("deleted file mode") ||
                    line.startsWith("index ") || line.startsWith("old mode") || line.startsWith("new mode") ||
                    line.startsWith("similarity index") || line.startsWith("dissimilarity index") ||
                    line.isBlank() -> i++

                line.startsWith("rename from") || line.startsWith("rename to") ||
                    line.startsWith("copy from") || line.startsWith("copy to") -> {
                    renameOrCopy = true
                    i++
                }

                line.startsWith("GIT binary patch") || line.startsWith("Binary files ") -> {
                    throw PatchFormatException("不支持二进制补丁：只接受文本 unified diff")
                }

                line.startsWith("\\ No newline at end of file") -> i++

                else -> throw PatchFormatException(
                    "无法识别的补丁行（第 ${i + 1} 行）：${line.take(120)}",
                )
            }
        }
        flushPending()
        if (out.isEmpty()) {
            throw PatchFormatException("没有解析到任何文件补丁：需要 ---/+++ 文件头与 @@ hunk")
        }
        return out
    }

    // 2026-10-30 容错：允许裸 `@@`、缺计数、`@@` 后不带第二个 `@@` 的写法（真机两次撞到）。
    private val HUNK_HEADER = Regex("""^@@(?:\s+-(\d+)(?:,(\d+))?)?(?:\s+\+(\d+)(?:,(\d+))?)?(?:\s*@@)?(.*)$""")

    /** 解析一个 hunk；返回 hunk 与它占用的行数。 */
    private fun parseHunk(lines: List<String>, startAt: Int): Pair<Hunk, Int> {
        val header = lines[startAt]
        val match = HUNK_HEADER.matchEntire(header)
            ?: throw PatchFormatException("hunk 头格式不对（第 ${startAt + 1} 行）：$header")
        // 2026-10-30 容错：不再强求 `-a,b +c,d` 的精确计数。模型常写裸 `@@`、漏计数、
        // 或把行数错一行（真机日志两次：一次裸 @@、一次声明 -32 +44 实际 -32 +45）。
        // 计数只作提示，**以实际 body 为准**；应用阶段仍逐行校验上下文，
        // 写错会明确报"上下文不匹配"，不会把文件改坏。
        val oldStart = match.groupValues[1].toIntOrNull() ?: 0
        val newStart = match.groupValues[3].toIntOrNull() ?: 0

        val body = ArrayList<HunkLine>()
        var oldSeen = 0
        var newSeen = 0
        var noNewline = false
        var j = startAt + 1
        while (j < lines.size) {
            val line = lines[j]
            // 遇到下一个 hunk/文件头就结束；不再用声明计数当终止条件（计数可能写错）。
            if (line.startsWith("@@") || line.startsWith("--- ") || line.startsWith("+++ ") ||
                line.startsWith("diff ") || line.startsWith("Index: ")
            ) {
                break
            }
            when {
                line.startsWith("\\") -> {
                    noNewline = true
                    j++
                }

                line.isEmpty() -> {
                    // 容忍被编辑器吃掉行尾空格的 context 空行（正常写法是单个空格）
                    body.add(HunkLine(' ', ""))
                    oldSeen++
                    newSeen++
                    j++
                }

                line[0] == ' ' -> {
                    body.add(HunkLine(' ', line.substring(1)))
                    oldSeen++
                    newSeen++
                    j++
                }

                line[0] == '-' -> {
                    body.add(HunkLine('-', line.substring(1)))
                    oldSeen++
                    j++
                }

                line[0] == '+' -> {
                    body.add(HunkLine('+', line.substring(1)))
                    newSeen++
                    j++
                }

                else -> break
            }
        }
        // 以实际 body 计数为准；声明计数写错不再让整份补丁失败（上下文校验兜底）。
        return Hunk(oldStart, oldSeen, newStart, newSeen, body, noNewline) to (j - startAt)
    }

    /** 解析 `--- a/path`、`+++ b/path` 里的路径：去 tab 时间戳、去引号、剥一层 `a/` `b/`。 */
    fun headerPath(raw: String): String {
        var s = raw.trim()
        val tab = s.indexOf('\t')
        if (tab >= 0) s = s.substring(0, tab).trim()
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = unquoteGitString(s)
        }
        return when {
            s == DEV_NULL -> s
            s.startsWith("a/") || s.startsWith("b/") -> s.substring(2)
            s.startsWith("./") -> s.substring(2)
            else -> s
        }
    }

    /** git 的 C 风格引号字符串（路径含空格/特殊字符时会加引号）。 */
    private fun unquoteGitString(quoted: String): String {
        val sb = StringBuilder()
        var i = 1
        val end = quoted.length - 1
        while (i < end) {
            val c = quoted[i]
            if (c == '\\' && i + 1 < end) {
                when (val n = quoted[i + 1]) {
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

    // ------------------------------------------------------------ 应用

    /** 应用结果：成功时 [files]/[diff] 可供工具卡展示；失败时 [error] 是给模型的具体原因。 */
    data class ApplyResult(
        val files: List<FileOutcome> = emptyList(),
        val diff: String = "",
        val dryRun: Boolean = false,
        val error: String? = null,
    ) {
        val ok: Boolean get() = error == null
    }

    /** 单个文件的最终结果（M/A/D 与增删行数）。 */
    data class FileOutcome(val path: String, val kind: Kind, val added: Int, val removed: Int)

    /** base_dir 解析结果。 */
    data class BaseResult(val dir: File? = null, val error: String? = null)

    /**
     * 应用补丁：**先全部规划并逐 hunk 校验**，全部通过后才写盘；写盘中途失败会回滚。
     *
     * @param root 补丁根目录（base_dir 已解析好）
     * @param dryRun 只校验不写盘
     * @param beforeWrite 每个文件真正写盘前的钩子（工具层用它做检查点/备份）
     */
    fun applyTo(
        root: File,
        patches: List<FilePatch>,
        dryRun: Boolean = false,
        beforeWrite: ((File, Boolean) -> Unit)? = null,
    ): ApplyResult {
        if (patches.isEmpty()) return ApplyResult(error = "没有可应用的补丁")
        val base = runCatching { root.canonicalFile }.getOrElse {
            return ApplyResult(error = "无法解析补丁根目录：${root.path}（${it.message ?: it.javaClass.simpleName}）")
        }
        if (base.exists() && !base.isDirectory) {
            return ApplyResult(error = "补丁根目录不是文件夹：${base.path}")
        }
        val planned = try {
            planAll(base, patches)
        } catch (e: PatchConflictException) {
            return ApplyResult(error = e.message ?: "补丁与磁盘内容不一致")
        } catch (e: Exception) {
            return ApplyResult(error = "应用补丁失败：${e.message ?: e.javaClass.simpleName}")
        }
        val outcomes = planned.map {
            FileOutcome(it.patch.path, it.patch.kind, it.patch.added, it.patch.removed)
        }
        val diffText = renderDiff(patches)
        if (dryRun) return ApplyResult(outcomes, diffText, dryRun = true)

        val written = ArrayList<PlannedFile>(planned.size)
        try {
            planned.forEach { p ->
                beforeWrite?.invoke(p.target, p.existedBefore)
                if (p.delete) {
                    if (!p.target.delete()) {
                        throw PatchConflictException("删除失败：${p.patch.path}（权限不足？）")
                    }
                } else {
                    atomicWrite(p.target, p.newContent)
                }
                written.add(p)
            }
        } catch (e: Exception) {
            rollback(written)
            return ApplyResult(
                error = "写入失败（已回滚本次已写文件）：${e.message ?: e.javaClass.simpleName}",
            )
        }
        return ApplyResult(outcomes, diffText)
    }

    private data class PlannedFile(
        val patch: FilePatch,
        val target: File,
        val existedBefore: Boolean,
        val oldContent: String?,
        val newContent: String,
        val delete: Boolean,
    )

    private fun planAll(base: File, patches: List<FilePatch>): List<PlannedFile> {
        val planned = ArrayList<PlannedFile>(patches.size)
        val seen = HashMap<String, String>(patches.size)
        patches.forEach { patch ->
            val target = resolveTarget(base, patch.path)
                ?: throw PatchConflictException(
                    "路径越界：${patch.path} 解析后不在 ${base.path} 内（补丁里的路径必须是相对路径，" +
                        "且不能包含 ..）",
                )
            val canonical = runCatching { target.canonicalPath }.getOrElse { target.absolutePath }
            seen.put(canonical, patch.path)?.let { first ->
                throw PatchConflictException(
                    "补丁里同一个文件出现了多次：${patch.path}（也写作 $first）；请合并成一个补丁块",
                )
            }
            planned.add(planFile(patch, target))
        }
        return planned
    }

    private fun planFile(patch: FilePatch, target: File): PlannedFile {
        val existed = target.isFile
        val oldContent: String? = if (existed) {
            runCatching { target.readText() }.getOrElse {
                throw PatchConflictException(
                    "无法读取 ${patch.path} 的当前内容：${it.message ?: it.javaClass.simpleName}",
                )
            }
        } else {
            null
        }
        when (patch.kind) {
            Kind.ADD -> if (existed) {
                throw PatchConflictException(
                    "新增文件已存在：${patch.path}（新增补丁不能覆盖已有文件；要修改请用普通 @@ hunk）",
                )
            }

            Kind.DELETE -> if (!existed) {
                throw PatchConflictException("要删除的文件不存在：${patch.path}（补丁与磁盘不一致）")
            }

            Kind.MODIFY -> if (!existed) {
                throw PatchConflictException(
                    "文件不存在：${patch.path}（要新建文件请用 --- /dev/null 的新增补丁）",
                )
            }
        }
        val (oldLines, oldTrailing) = splitLines(oldContent ?: "")
        // 2026-10-27 真机：Windows 同步/拷进来的文件常是 CRLF，而模型补丁按 LF 写，
        // 逐字节比较会全部失败（真机实测模型被迫先用 shell 去 CR，浪费 3 步）。
        // 这里统一按"行内容忽略尾部 \r"校验；写回时保持文件原来的换行风格。
        val crlf = oldContent?.contains("\r\n") == true
        val newLines = ArrayList<String>(oldLines.size)
        var cursor = 0
        patch.hunks.forEachIndexed { hunkIndex, hunk ->
            val startIndex = if (hunk.oldCount == 0) hunk.oldStart else hunk.oldStart - 1
            if (startIndex < cursor) {
                throw PatchConflictException(
                    "hunk 位置错误：${patch.path} 第 ${hunkIndex + 1} 个 hunk 起点（第 ${startIndex + 1} 行）" +
                        "早于上一个 hunk 的结束位置（第 ${cursor + 1} 行）",
                )
            }
            if (startIndex > oldLines.size) {
                throw PatchConflictException(
                    "hunk 越界：${patch.path} 第 ${hunkIndex + 1} 个 hunk 从第 ${startIndex + 1} 行开始，" +
                        "但文件只有 ${oldLines.size} 行",
                )
            }
            while (cursor < startIndex) {
                newLines.add(stripCr(oldLines[cursor]))
                cursor++
            }
            hunk.lines.forEachIndexed { lineIndex, hl ->
                when (hl.type) {
                    ' ' -> {
                        val actual = oldLines.getOrNull(cursor)
                        if (actual == null || stripCr(actual) != stripCr(hl.text)) {
                            throw conflict(patch, hunkIndex, lineIndex, hl, actual, cursor)
                        }
                        newLines.add(stripCr(actual))
                        cursor++
                    }

                    '-' -> {
                        val actual = oldLines.getOrNull(cursor)
                        if (actual == null || stripCr(actual) != stripCr(hl.text)) {
                            throw conflict(patch, hunkIndex, lineIndex, hl, actual, cursor)
                        }
                        cursor++
                    }

                    '+' -> newLines.add(stripCr(hl.text))

                    else -> throw PatchConflictException(
                        "内部错误：未知的 hunk 行类型 '${hl.type}'（${patch.path}）",
                    )
                }
            }
        }
        while (cursor < oldLines.size) {
            newLines.add(stripCr(oldLines[cursor]))
            cursor++
        }
        if (patch.kind == Kind.DELETE && newLines.isNotEmpty()) {
            throw PatchConflictException(
                "删除补丁没有覆盖整个文件：${patch.path}（还剩 ${newLines.size} 行未删除，补丁与磁盘不一致）",
            )
        }
        val trailing = newTrailingNewline(patch, oldLines.size, oldTrailing)
        val newContent = if (newLines.isEmpty()) {
            ""
        } else {
            val newline = if (crlf) "\r\n" else "\n"
            newLines.joinToString(newline) + if (trailing) newline else ""
        }
        return PlannedFile(
            patch = patch,
            target = target,
            existedBefore = existed,
            oldContent = oldContent,
            newContent = newContent,
            delete = patch.kind == Kind.DELETE,
        )
    }

    private fun conflict(
        patch: FilePatch,
        hunkIndex: Int,
        lineIndex: Int,
        expected: HunkLine,
        actual: String?,
        atLineIndex: Int,
    ): PatchConflictException {
        val role = when (expected.type) {
            '-' -> "要删除的行"
            ' ' -> "上下文行"
            else -> "新增行"
        }
        val actualText = actual?.let { "「$it」" } ?: "<文件已结束，没有这一行>"
        return PatchConflictException(
            "补丁不匹配：${patch.path}\n" +
                "  位置：第 ${hunkIndex + 1} 个 hunk 的第 ${lineIndex + 1} 行（文件第 ${atLineIndex + 1} 行）\n" +
                "  期望（$role）：「${expected.text}」\n" +
                "  实际：$actualText\n" +
                "  提示：先 read_file 确认当前内容，或按最新内容重新生成补丁；本次没有写入任何文件。",
        )
    }

    /** 新文件的末尾是否带换行：以补丁里的 `\ No newline at end of file` 与 hunk 覆盖范围为准。 */
    private fun newTrailingNewline(patch: FilePatch, oldLineCount: Int, oldTrailing: Boolean): Boolean {
        if (patch.kind == Kind.DELETE) return true
        val last = patch.hunks.last()
        val lastBody = last.lines.lastOrNull()
        val noNewline = last.noNewlineAtEnd && lastBody != null && lastBody.type != '-'
        if (patch.kind == Kind.ADD) return !noNewline
        val reachesEof = if (last.oldCount == 0) {
            last.oldStart >= oldLineCount
        } else {
            last.oldStart - 1 + last.oldCount >= oldLineCount
        }
        return if (reachesEof) !noNewline else oldTrailing
    }

    /** 文本 → 行列表 + 末尾是否有换行（CRLF 的 `\r` 保留在行内，保证逐字匹配）。 */
    fun splitLines(content: String): Pair<List<String>, Boolean> {
        if (content.isEmpty()) return emptyList<String>() to false
        return if (content.endsWith("\n")) {
            content.dropLast(1).split('\n') to true
        } else {
            content.split('\n') to false
        }
    }

    /** 行尾 CR（CRLF 文件）在 patch 校验时忽略；写回时按文件原风格统一。 */
    private fun stripCr(line: String): String = line.removeSuffix("\r")

    /** 原子写：同目录临时文件 + rename；rename 不可用时退回直接写。 */
    private fun atomicWrite(target: File, content: String) {
        val parent = target.parentFile
        parent?.mkdirs()
        if (parent == null) {
            target.writeText(content, Charsets.UTF_8)
            return
        }
        val tmp = File(parent, ".${target.name}.applypatch-${System.nanoTime()}.tmp")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** 写盘中途失败：把已经写过的文件恢复原状（后写的先恢复）。 */
    private fun rollback(written: List<PlannedFile>) {
        written.asReversed().forEach { p ->
            runCatching {
                when {
                    p.delete -> {
                        p.target.parentFile?.mkdirs()
                        p.target.writeText(p.oldContent ?: "", Charsets.UTF_8)
                    }

                    p.existedBefore -> {
                        p.target.parentFile?.mkdirs()
                        p.target.writeText(p.oldContent ?: "", Charsets.UTF_8)
                    }

                    else -> {
                        p.target.delete()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 路径

    /**
     * 解析 base_dir：相对路径必须落在工作区内；绝对路径按字面使用（补丁文件仍受 [resolveTarget] 约束）。
     */
    fun resolveBase(workspaceRoot: File, baseDirArg: String?): BaseResult {
        val root = runCatching { workspaceRoot.canonicalFile }.getOrElse {
            return BaseResult(error = "无法解析工作区：${workspaceRoot.path}")
        }
        val raw = baseDirArg?.trim().orEmpty()
        if (raw.isEmpty()) return BaseResult(dir = root)
        // 设备上 "/..." 就是绝对路径；Windows 单测里 File.isAbsolute 也能认盘符路径。
        val absolute = raw.startsWith("/") || runCatching { File(raw).isAbsolute }.getOrDefault(false)
        val candidate = if (absolute) File(raw) else File(root, raw)
        val dir = runCatching { candidate.canonicalFile }.getOrElse {
            return BaseResult(error = "无法解析 base_dir：$raw")
        }
        if (dir.exists() && !dir.isDirectory) {
            return BaseResult(error = "base_dir 不是文件夹：${dir.path}")
        }
        if (!absolute && !isInside(root, dir)) {
            return BaseResult(error = "base_dir 越界：$raw 不在工作区 ${root.path} 内")
        }
        return BaseResult(dir = dir)
    }

    /**
     * 补丁里的相对路径 → 目标文件；越界（含 `..`、绝对路径跑到 base 外、符号链接逃逸）返回 null。
     */
    fun resolveTarget(baseDir: File, patchPath: String): File? {
        val normalized = patchPath.replace('\\', '/').trim()
        if (normalized.isEmpty() || normalized == "/" || normalized == ".") return null
        if (normalized.contains('\u0000')) return null
        val base = runCatching { baseDir.canonicalFile }.getOrNull() ?: return null
        var relative = normalized
        // 补丁里的路径按 POSIX 语义判绝对（设备上 "/..." 就是绝对路径）：
        // 绝对路径只有落在 base 内才允许，否则一律拒绝。
        if (normalized.startsWith("/")) {
            val basePath = base.path.replace('\\', '/').trimEnd('/')
            val prefix = "$basePath/"
            if (!relative.startsWith(prefix)) return null
            relative = relative.removePrefix(prefix)
        }
        val segments = relative.split('/')
        if (segments.any { it == ".." }) return null
        val cleaned = segments.filter { it.isNotEmpty() && it != "." }
        if (cleaned.isEmpty()) return null
        val target = File(base, cleaned.joinToString("/"))
        val canonical = runCatching { target.canonicalPath }.getOrNull() ?: return null
        val rootPath = base.canonicalPath
        val prefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
        if (!canonical.startsWith(prefix)) return null
        return File(canonical)
    }

    /** [target] 是否在 [root] 内（canonical 比较；含 root 本身）。 */
    fun isInside(root: File, target: File): Boolean {
        val r = runCatching { root.canonicalPath }.getOrNull() ?: return false
        val t = runCatching { target.canonicalPath }.getOrNull() ?: return false
        if (r == t) return true
        val prefix = if (r.endsWith(File.separator)) r else r + File.separator
        return t.startsWith(prefix)
    }

    // ------------------------------------------------------------ 展示

    /** 把解析后的补丁还原成标准 diff 文本（工具卡展示用；done 之前不会写盘）。 */
    fun renderDiff(patches: List<FilePatch>): String = buildString {
        patches.forEachIndexed { index, p ->
            if (index > 0) append('\n')
            append("--- ").append(if (p.kind == Kind.ADD) DEV_NULL else "a/" + (p.oldPath ?: p.path)).append('\n')
            append("+++ ").append(if (p.kind == Kind.DELETE) DEV_NULL else "b/" + (p.newPath ?: p.path)).append('\n')
            p.hunks.forEach { h ->
                append("@@ -").append(h.oldStart).append(',').append(h.oldCount)
                append(" +").append(h.newStart).append(',').append(h.newCount).append(" @@\n")
                h.lines.forEach { l ->
                    append(l.type).append(l.text).append('\n')
                }
                if (h.noNewlineAtEnd) append("\\ No newline at end of file\n")
            }
        }
    }.trimEnd('\n')
}
