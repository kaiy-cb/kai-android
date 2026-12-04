package com.mobileagent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 定时任务重启恢复（P2-11）：开机后重排 `files/triggers/schedules.txt` 里的闹钟。
 *
 * 为什么需要它：AlarmManager 的闹钟**不跨进程重启/设备重启存活**。原来的恢复点只有
 * 「App 冷启动 / 任务结束 / 看板操作」——用户设好明天的任务、手机夜里重启且没再打开 App，
 * 任务就永远不会触发。开机广播 + [ScheduleManager.reschedule]（幂等：同一行同一 requestCode
 * + FLAG_UPDATE_CURRENT，重排只覆盖旧闹钟）补上这个缺口。
 *
 * 进程可能是系统在开机后临时拉起的（App 没在前台），Hilt 会先建好依赖。
 * 只接 [Intent.ACTION_BOOT_COMPLETED]；manifest 里 `exported=false`（系统广播仍可送达）。
 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {

    @Inject
    lateinit var scheduleManager: ScheduleManager

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val report = scheduleManager.reschedule()
                Log.i(TAG, "boot reschedule: $report")
            } catch (t: Throwable) {
                // 重排失败不能影响开机流程：下次冷启动 App 还会再排一遍（reschedule 幂等）。
                Log.w(TAG, "boot reschedule failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "KaiBootReceiver"
    }
}
