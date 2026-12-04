package com.mobileagent.tools

/**
 * 工具能力投影（对标 mobile-harness 的 `supports` 能力门）：
 * 手机完全没有界面操作通道（无障碍/root/Shizuku 都不可用）时，
 * 不该把 tap/swipe/screenshot 这些工具摆给模型——摆着它也调不动，
 * 只会浪费一轮模型调用 + 一次失败重试，还让用户以为"它怎么这么笨"。
 *
 * 「记忆」开关关着时，记忆类工具同样整体隐藏（不暴露 = 不暗示、不诱导、不占 schema）。
 *
 * 2026-11-01（审计 P2-1）：「后台虚拟屏验收」实验开关**默认关闭**，但 `backdisplay_open` /
 * `backdisplay_screenshot` 在 `ToolCatalog.ALWAYS_EXPOSED` 里常驻 → 关着开关的用户每一轮仍然
 * 付这两个工具的 schema，模型还可能去调一个必然失败的工具白花一步。工具层已经硬拒
 * （BackDisplayTools 的 `backgroundVerifyEnabled()`），暴露层这里同步隐藏。
 *
 * 纯逻辑抽出来便于单测；真正的通道探测在 DeviceUi/UiTools。
 */
object ToolExposure {

    /**
     * 「后台虚拟屏验收」开关（`SettingsRepository.backgroundAppVerify`，实验功能，默认关）关闭时
     * 要从**暴露层**隐藏的工具名（工具层的硬拒仍在，这里是三处一致里的"暴露"一处）。
     *
     * 只列常驻的两个：`backdisplay_tap/swipe/close` 本来就在 `backdisplay` 组里按需启用，
     * 开关关闭时模型通常也看不到（`use_tools` 打开组才会出现；`close` 不拦，便于收尾）。
     */
    val BACKGROUND_VERIFY_TOOLS: Set<String> = setOf(
        "backdisplay_open",
        "backdisplay_screenshot",
    )

    /**
     * @param name 工具名
     * @param uiToolNames 界面工具名集合
     * @param uiUsable 界面通道是否大概率可用（未知按 true，第一次用时再探测）
     * @param memoryTools 记忆类工具名集合（remember_preference / memory_write）
     * @param memoryOn 记忆开关是否打开
     * @param backgroundVerifyTools 「后台虚拟屏验收」开关关闭时要隐藏的工具（默认 [BACKGROUND_VERIFY_TOOLS]）
     * @param backgroundVerifyOn 「后台虚拟屏验收」开关是否打开（默认 true = 保持旧行为，未接开关的调用方不受影响）
     */
    fun isVisible(
        name: String,
        uiToolNames: Set<String>,
        uiUsable: Boolean,
        memoryTools: Set<String>,
        memoryOn: Boolean,
        backgroundVerifyTools: Set<String> = BACKGROUND_VERIFY_TOOLS,
        backgroundVerifyOn: Boolean = true,
    ): Boolean {
        if (name in memoryTools) return memoryOn
        if (name in backgroundVerifyTools) return backgroundVerifyOn
        if (!uiUsable && name in uiToolNames) return false
        return true
    }
}
