package com.mobileagent.tools.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 截图文件名规则（纯逻辑部分）：同一次任务里连拍多张不能互相覆盖。
 */
class ScreenshotsTest {

    @Test
    fun fileNameCarriesTimestampSoMultipleShotsDoNotCollide() {
        val a = Screenshots.nameFor(1_700_000_000_000L)
        val b = Screenshots.nameFor(1_700_000_000_500L)
        assertNotEquals("相差 500ms 的两张不能同名", a, b)
        assertTrue(a.startsWith("kai-"))
        assertTrue(a.endsWith(".png"))
    }

    @Test
    fun sameInstantIsStable() {
        assertEquals(Screenshots.nameFor(1_700_000_000_000L), Screenshots.nameFor(1_700_000_000_000L))
    }
}
