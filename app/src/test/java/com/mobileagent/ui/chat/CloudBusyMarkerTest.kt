package com.mobileagent.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 云端繁忙标记：UI 据此弹"继续等/本地编译/升级会员"三选一，识别错就弹错或不弹。 */
class CloudBusyMarkerTest {

    @Test
    fun `detects busy marker from tool error text`() {
        assertTrue(
            isCloudBusyOutput(
                "云端编译失败：云端编译繁忙（排队 2 个）。你可以选择：继续等待 / 改用本机编译 / 升级会员获得优先权。\n" +
                    "[cloud-busy] queue=2 retry_after=30",
            ),
        )
    }

    @Test
    fun `does not treat normal errors as busy`() {
        assertFalse(isCloudBusyOutput(null))
        assertFalse(isCloudBusyOutput(""))
        assertFalse(isCloudBusyOutput("云端编译失败：项目没有 settings.gradle"))
        assertFalse(isCloudBusyOutput("网络不可用，请检查网络后重试"))
    }
}
