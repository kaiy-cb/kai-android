package com.mobileagent.tools

import android.content.Context
import java.io.File

/**
 * Agent **不能写**的自身关键文件（防自我提权 / 篡改证据）。
 *
 * 背景（真机审计发现）：`files/permissions.txt` 是审批规则表，Agent 的 write_file/edit_file
 * 在"自动审核"档可以直接写；配合工具返回文案"要改就去 files/permissions.txt"，
 * 模型可以给自己写一条 `allow run_shell *` 完成提权。记忆/审计日志同理。
 *
 * 这里的边界只针对 **Agent 的文件工具**；用户通过 App 界面、审批卡上的"记住允许"按钮、
 * 或 root 终端手动修改不受影响（那是用户自己的选择）。
 */
object ProtectedPaths {

    /** 相对 App `files/` 的受保护路径（以 `/` 结尾表示目录）。 */
    private val PROTECTED_RELATIVE = listOf(
        "permissions.txt",
        "experience/",
        "audit/",
    )

    /**
     * Agent **自动加载/自动执行**的目录：`bin/` 会进 PATH、`mcp/` 会被自动连上、
     * `skills/` 会进技能清单、`triggers/` 的通知规则一到就会**自动跑任务**。
     * 往里写 = 让下一次命令/下一轮提示词/下一条通知执行它，
     * 所以即使是"自动审核"档也要用户确认一次（审计 P0-2 的 PATH 劫持链、SEC-04 的自动执行面）。
     */
    private val AUTO_LOADED_RELATIVE = listOf(
        "bin/",
        "mcp/",
        "skills/",
        // 审计 SEC-04：triggers/ 下的规则命中通知就直接 runCoordinator.send() 自动跑任务，
        // 以前不在保护名单 → Agent 在 AUTO 下可静默写规则完成"自举持久化"。
        "triggers/",
        // R2-P1（SEC-05 变体）：files/memory/MEMORY.md 在记忆开关打开时会被注入**每一轮**
        // system prompt（"长期记忆，用户可编辑"），Agent 静默写入 = 跨会话持久化提示词注入。
        // 与 bin/mcp/skills/triggers 同等对待：AUTO 档写入必须审批。
        "memory/",
    )

    /**
     * 工作区「项目指令文件」：会被自动读进 system prompt，且被标注为高优先级规则。
     * Agent 在 AUTO 下能静默写工作区文件 → 跨轮持久化提示词注入（审计 SEC-05）。
     *
     * 注意：它们在工作区里而不在 `files/` 下，所以不能用 [AUTO_LOADED_RELATIVE] 判断，
     * 由调用方把**工作区根目录**传进 [isWorkspaceInstructionPath]。
     */
    private val WORKSPACE_INSTRUCTION_FILES = listOf("KAI.md", "AGENTS.md", "CLAUDE.md")

    fun isProtected(context: Context, path: String): Boolean =
        isProtectedPath(context.filesDir, path)

    /** 纯逻辑（可单测）：[path] 是否落在 [filesRoot] 下的受保护路径里。 */
    internal fun isProtectedPath(filesRoot: File, path: String): Boolean =
        isUnder(filesRoot, path, PROTECTED_RELATIVE)

    /** 纯逻辑（可单测）：[path] 是否落在会被 Agent 自动加载/执行的目录里。 */
    fun isAutoLoadedPath(context: Context, path: String): Boolean =
        isAutoLoadedPath(context.filesDir, path)

    internal fun isAutoLoadedPath(filesRoot: File, path: String): Boolean =
        isUnder(filesRoot, path, AUTO_LOADED_RELATIVE)

    /**
     * 纯逻辑（可单测）：[path] 是否是要被自动注入 system prompt 的工作区指令文件
     * （`KAI.md` / `AGENTS.md` / `CLAUDE.md`，仅工作区**根目录**下的那一个）。
     *
     * 为什么单独一个判断：这些文件不在 `files/` 下（在用户工作区），[isAutoLoadedPath]
     * 覆盖不到；但危害同等——写入即等于给以后每一轮对话塞"高优先级规则"。
     * 调用方（ShellTools 的 write_file/edit_file 闸门）应据此在 AUTO 档也弹一次审批。
     */
    fun isWorkspaceInstructionPath(workspaceRoot: File?, path: String): Boolean {
        val root = workspaceRoot?.let { runCatching { it.canonicalPath }.getOrNull() } ?: return false
        val canon = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
        val prefix = if (root.endsWith(File.separator)) root else root + File.separator
        if (!canon.startsWith(prefix)) return false
        val relative = canon.removePrefix(prefix).replace(File.separatorChar, '/')
        return relative in WORKSPACE_INSTRUCTION_FILES
    }

    /** 纯逻辑（可单测）：该文件名是否属于工作区指令文件（按名字，不带路径）。 */
    fun isWorkspaceInstructionFileName(name: String): Boolean =
        name in WORKSPACE_INSTRUCTION_FILES

    private fun isUnder(filesRoot: File, path: String, relatives: List<String>): Boolean {
        val root = runCatching { filesRoot.canonicalPath }.getOrNull() ?: return false
        val canon = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
        val prefix = if (root.endsWith(File.separator)) root else root + File.separator
        if (!canon.startsWith(prefix)) return false
        val relative = canon.removePrefix(prefix).replace(File.separatorChar, '/')
        return relatives.any { protected ->
            if (protected.endsWith("/")) {
                // 目录本身（relative == "memory"）与目录下文件（"memory/x"）都算
                relative == protected.dropLast(1) || relative.startsWith(protected)
            } else {
                relative == protected
            }
        }
    }
}
