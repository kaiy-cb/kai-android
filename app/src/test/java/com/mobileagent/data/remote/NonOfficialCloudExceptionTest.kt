package com.mobileagent.data.remote

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-19 MuMu 排查教训：debug 包用测试公钥验生产签名 → NonOfficialCloudException
 * 被 friendly() 的 IOException 分支吞成「网络连接失败」，误导排查方向一下午。
 * 契约：验签失败的用户可见文案必须含「云端身份」，与网络类文案可区分。
 */
class NonOfficialCloudExceptionTest {

    @Test
    fun `验签失败文案必须与网络失败文案可区分`() {
        val message = KaiAccountClient.NonOfficialCloudException().message.orEmpty()
        assertTrue("文案应说明是云端身份验证问题，实际：$message", message.contains("云端身份"))
        assertTrue(
            "验签失败不得被报成普通网络失败",
            !message.contains("网络连接失败"),
        )
    }
}
