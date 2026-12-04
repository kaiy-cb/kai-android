package com.mobileagent.ui

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType

/**
 * 统一的触感语义（KAI-09 A7）：不同动作给不同"手感"，而不是全 App 只有一下长按。
 * 个别系统/机型不支持某个类型时静默退回 LongPress，绝不因为触感崩。
 */
object KaiHaptics {
    fun sent(h: HapticFeedback) = safe(h, HapticFeedbackType.Confirm, HapticFeedbackType.LongPress)
    fun toggle(h: HapticFeedback) = safe(h, HapticFeedbackType.ToggleOn, HapticFeedbackType.LongPress)
    fun rejected(h: HapticFeedback) = safe(h, HapticFeedbackType.Reject, HapticFeedbackType.LongPress)
    fun tick(h: HapticFeedback) = safe(h, HapticFeedbackType.SegmentTick, HapticFeedbackType.TextHandleMove)

    private fun safe(h: HapticFeedback, type: HapticFeedbackType, fallback: HapticFeedbackType) {
        val ok = runCatching { h.performHapticFeedback(type) }.isSuccess
        if (!ok) runCatching { h.performHapticFeedback(fallback) }
    }
}
