package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Shizuku 通道的状态文案（纯逻辑）：三态必须说清楚"能不能用、要不要去启动/授权"。
 */
class ShizukuChannelTest {

    @Test
    fun runningStateIsActionable() {
        assertEquals(
            "可用（免 root · shell 身份）",
            ShizukuChannel.statusText(installed = true, serviceRunning = true),
        )
    }

    @Test
    fun installedButNotRunningPointsToGuide() {
        // 装了但服务没启动/没授权：界面据此给出「请求授权」按钮
        assertEquals(
            "已安装，服务未启动 / 未授权",
            ShizukuChannel.statusText(installed = true, serviceRunning = false),
        )
    }

    @Test
    fun notInstalledIsClearlyOptional() {
        // 没装：不打扰，只说明这是可选项
        assertEquals(
            "未安装（可选）",
            ShizukuChannel.statusText(installed = false, serviceRunning = false),
        )
    }
}
