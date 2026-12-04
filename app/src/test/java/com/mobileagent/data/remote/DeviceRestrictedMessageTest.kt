package com.mobileagent.data.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户反馈（2026-11-04）：设备校验失败时直接显示「这台设备被限制使用（apk_sha256_mismatch）」，
 * 既吓人又暴露内部代号。约束：用户界面只给可操作的中文提示，内部原因只写日志。
 */
class DeviceRestrictedMessageTest {

    @Test
    fun `reason code is not shown to user`() {
        val t = KaiAccountClient.DeviceRestricted("apk_sha256_mismatch")
        val msg = t.message.orEmpty()
        assertTrue(msg, msg.contains("请安装官方渠道最新版本"))
        assertFalse("不能把内部代号直接展示", msg.contains("apk_sha256"))
        assertFalse("不能吓用户说'被限制使用'", msg.contains("被限制使用"))
        // 内部原因仍保留，供日志排查
        assertTrue(t.detail.contains("apk_sha256_mismatch"))
    }
}
