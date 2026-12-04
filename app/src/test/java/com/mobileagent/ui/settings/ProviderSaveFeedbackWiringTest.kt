package com.mobileagent.ui.settings

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 保存校验提示接线守卫（2026-11-16）。
 *
 * 真机复现：供应商详情页没有 Snackbar 收集者，`validateBeforeSave` 只发 `_message`，
 * 用户点「保存」后界面毫无反应。修复要求两段都成立：
 * 1) ViewModel 把原因写回 `FormState.saveFeedback`（成功时清掉旧提示）；
 * 2) 详情页在底部按钮上方渲染这条提示。
 * 任何一段被删掉，这里必须变红。
 */
class ProviderSaveFeedbackWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relative"),
            File("app/src/main/java/com/mobileagent/$relative"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $relative（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun `save failure is written into form state`() {
        val vm = source("ui/settings/SettingsViewModel.kt")
        assertTrue("校验失败必须写 saveFeedback 才能被详情页看到", vm.contains("saveFeedback = reason"))
        assertTrue("保存成功必须清掉上一次的失败提示", vm.contains("copy(saveFeedback = null)"))
    }

    @Test
    fun `provider screen renders the save feedback`() {
        val ui = source("ui/settings/SettingsSubpages.kt")
        assertTrue("详情页必须渲染 form.saveFeedback", ui.contains("form.saveFeedback?.let"))
        assertTrue(
            "保存失败提示必须是危险级横幅（与测试连接失败一致）",
            ui.contains("KaiBannerLevel.Danger, text = reason"),
        )
    }

    @Test
    fun `editing fields clears stale feedback`() {
        val vm = source("ui/settings/SettingsViewModel.kt")
        assertTrue("改地址要清旧提示", vm.contains("copy(baseUrl = value, saveFeedback = null)"))
        assertTrue("改模型要清旧提示", vm.contains("copy(model = value, saveFeedback = null)"))
        assertTrue("改 Key 要清旧提示", vm.contains("copy(apiKeyInput = value, saveFeedback = null)"))
    }
}
