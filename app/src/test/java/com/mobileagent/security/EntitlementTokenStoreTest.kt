package com.mobileagent.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H10 短期权益 token 缓存的行为（纯 Kotlin，不依赖 Android）。
 * 关键语义：
 *  - 过期/临界 token 返回 null（拦截器不会携带过期 token）；
 *  - 无 token 或剩余 < 60s 需要刷新；
 *  - clear 后立即失效（登出/换账号不能继承上一个账号的权益）。
 */
class EntitlementTokenStoreTest {

    @Test
    fun `fresh token is returned and does not need refresh`() {
        EntitlementTokenStore.update("tok-1", System.currentTimeMillis() / 1000 + 600)
        assertEquals("tok-1", EntitlementTokenStore.token())
        assertFalse(EntitlementTokenStore.needsRefresh())
        EntitlementTokenStore.clear()
    }

    @Test
    fun `token inside refresh window needs refresh`() {
        EntitlementTokenStore.update("tok-2", System.currentTimeMillis() / 1000 + 30)
        assertTrue(EntitlementTokenStore.needsRefresh())
        EntitlementTokenStore.clear()
    }

    @Test
    fun `expired token is not returned`() {
        EntitlementTokenStore.update("tok-3", System.currentTimeMillis() / 1000 - 5)
        assertNull(EntitlementTokenStore.token())
        assertTrue(EntitlementTokenStore.needsRefresh())
        EntitlementTokenStore.clear()
    }

    @Test
    fun `clear resets everything`() {
        EntitlementTokenStore.update("tok-4", System.currentTimeMillis() / 1000 + 600)
        EntitlementTokenStore.clear()
        assertNull(EntitlementTokenStore.token())
        assertTrue(EntitlementTokenStore.needsRefresh())
    }
}
