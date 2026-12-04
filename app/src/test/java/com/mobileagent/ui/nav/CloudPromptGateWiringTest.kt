package com.mobileagent.ui.nav

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接线守卫（2026-11-15 批次②）：
 * 1) 聊天页顶部挂的是非阻塞横幅，不是全屏遮罩；全屏遮罩已删除；
 * 2) 云端内容未就绪时，发送入口必须被拦住并给出可操作文案；
 * 3) 横幅右上角仍可手动重试、可收起。
 */
class CloudPromptGateWiringTest {

    private fun read(path: String) = File(path).readText()

    @Test
    fun `chat screen uses banner instead of blocking overlay`() {
        val nav = read("src/main/java/com/mobileagent/ui/nav/AppNav.kt")
        assertTrue("聊天页应挂 CloudPromptGateBanner", nav.contains("CloudPromptGateBanner(promptGate"))
        assertFalse("不应再有无条件全屏遮罩", nav.contains("CloudPromptGateOverlay("))
    }

    @Test
    fun `send is blocked while prompt not ready`() {
        val vm = read("src/main/java/com/mobileagent/ui/chat/ChatViewModel.kt")
        assertTrue("send 应检查 promptReady", vm.contains("!contentSync.promptReady.value"))
        assertTrue("应给出可操作文案", vm.contains("云端内容还没准备好"))
        assertTrue("文案应指引顶部的重试", vm.contains("聊天页顶部的「重试」"))
    }

    @Test
    fun `banner has retry and dismiss`() {
        val gate = read("src/main/java/com/mobileagent/ui/nav/CloudPromptGate.kt")
        assertTrue(gate.contains("fun dismiss()"))
        assertTrue(gate.contains("showPromptGateBanner("))
        assertTrue("横幅上要有重试", gate.contains("viewModel::refresh"))
        assertTrue("横幅上要有收起", gate.contains("viewModel::dismiss"))
    }
}
