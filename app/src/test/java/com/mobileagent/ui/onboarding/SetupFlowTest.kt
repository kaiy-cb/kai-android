package com.mobileagent.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 开箱向导的显示条件回归：
 * 新装用户才进向导；配过模型的老用户与"跳过一次"的用户都永远不被再打扰。
 */
class SetupFlowTest {

    @Test
    fun `fresh install sees setup`() {
        assertTrue(SetupFlow.needsSetup(onboardingDone = false, configured = false))
    }

    @Test
    fun `configured user never sees setup`() {
        // 老版本升级上来的用户：onboardingDone 从未写过，但早就配好了模型
        assertFalse(SetupFlow.needsSetup(onboardingDone = false, configured = true))
    }

    @Test
    fun `finishing or skipping never shows again`() {
        // 在向导里跳过了、但没配置模型：不能再弹（发消息时聊天页会给出「去配置」引导）
        assertFalse(SetupFlow.needsSetup(onboardingDone = true, configured = false))
        assertFalse(SetupFlow.needsSetup(onboardingDone = true, configured = true))
    }

    @Test
    fun `debug force overrides everything`() {
        // 真机验证专用：强制位只为复现"新装机首启"
        assertTrue(SetupFlow.needsSetup(onboardingDone = true, configured = true, debugForce = true))
    }

    @Test
    fun `steps are five in reading order`() {
        // TERMINAL 是用户指定的**必装步骤**（"必须要求下载成功，下载成功后才能正常使用"）
        assertEquals(
            listOf(
                SetupStep.WELCOME,
                SetupStep.MODEL,
                SetupStep.TERMINAL,
                SetupStep.PERMISSIONS,
                SetupStep.DONE,
            ),
            SetupStep.entries.toList(),
        )
    }

    @Test
    fun `examples are concrete tasks`() {
        assertTrue(SetupFlow.EXAMPLES.isNotEmpty())
        assertTrue(SetupFlow.EXAMPLES.all { it.isNotBlank() })
    }

    // ---------- 必需项门槛（核心项不给不让过；通知与 root 不是必需） ----------

    @Test
    fun `all required ready means nothing missing`() {
        assertTrue(
            SetupFlow.requiredMissing(uiChannelReady = true, fileAccessReady = true).isEmpty(),
        )
    }

    @Test
    fun `missing required items are listed`() {
        val missing = SetupFlow.requiredMissing(uiChannelReady = false, fileAccessReady = true)
        assertEquals(listOf("操作手机界面"), missing)
        val both = SetupFlow.requiredMissing(uiChannelReady = false, fileAccessReady = false)
        assertEquals(listOf("操作手机界面", "所有文件访问"), both)
    }

    @Test
    fun `notifications are not a required gate`() {
        // 用户明确要求：通知权限不得 100% 强制（只影响提醒送达，不给也能用）。
        // 这里锁定签名——requiredMissing 不接受也不检查通知状态。
        assertTrue(SetupFlow.requiredMissing(uiChannelReady = true, fileAccessReady = true).isEmpty())
    }

    // ---------- 配置模型步骤的放行条件 ----------

    @Test
    fun `model step passes with saved key`() {
        assertTrue(
            SetupFlow.modelStepReady("https://api.deepseek.com/v1", "deepseek-flash", true, "", false),
        )
    }

    @Test
    fun `model step passes with just typed key`() {
        assertTrue(SetupFlow.modelStepReady("https://x/v1", "m", false, "sk-123", false))
    }

    @Test
    fun `model step passes for keyless endpoints without any key`() {
        assertTrue(SetupFlow.modelStepReady("http://127.0.0.1:8080/v1", "mock", false, "", true))
    }

    @Test
    fun `model step blocks without key or address`() {
        assertFalse(SetupFlow.modelStepReady("https://x/v1", "m", false, "", false))
        assertFalse(SetupFlow.modelStepReady("", "m", true, "", false))
        assertFalse(SetupFlow.modelStepReady("https://x/v1", "", true, "", false))
    }
}
