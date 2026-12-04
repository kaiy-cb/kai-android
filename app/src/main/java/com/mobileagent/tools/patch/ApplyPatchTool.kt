package com.mobileagent.tools.patch

import android.content.Context
import com.mobileagent.checkpoint.RunCheckpointStore
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ProtectedPaths
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.tools.bool
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.shell.EditSupport
import com.mobileagent.tools.str
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.serialization.json.JsonObject

/**
 * `apply_patch`：一次调用应用**多文件** unified diff。
 *
 * 为什么需要它：`write_file` 一次只能写一个文件、`edit_file` 一次只能改一处；
 * 多文件重构/重命名/批量替换时，模型要来回调用很多次，中途失败就留下"改了一半"的仓库。
 * 这里把所有改动装进一段标准 diff，**先逐 hunk 校验、全部通过才落盘**（全有或全无）。
 *
 * 安全边界（与 write_file/edit_file 对齐）：
 * - 补丁里的路径必须是相对路径，`..` 与越出 base 的绝对路径一律拒绝；
 * - 受保护文件（权限规则/记忆/审计日志）直接拒绝；
 * - 自动加载/执行目录（bin/mcp/skills/triggers/memory）与工作区指令文件拒绝直写
 *   （这些路径必须走 write_file 的审批链，否则等于绕过 SEC-04/SEC-05）；
 * - 覆盖已有文件前把原内容复制到 `files/checkpoints/<会话>/<消息>/`，并登记本轮回滚清单。
 */
class ApplyPatchTool(private val context: Context) : AgentTool {

    companion object {
        const val NAME = "apply_patch"

        /** 工具输出上限（工具卡展示 + 上下文预算）。 */
        const val MAX_OUTPUT_CHARS = 12_000

        /** 单次补丁文本上限：太大说明该拆分了（也防止一次调用撑爆上下文）。 */
        private const val MAX_PATCH_CHARS = 512 * 1024

        /** 单次最多应用多少个文件。 */
        private const val MAX_FILES = 24

        /** 检查点只做"能回滚"兜底，不是归档：超过 4MB 不留（与 write_file 一致）。 */
        private const val CHECKPOINT_MAX_BYTES = 4L * 1024 * 1024
    }

    override val name = NAME

    override val description =
        "用 unified diff 一次修改多个文件。"

    override val parameters = schemaObject(
        properties = mapOf(
            "patch" to prop("string"),
            "dry_run" to prop("boolean"),
            "base_dir" to prop("string"),
        ),
        required = listOf("patch"),
    )

    override val risk = ToolRisk.MEDIUM

