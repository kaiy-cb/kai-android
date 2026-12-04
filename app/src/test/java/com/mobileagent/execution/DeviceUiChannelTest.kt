package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 界面操作的通道选择规则（用户最在意的那条）：
 *
 * - 有 root → 永远不需要无障碍，也就永远不会弹「请开无障碍」；
 * - 无障碍开着 → 走无障碍（更快）；
 * - 两条都不通 → 才返回 null，由 UI 提示一次（不是常驻提示）。
 */
class DeviceUiChannelTest {

    @Test
    fun accessibilityWinsWhenConnected() {
        assertEquals(DeviceUi.Channel.A11Y, DeviceUi.choose(a11yReady = true, rootReady = false))
        assertEquals(DeviceUi.Channel.A11Y, DeviceUi.choose(a11yReady = true, rootReady = true))
    }

    @Test
    fun rootAloneIsEnoughAndNeverAsksForAccessibility() {
        assertEquals(DeviceUi.Channel.ROOT, DeviceUi.choose(a11yReady = false, rootReady = true))
    }

    @Test
    fun onlyWhenNeitherWorksDoWeAskTheUser() {
        assertNull(DeviceUi.choose(a11yReady = false, rootReady = false))
    }
}
