package com.mobileagent.ui.settings

/**
 * 「云端环境」会员门禁的 UI 语义（纯函数，JVM 可单测）。
 *
 * 背景（2026-11-10 真机 bug）：未开通会员的账号在「我的 → 云端环境」仍能打开开关，
 * 与页面「会员专享」文案矛盾。这里只做**体验判断**（开关能不能开、锁提示文案）；
 * 真正的拦截在服务端许可接口（`feature_required`）与 `ToolRegistry` 的会员暴露/执行闸门。
 */
internal object CloudEnvMembershipUi {

    const val LOCK_TITLE = "云端环境是会员功能"

    const val LOCK_DESC = "开通后可用；未开通时不会调用云端，本机功能不受影响。"

    const val LOCK_HINT = "云端环境是会员功能，请先开通会员"

    const val OPEN_MEMBERSHIP = "去开通"

    /**
     * 非会员**只能关不能开**：关闭是清理旧状态（会员到期后也应允许关掉），不该被锁死。
     */
    fun canToggle(entitled: Boolean, wantEnabled: Boolean): Boolean = entitled || !wantEnabled
}