    override suspend fun execute(args: JsonObject): ToolResult {
        val patch = args.str("patch")
        if (patch.isNullOrBlank()) {
            return ToolResult.error(
                "缺少 patch 参数：需要一段 unified diff（---/+++ 文件头 + @@ hunk，可以包含多个文件）",
            )
        }
        if (patch.length > MAX_PATCH_CHARS) {
            return ToolResult.error(
                "patch 过大（${patch.length} 字符，上限 $MAX_PATCH_CHARS）：请拆成多次 apply_patch 调用",
            )
        }
        val dryRun = args.bool("dry_run") ?: false

        // 根目录：会话工作区 > KAI 家目录（与 write_file 的默认落点一致）
        val workspaceRoot = WorkspaceHolder.workspace?.trim()?.takeIf { it.isNotEmpty() }
            ?: KaiHome.base(context).absolutePath
        val base = PatchParser.resolveBase(File(workspaceRoot), args.str("base_dir"))
        base.error?.let { return ToolResult.error(it) }
        val baseDir = base.dir ?: return ToolResult.error("无法解析补丁根目录：$workspaceRoot")

        val parsed = PatchParser.parseSafely(patch)
        parsed.error?.let { return ToolResult.error("补丁解析失败：$it") }
        val patches = parsed.patches
        if (patches.size > MAX_FILES) {
            return ToolResult.error("一次最多应用 $MAX_FILES 个文件（收到 ${patches.size} 个），请拆分成多次调用")
        }

        // 目标预检：路径越界 / 受保护文件 / 自动加载目录 —— 都在写盘前拒绝
        val targets = ArrayList<File>(patches.size)
        val workspaceFile = WorkspaceHolder.workspace?.takeIf { it.isNotBlank() }?.let { File(it) }
        patches.forEach { p ->
            val target = PatchParser.resolveTarget(baseDir, p.path)
                ?: return ToolResult.error(
                    "路径越界：${p.path} 解析后不在 ${baseDir.path} 内" +
                        "（补丁里的路径必须是相对路径，且不能包含 ..）",
                )
            if (ProtectedPaths.isProtected(context, target.absolutePath)) {
                return ToolResult.error(
                    "受保护文件：${target.absolutePath} 不能被 KAI 修改（权限规则/记忆/审计日志）。" +
                        "需要变更请让用户在 App 内操作。",
                )
            }
            if (ProtectedPaths.isAutoLoadedPath(context, target.absolutePath) ||
                ProtectedPaths.isWorkspaceInstructionPath(workspaceFile, target.absolutePath)
            ) {
                return ToolResult.error(
                    "目标在 KAI 自动加载/执行目录（bin/mcp/skills/triggers/memory）或工作区指令文件：" +
                        "${target.absolutePath}。apply_patch 不能直接写这些路径，请改用 write_file" +
                        "（它会走审批与检查点）。",
                )
            }
            targets.add(target)
        }

        // 写盘前检查点 + 逐文件校验（全部校验通过才写；写失败会回滚）
        val backups = HashMap<String, Pair<String?, Boolean>>(patches.size)
        var checkpointed = 0
        val result = PatchParser.applyTo(baseDir, patches, dryRun) { target, existedBefore ->
            val backup = if (existedBefore) saveCheckpoint(target) else null
            if (backup != null) checkpointed++
            backups[target.absolutePath] = backup to existedBefore
        }
        result.error?.let { return ToolResult.error(it) }

        // 任务级回滚清单：本轮改了哪些文件、覆盖前的内容备份在哪
        if (!dryRun) {
            targets.forEach { target ->
                val entry: Pair<String?, Boolean> = backups[target.absolutePath] ?: (null to false)
                RunCheckpointStore.recordFile(
                    context = context,
                    conversationId = RunContextHolder.conversationId,
                    runId = RunContextHolder.runTag,
                    path = target.absolutePath,
                    backupPath = entry.first,
                    existedBefore = entry.second,
                )
            }
        }
        return ToolResult.ok(formatOutput(result, checkpointed))
    }

    /** 覆盖前把旧内容复制到 `files/checkpoints/<会话>/<消息>/<文件名>`（复用 EditSupport 去重约定）。 */
    private fun saveCheckpoint(file: File): String? {
        if (!file.isFile || file.length() > CHECKPOINT_MAX_BYTES) return null
        val convPart = RunContextHolder.conversationId?.toString() ?: "unknown"
        val msgPart = RunContextHolder.messageId?.toString()
            ?: SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val dir = File(File(File(context.filesDir, "checkpoints"), convPart), msgPart)
        val target = EditSupport.uniqueCheckpointFile(dir, file.name)
        return runCatching {
            dir.mkdirs()
            file.copyTo(target, overwrite = false)
            target.absolutePath
        }.getOrNull()
    }

    private fun formatOutput(result: PatchParser.ApplyResult, checkpointed: Int): String {
        val header = StringBuilder()
        if (result.dryRun) {
            header.append("dry_run：以下 ").append(result.files.size)
                .append(" 个文件将被修改（未写盘；传 dry_run=false 才会真正应用）：\n")
        } else {
            header.append("已应用 ").append(result.files.size).append(" 个文件")
            if (checkpointed > 0) {
                header.append("（已留 ").append(checkpointed).append(" 个检查点，可回滚）")
            }
            header.append("：\n")
        }
        result.files.forEach { f ->
            header.append(kindLetter(f.kind)).append(' ').append(f.path)
                .append(" (+").append(f.added).append(" -").append(f.removed).append(")\n")
        }
        val headerText = header.toString()
        val diffBlock = "\n```diff\n" + result.diff + "\n```"
        if (headerText.length + diffBlock.length <= MAX_OUTPUT_CHARS) {
            return headerText + diffBlock
        }
        val hint = "\n…（diff 过长已截断：完整 ${result.diff.length} 字符，上限 $MAX_OUTPUT_CHARS）"
        val fixed = headerText.length + hint.length + "\n```diff\n".length + "\n```".length
        val budget = MAX_OUTPUT_CHARS - fixed
        val body = if (budget > 0) result.diff.take(budget) else ""
        return headerText + "\n```diff\n" + body + "\n```" + hint
    }

    private fun kindLetter(kind: PatchParser.Kind): String = when (kind) {
        PatchParser.Kind.MODIFY -> "M"
        PatchParser.Kind.ADD -> "A"
        PatchParser.Kind.DELETE -> "D"
    }
}
