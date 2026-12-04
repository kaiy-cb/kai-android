package com.mobileagent.ui.tasks

/** 任务看板的纯格式化逻辑（抽出来便于单测，界面只负责渲染）。 */
object TaskBoardFormat {

    /** 耗时：<60 秒显示秒；<1 小时显示"X 分 Y 秒"；否则"X 时 Y 分"。 */
    fun elapsed(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return when {
            totalSec < 60 -> totalSec.toString() + " 秒"
            totalSec < 3600 -> (totalSec / 60).toString() + " 分 " + (totalSec % 60) + " 秒"
            else -> (totalSec / 3600).toString() + " 时 " + ((totalSec % 3600) / 60) + " 分"
        }
    }

    /** 上下文占用百分比；窗口未知时返回 0；夹到 0~999 防异常值把界面撑坏。 */
    fun contextPercent(used: Int, window: Int): Int {
        if (window <= 0) return 0
        // 先按 Long 算再夹取，最后才转 Int：`used*100` 直接乘会回绕成负数
        // （真机踩过：cached=34,215,168 → 显示"缓存 -25%"）。
        val pct = used.toLong() * 100L / window.toLong()
        return pct.coerceIn(0L, 999L).toInt()
    }
}
