package com.mobileagent.ui.chat

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 错误卡三动作（2026-11-16 体验批次 2）：继续/重来之外补「换渠道重试」「复制错误」——
 * 出错的正确解法不止重试一种，用户不该只能干瞪眼。
 */
class ErrorActionsWiringTest {

    @Test
    fun `error block offers switch channel and copy alongside retry`() {
        val chat = File("src/main/java/com/mobileagent/ui/chat/ChatScreen.kt").readText()
        assertTrue("错误卡应有换渠道按钮", chat.contains("换渠道重试"))
        assertTrue("错误卡应有复制按钮", chat.contains("复制错误"))
        assertTrue("复制应带原始错误（诊断用），无原文才退回本地化文本", chat.contains("raw.ifBlank { text }"))
    }

    @Test
    fun `view model switches provider then retries whole turn`() {
        val vm = File("src/main/java/com/mobileagent/ui/chat/ChatViewModel.kt").readText()
        assertTrue("ViewModel 应有换渠道重试入口", vm.contains("fun switchChannelAndRetry"))
        assertTrue("没配其他渠道时要指路而不是静默", vm.contains("模型与渠道"))
        assertTrue("ErrorMsg 应携带原始错误", vm.contains("val raw: String"))
    }

    @Test
    fun `settings exposes lightweight provider switch`() {
        val repo = File("src/main/java/com/mobileagent/data/settings/SettingsRepository.kt").readText()
        assertTrue("SettingsRepository 应有 switchProvider（只切渠道不动档案）", repo.contains("suspend fun switchProvider"))
    }
}
