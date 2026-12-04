package com.mobileagent.ui.onboarding

/** 开箱向导的步骤（顺序即展示顺序）。 */
enum class SetupStep { WELCOME, MODEL, TERMINAL, PERMISSIONS, DONE }

/**
 * 首次使用向导（开箱引导）的纯逻辑：什么情况下显示、完成页放什么。
 *
 * 触发条件 =「没完成过引导 且 从没配置过可用模型」：
 * - 新装用户：两者都 false → 进向导；
 * - 已经配好模型的用户（含老版本升级上来的）→ 永不打扰；
 * - 在向导里明确跳过 / 走完一次后：记 onboardingDone，不再出现。
 */
object SetupFlow {

    /** 调试强制位文件名（只有 debug 包会理会）：真机验证"新装机首启"用，见 debug_op setup_force。 */
    const val FORCE_FILE = "debug_force_setup"

    /** 是否显示开箱向导。[debugForce] 只在 debug 包里可能为 true。 */
    fun needsSetup(onboardingDone: Boolean, configured: Boolean, debugForce: Boolean = false): Boolean =
        debugForce || (!onboardingDone && !configured)

    /** 完成页的示例任务：点一下填进聊天输入框。只放"现在真能做到"的事（与 WelcomeTips 同口径）。 */
    val EXAMPLES = listOf(
        "看看 /sdcard/Download 里有什么",
        "打开计算器算 123×456",
        "把下载文件夹按类型整理一下",
    )

    /**
     * 引导里"不给就不让过"的必需项（返回还缺哪些；空 = 全部就绪）。
     *
     * 必需 =「操作手机界面」+「所有文件访问」——这两项是"能干活"的底线，且**都有 root 替代通道**：
     * 有 root 时两者自动满足，没 root 的用户走无障碍 + 文件授权。
     * **通知权限与 root 都不是必需**（用户明确要求）：通知只影响提醒送达（不给也能用），
     * 很多用户根本没有 root——它们降级为"推荐"，向导里说明后果但不拦人。
     */
    fun requiredMissing(
        uiChannelReady: Boolean,
        fileAccessReady: Boolean,
    ): List<String> = buildList {
        if (!uiChannelReady) add("操作手机界面")
        if (!fileAccessReady) add("所有文件访问")
    }

    /**
     * 「配置模型」步骤的放行条件：地址与模型非空，且（已存 Key / 刚填了 Key / 该服务免 Key）。
     * 不要求"测试连接成功"——部分自建/中转端点会误报失败，能用就该放行。
     */
    fun modelStepReady(
        baseUrl: String,
        model: String,
        hasSavedKey: Boolean,
        keyInput: String,
        allowsEmptyKey: Boolean,
    ): Boolean = baseUrl.isNotBlank() && model.isNotBlank() &&
        (hasSavedKey || keyInput.isNotBlank() || allowsEmptyKey)
}
