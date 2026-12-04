package com.mobileagent.ui.onboarding

/**
 * 启动入口分流（纯逻辑，可单测）。产品规则：
 *
 *   没登录              → 登录/注册页
 *   登录了 + 第一次用    → 开箱向导（配置模型/终端/权限）
 *   登录了 + 老用户      → 主界面（会话列表）
 *
 * "第一次用"的定义 = 没走完过开箱向导（onboardingDone/configured 都算不出来时才算第一次），
 * 与账号新旧无关——模型配置与权限都是设备级的事，换账号不该重走。
 *
 * 开源版补充：没有配置后端（账号服务不存在）时**不强制登录**，
 * 直接按"是否需要向导"进入向导或主界面，保证 BYOK 单机模式开箱可用。
 */
object EntryRoute {

    enum class Stage { LOGIN, SETUP, MAIN }

    fun decide(
        hasToken: Boolean,
        needsSetup: Boolean,
        serverConfigured: Boolean = true,
    ): Stage = when {
        !serverConfigured -> if (needsSetup) Stage.SETUP else Stage.MAIN
        !hasToken -> Stage.LOGIN
        needsSetup -> Stage.SETUP
        else -> Stage.MAIN
    }

    /** 登录成功后的去向：第一次去向导，老用户直接进主界面。 */
    fun afterLogin(needsSetup: Boolean): Stage = if (needsSetup) Stage.SETUP else Stage.MAIN
}
