package com.mobileagent.tools

import com.mobileagent.agent.DomainRouter

/**
 * 工具按任务域裁剪（纯逻辑，可单测）。
 *
 * 为什么需要：真机实测首轮空历史请求就约 1.85 万 token，其中约七成是 60+ 个工具的
 * 说明书（schema）。逆向/安全这一组的工具（apk/frida/案件/工具链）描述最重，却几乎
 * 只在逆向/安全类任务里才用得到——别的任务每轮都为它们白付 token、白等 prefill。
 *
 * 设计约束（防御性，交付即可用、不留坑）：
 * 1. **黑名单式，不是白名单**：只定义"某领域要藏哪些工具"，不在名单里的工具一律可见。
 *    将来新增工具默认全领域可见，绝不会因为忘了加白名单而把新能力藏没。
 * 2. **隐藏 ≠ 禁用**：被藏的工具只是不进发给模型的 schema（省 token）；模型若仍显式
 *    点名调用，ToolRegistry 照常执行——能力不丢，只是不再"摆在眼前"。
 * 3. **基础工具永远保留**：run_shell 等 shell/文件工具是逃生舱，任何领域都不藏。
 *    裁剪只砍"专用包装工具"，真需要时能绕 shell 完成，所以藏错也不会卡死任务。
 * 4. **逆向/安全是产品主航道**：该领域不做任何裁剪（全套工具照旧）。
 * 5. **只在任务开始时算一次、整轮冻结**：稳定请求前缀保住 prompt cache（缓存命中约省 90%）。
 */
object ToolDomains {

    /** 逆向/安全专用工具组：仅在任务明确涉及逆向/安全时才暴露（描述最重的一批）。 */
    private val REVERSE_GROUP = setOf(
        "apk_analyze", "apk_diff", "apk_info", "apk_repack_lab", "apk_unpack_check",
        "capture_workbench", "case_finish", "case_note", "case_start",
        "dex_fix", "frida_commands", "frida_deploy", "frida_detection_audit",
        "frida_env", "frida_run", "frida_template", "il2cpp_probe", "linux_toolchain",
    )

    /** 持久终端工具组：run_shell 已覆盖其能力，仅在开发/构建类任务里显式保留。 */
    private val TERMINAL_GROUP = setOf(
        "terminal_close", "terminal_input", "terminal_list", "terminal_open", "terminal_read", "terminal_run",
    )

    /** 构建包装工具：仅在界面操作类任务里隐藏（其余任务保留，避免误伤「帮我做个 App」这类短句）。 */
    private val BUILD_GROUP = setOf("android_build")

    /** 界面操作关键词（纯检测逻辑，非业务文案；与 DomainRouter 的领域词互补）。 */
    private val UI_WORDS = listOf(
        "打开", "点击", "点按", "点一下", "点开", "滑动", "上滑", "下滑", "左滑", "右滑",
        "截图", "截屏", "屏幕", "界面", "微信", "发消息", "发信息", "发短信",
        "下单", "点单", "签到", "app里", "应用里",
    )

    /**
     * 本轮任务不该暴露给模型的工具名集合；空集 = 不裁剪。
     *
     * 优先级：逆向/安全 > 各开发领域 > 界面操作 > 通用兜底。
     * 通用兜底也裁逆向+终端两组：这两组要么有专门领域词能命中（逆向），
     * 要么有 run_shell 逃生舱（终端），裁掉几乎无风险。
     */
    fun hiddenFor(userText: String): Set<String> {
        val t = userText.trim()
        if (t.isEmpty()) return emptySet()
        val label = DomainRouter.labelFor(t.lowercase())
        return when (label) {
            // 主航道（逆向/安全）：全套照旧，不裁剪
            DomainRouter.LABEL_REVERSE, DomainRouter.LABEL_PENTEST -> emptySet()
            // 开发/前端/后端/Android：只藏逆向专用组（保留终端与构建）
            DomainRouter.LABEL_GAME_DEV, DomainRouter.LABEL_FRONTEND,
            DomainRouter.LABEL_BACKEND, DomainRouter.LABEL_ANDROID_DEV -> REVERSE_GROUP
            // 没命中任何领域（含 null / 未来新增领域）：界面操作类再额外藏构建包装；其余藏逆向+终端
            else -> if (isUiTask(t.lowercase())) {
                REVERSE_GROUP + TERMINAL_GROUP + BUILD_GROUP
            } else {
                REVERSE_GROUP + TERMINAL_GROUP
            }
        }
    }

    /** 是否界面操作类任务（纯关键词，宁可少判也不要误藏开发能力）。 */
    private fun isUiTask(lower: String): Boolean = UI_WORDS.any { lower.contains(it) }
}
