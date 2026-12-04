package com.mobileagent.agent.mode

import com.mobileagent.agent.AgentLevel
import com.mobileagent.agent.AgentLevels

/**
 * 自动档**中途领域升级**（2026-11-07 第二轮，用户表格要求"中途可升级"）。
 *
 * 设计约束（吸取上一版教训）：
 * - **只升不降、单向**：日常 → 开发；**绝不自动升到「逆向」**（2026-11-08 发布前验收修复：
 *   逆向档需要用户显式选择并确认《逆向模式使用须知》，自动档静默进入等于绕过免责声明）；
 * - **信号必须确定性可测**：逆向信号仅用于"提示用户可切逆向"，不再改变档位；
 *   日常→开发信号来自真实写文件/构建命令；
 * - 不因"步数多/工具多"升级（旧版把简单任务推成专家，实测烧钱）；
 * - 只对 AUTO 生效；用户显式选某档时尊重用户选择。
 */
object AutoDomainEscalation {

    /** 逆向相关工具名/参数片段：出现即说明任务已经进入逆向领域。 */
    private val REVERSE_TOOL_HINTS = listOf(
        "apk_info", "apk_analyze", "apk_diff", "apk_unpack_check", "apk_repack_lab",
        "dex_fix", "il2cpp_probe", "frida_", "frida", "capture_workbench", "case_start",
        "case_note", "case_finish", "playbook", "jadx", "apktool", "smali", "ghidra", "ida",
    )

    /** 真正的"在构建"命令片段（避免 getprop/build.version 这类只是读到 build 字样）。 */
    private val BUILD_COMMAND_HINTS = listOf(
        "gradle", "assemble", "compile", "javac", "gcc ", "clang", "npm ", "pnpm ", "yarn ",
        "./gradlew", "kotlinc", "cargo build", "go build",
    )

    /** 方向：返回 null = 不升级；否则返回新档位。 */
    fun next(
        current: AgentLevel,
        userText: String,
        toolNames: List<String>,
        toolArgs: String,
        assistantText: String,
    ): AgentLevel? {
        if (current == AgentLevel.REVERSE) return null
        val blob = (userText + " " + toolArgs + " " + assistantText).lowercase()
        val toolBlob = toolNames.joinToString(" ").lowercase()
        val reverseSignal = AgentLevels.hasReverseIntent(blob) ||
            REVERSE_TOOL_HINTS.any { hint -> toolBlob.contains(hint) }
        // 2026-11-08：自动档绝不升入逆向（免责声明必须由用户显式确认）。
        // 逆向信号只把"日常"抬到"开发"（至少按工程证据流程干活），不会注入逆向执行协议。
        if (reverseSignal && current == AgentLevel.DAILY) return AgentLevel.DEVELOP
        if (current == AgentLevel.DAILY) {
            val wroteOrBuilt = toolNames.any {
                it == "write_file" || it == "android_build" || it == "apply_draft" || it == "git_commit"
            }
            val ranBuildCommand = toolNames.contains("run_shell") &&
                BUILD_COMMAND_HINTS.any { toolArgs.lowercase().contains(it) }
            if (wroteOrBuilt || ranBuildCommand) return AgentLevel.DEVELOP
        }
        return null
    }
}
