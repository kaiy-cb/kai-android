package com.mobileagent.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Test

class EntryRouteTest {

    @Test
    fun `no token goes to login even on a fresh device`() {
        // 登录排在引导之前（用户定的流程）：新装机也得先登录
        assertEquals(EntryRoute.Stage.LOGIN, EntryRoute.decide(hasToken = false, needsSetup = true))
    }

    @Test
    fun `logged in first time goes to setup`() {
        assertEquals(EntryRoute.Stage.SETUP, EntryRoute.decide(hasToken = true, needsSetup = true))
    }

    @Test
    fun `logged in old user goes straight to main`() {
        assertEquals(EntryRoute.Stage.MAIN, EntryRoute.decide(hasToken = true, needsSetup = false))
    }

    @Test
    fun `未配置后端时不强制登录（开源版单机模式）`() {
        assertEquals(
            EntryRoute.Stage.SETUP,
            EntryRoute.decide(hasToken = false, needsSetup = true, serverConfigured = false),
        )
        assertEquals(
            EntryRoute.Stage.MAIN,
            EntryRoute.decide(hasToken = false, needsSetup = false, serverConfigured = false),
        )
        // 本地残留旧 token 但没配置后端：也不能卡在登录页
        assertEquals(
            EntryRoute.Stage.MAIN,
            EntryRoute.decide(hasToken = true, needsSetup = false, serverConfigured = false),
        )
    }

    @Test
    fun `after login first time goes to setup`() {
        assertEquals(EntryRoute.Stage.SETUP, EntryRoute.afterLogin(needsSetup = true))
    }

    @Test
    fun `after login old user goes to main`() {
        assertEquals(EntryRoute.Stage.MAIN, EntryRoute.afterLogin(needsSetup = false))
    }
}
