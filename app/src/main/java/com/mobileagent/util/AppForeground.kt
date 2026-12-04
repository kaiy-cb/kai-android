package com.mobileagent.util

import android.app.Activity
import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 进程级前台判定（不引额外依赖，用 ActivityLifecycleCallbacks 实现）。
 *
 * 任务完成时用它决定提醒方式（对齐 Codex 的"失焦才弹通知"）：
 * - App 在前台 → 应用内横幅 + 提示音；
 * - App 在后台 → 系统高优先级通知（点击直达对应会话）。
 */
object AppForeground {

    @Volatile
    var isForeground: Boolean = false
        private set

    private val _foreground = MutableStateFlow(false)

    /** 可订阅的前台状态（用于"回到前台时清掉蓝点"这类动作）。 */
    val foreground: StateFlow<Boolean> = _foreground

    private var startedCount = 0

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedCount++
                    isForeground = true
                    _foreground.value = true
                }

                override fun onActivityStopped(activity: Activity) {
                    startedCount = (startedCount - 1).coerceAtLeast(0)
                    isForeground = startedCount > 0
                    _foreground.value = isForeground
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }
}
