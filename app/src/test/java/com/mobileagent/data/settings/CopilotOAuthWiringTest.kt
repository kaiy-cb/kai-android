package com.mobileagent.data.settings

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接线守卫（2026-11-04 P2，GitHub Copilot 订阅账号）：登录、请求头、渠道、额度必须真的接上。
 */
class CopilotOAuthWiringTest {

    @Test
    fun routesUseCopilotAccountAndHeaders() {
        val src = source("data/settings/SettingsRepository.kt")
        assertTrue("failoverRoutes 必须走 githubCopilotAccount.validAccount()",
            src.contains("githubCopilotAccount.validAccount()"))
        assertTrue("Copilot 请求必须带 Copilot-Integration-Id",
            src.contains("Copilot-Integration-Id"))
        assertTrue("currentConfig 也要支持 Copilot 订阅账号",
            src.contains("preset.authKind == com.mobileagent.llm.ProviderAuth.COPILOT_OAUTH"))
        assertTrue("已登录判定要合并三个账号", src.contains("claudeLinked || chatGptLinked || copilotLinked"))
    }

    @Test
    fun clientsApplyExtraHeadersAndCopilotTokenExchange() {
        val openAi = source("llm/openai/OpenAiClient.kt")
        assertTrue("OpenAI 客户端必须应用 extraHeaders", openAi.contains("config.extraHeaders"))
        val models = source("llm/LlmModels.kt")
        assertTrue("LlmConfig 必须支持 extraHeaders", models.contains("extraHeaders"))
        val repo = source("data/remote/GitHubCopilotAccountRepository.kt")
        assertTrue("必须能换 Copilot token", repo.contains("exchangeCopilotToken"))
        assertTrue("token 必须加密落盘", repo.contains("keystore.encrypt"))
        assertTrue("必须支持设备码轮询", repo.contains("pollDeviceLogin"))
        val client = source("data/remote/GitHubCopilotClient.kt")
        assertTrue("必须实现 Copilot token 兑换", client.contains("exchangeCopilotToken"))
        assertTrue("必须实现额度查询", client.contains("queryUsage"))
        val oauth = source("data/remote/GitHubCopilotOAuth.kt")
        assertTrue("Copilot token 端点固化", oauth.contains("copilot_internal/v2/token"))
        assertTrue("额度接口固化", oauth.contains("copilot_internal/user"))
        assertTrue("聊天端点固化", oauth.contains("api.githubcopilot.com"))
        val vm = source("ui/settings/SettingsViewModel.kt")
        assertTrue("UI 必须有登录入口", vm.contains("fun startCopilotLogin()"))
        assertFalse("不得 log token", repo.contains("Log.") && repo.contains("copilotToken"))
    }

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }
}
