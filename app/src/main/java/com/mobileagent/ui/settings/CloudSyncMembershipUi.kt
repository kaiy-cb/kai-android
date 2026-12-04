package com.mobileagent.ui.settings

/**
 * 「数据与同步」页的会员门禁 UI 逻辑（纯函数，JVM 可单测）。
 *
 * 背景（2026-10-28 会员体系）：服务端把 `cloud_sync` 功能点设为 pro，只有会员能用云同步。
 * 这里只做**体验判断**（锁提示/按钮是否可点）——真正的拦截在服务端，客户端执行侧
 * 另有一道门禁（CloudSyncRepository 非会员不发请求）。
 *
 * 为什么单独抽一个对象：文案与"能不能点"的判定散落在 Compose 里没法测；
 * 集中在这里后，UI 只负责渲染，单测直接锁语义（非会员锁定 / 会员放开）。
 */
internal object CloudSyncMembershipUi {

    /** 锁定卡片标题（页面顶部）。 */
    const val LOCK_TITLE = "云同步是会员功能"

    /** 锁定卡片说明：讲清"现在不会上传、开通后自动恢复"。 */
    const val LOCK_DESC = "开通后可用；未开通时不会上传任何数据（本地数据不受影响）。"

    /** 非会员点击开关/按钮时的提示（Snackbar）。 */
    const val LOCK_HINT = "云同步是会员功能，请先开通会员"

    /** 「去开通」按钮文案。 */
    const val OPEN_MEMBERSHIP = "去开通"

    /** 页面展示用的锁定状态（member = 未锁定）。 */
    data class LockView(
        val locked: Boolean,
        val title: String,
        val desc: String,
        val hint: String,
    )

    /** 会员 → 不锁；非会员 → 锁 + 统一文案。 */
    fun lockView(entitled: Boolean): LockView =
        if (entitled) {
            LockView(locked = false, title = "", desc = "", hint = "")
        } else {
            LockView(locked = true, title = LOCK_TITLE, desc = LOCK_DESC, hint = LOCK_HINT)
        }

    /**
     * 某一类云同步开关是否允许操作：
     * - 会员：开/关都可以；
     * - 非会员：**只能关不能开**（历史上开过的开关要允许用户关掉，不能把入口彻底锁死）。
     */
    fun shouldAllowToggle(entitled: Boolean, enabling: Boolean): Boolean = entitled || !enabling

    /** 「立即同步」按钮是否可点：会员 + 至少开了一类 + 当前不在同步中。 */
    fun canStartManualSync(entitled: Boolean, anyCategory: Boolean, busy: Boolean): Boolean =
        entitled && anyCategory && !busy
}
