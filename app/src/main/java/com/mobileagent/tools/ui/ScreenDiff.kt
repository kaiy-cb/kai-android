package com.mobileagent.tools.ui

/**
 * 屏幕指纹差异计算（纯逻辑，便于单测）。
 *
 * 用途：动作自证——操作前后各取一张低分辨率灰度指纹，算出"画面变了百分之几"。
 * 为什么不用像素级 diff：状态栏时钟、动画、抗锯齿都会产生噪声；采样格 + 亮度阈值
 * 只关心"有没有肉眼可见的整体变化"，与 [UiTools] 的截图对比共用同一套判据。
 */
object ScreenDiff {

    /** 低于这个百分比视为"画面没动"（1% = 32×64=2048 个采样点里的 20 个）。 */
    const val MIN_CHANGE_PERCENT = 1

    /** 单格亮度差超过它才算"变了"（0~255，24 约等于肉眼可辨的低对比变化）。 */
    const val LUMA_DELTA = 24

    /** @return 变化区域百分比（0~100）；尺寸不一致时按 100 处理（无法比较即视为大变）。 */
    fun changedPercent(before: IntArray, after: IntArray, delta: Int = LUMA_DELTA): Int {
        if (before.isEmpty() || before.size != after.size) return 100
        var changed = 0
        for (i in before.indices) {
            // 用 Long 做差：极端亮度值（Int.MAX/MIN）直接相减会溢出，真机出现过百分比回绕。
            val diff = before[i].toLong() - after[i].toLong()
            if (diff > delta || -diff > delta) changed++
        }
        return changed * 100 / before.size
    }
}
