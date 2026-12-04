package com.mobileagent.data.repo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云同步的会员门禁（2026-10-28：服务端 `cloud_sync` 功能点 = pro）。
 *
 * 纯逻辑测试锁两件事：
 * 1. **非会员即使已登录、开关全开，也不允许进入任何同步路径**（手动/启动/自动）；
 * 2. 会员恢复（false→true）才补一次重试，避免快照每 5 分钟刷新都重放一轮全量同步。
 */
class CloudSyncMembershipTest {

    @Test
    fun `non member never enters cloud sync even when logged in`() {
        assertFalse(CloudSyncRules.shouldRunCloudSync(entitled = false, loggedIn = true))
        assertFalse(CloudSyncRules.shouldRunCloudSync(entitled = false, loggedIn = false))
    }

    @Test
    fun `member must be logged in to sync`() {
        assertTrue(CloudSyncRules.shouldRunCloudSync(entitled = true, loggedIn = true))
        assertFalse(CloudSyncRules.shouldRunCloudSync(entitled = true, loggedIn = false))
    }

    @Test
    fun `retry only when membership is restored`() {
        assertTrue(
            "会员恢复（false→true）要补一轮",
            CloudSyncRules.shouldRetryOnMembershipChange(previousAllowed = false, currentAllowed = true),
        )
        assertFalse(
            "一直是会员：每次快照刷新不能都触发全量同步",
            CloudSyncRules.shouldRetryOnMembershipChange(previousAllowed = true, currentAllowed = true),
        )
        assertFalse(
            "会员失效：已开跑的同步由服务端拦，客户端不在这里触发",
            CloudSyncRules.shouldRetryOnMembershipChange(previousAllowed = true, currentAllowed = false),
        )
        assertFalse(
            "一直非会员：不触发",
            CloudSyncRules.shouldRetryOnMembershipChange(previousAllowed = false, currentAllowed = false),
        )
    }

    @Test
    fun `non member with switches still on must force disable them`() {
        // 2026-11-05 用户要求：会员到期/非会员时，账号数据开关不能继续开着。
        assertTrue(CloudSyncRules.shouldRevokeSwitches(entitled = false, anySwitchOn = true))
        assertFalse(CloudSyncRules.shouldRevokeSwitches(entitled = true, anySwitchOn = true))
        assertFalse(CloudSyncRules.shouldRevokeSwitches(entitled = false, anySwitchOn = false))
    }

    @Test
    fun `existing launch rule still requires switches login and idle`() {
        // 回归：既有规则语义不能被会员门禁改动
        assertTrue(CloudSyncRules.shouldLaunchSync(anyEnabled = true, loggedIn = true, busy = false))
        assertFalse(CloudSyncRules.shouldLaunchSync(anyEnabled = false, loggedIn = true, busy = false))
        assertFalse(CloudSyncRules.shouldLaunchSync(anyEnabled = true, loggedIn = false, busy = false))
        assertFalse(CloudSyncRules.shouldLaunchSync(anyEnabled = true, loggedIn = true, busy = true))
    }
}
