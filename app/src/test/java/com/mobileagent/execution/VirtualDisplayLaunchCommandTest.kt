package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Test

/** 2026-11-01：虚拟屏启动命令——有组件必须用 -n，避免包名启动在部分机型上 resolve 失败。 */
class VirtualDisplayLaunchCommandTest {

    @Test
    fun `component launch uses -n`() {
        assertEquals(
            "am start --display 12 -n com.zc.warfare/com.unity3d.player.UnityPlayerActivity",
            launchCommandFor(12, "com.zc.warfare", "com.zc.warfare/com.unity3d.player.UnityPlayerActivity"),
        )
    }

    @Test
    fun `package fallback keeps old command`() {
        assertEquals(
            "am start --display 7 -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER com.example.app",
            launchCommandFor(7, "com.example.app", null),
        )
    }
}