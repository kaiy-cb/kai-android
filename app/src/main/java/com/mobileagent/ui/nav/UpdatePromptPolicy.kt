package com.mobileagent.ui.nav

/**
 * 更新弹窗的展示时机（2026-11-04 用户拍板）。
 *
 * 用户要求：
 * - **所有页面**（登录/注册/设置/主界面…）都要能提示更新；
 * - 但用户**正在聊天 / 正在跑任务**时绝不弹，避免打断；
 * - 等用户空闲（重进软件、或在非运行页面）再弹。
 *
 * 因此这里只做一条判定：有更新 + 没有正在运行的任务（也没有取消中的任务）。
 * 冷启动/回前台是否重新检查由 [UpdateViewModel.checkIfStale] 控制。
 */
object UpdatePromptPolicy {

    /** 回前台时，距上次自动检查超过这个间隔才重新查（避免频繁打扰服务端）。 */
    const val AUTO_RECHECK_INTERVAL_MS = 10 * 60 * 1000L

    /** 有更新、且当前没有任务在跑（runningCount=0）也没有取消中任务时才弹。 */
    fun shouldShow(
        hasUpdate: Boolean,
        runningCount: Int,
        cancelling: Boolean = false,
    ): Boolean = hasUpdate && runningCount <= 0 && !cancelling
}
