package com.mobileagent.data.settings

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接线守卫（2026-11-04 P2，ChatGPT/Codex 订阅账号）：登录流程、请求头、渠道构建、
 * 额度查询必须真的接到生产链路上（仓库先例：只改纯逻辑不接线 = 生产不生效）。
 */
class ChatGptOAuthWiringTest {

    @Test
    fun routesUseChatGptAccountAndOauthFlag() {
        val src = source("data/settings/SettingsRepository.kt")
        assertTrue("failoverRoutes 必须走 chatGptAccount.validAccount()", src.contains("chatGptAccount.validAccount()"))
        assertTrue("必须带上 chatgptAccountId（Codex 后端要求）", src.contains("chatgptAccountId = account.accountId"))
        assertTrue(
            "currentConfig 也要支持 ChatGPT 订阅账号",
            src.contains("preset.authKind == com.mobileagent.llm.ProviderAuth.CHATGPT_OAUTH"),
        )
        assertTrue("已登录判定要合并两个账号", src.contains("claudeLinked || chatGptLinked"))
    }

    @Test
    fun responsesClientSendsCodexSubscriptionHeaders() {
        val client = source("llm/responses/OpenAiResponsesClient.kt")
        assertTrue("必须带 chatgpt-account-id", client.contains("chatgpt-account-id"))
        assertTrue("必须带 originator", client.contains("ChatGptOAuth.ORIGINATOR"))
        assertTrue("必须带 OpenAI-Beta", client.contains("ChatGptOAuth.BETA_HEADER"))
        assertTrue("订阅请求要 SSE", client.contains("text/event-stream"))
        val models = source("llm/LlmModels.kt")
        assertTrue("LlmConfig 要携带 chatgptAccountId", models.contains("chatgptAccountId"))
    }

    @Test
    fun accountRepositoryEncryptsTokensAndSupportsDeviceLogin() {
        val repo = source("data/remote/ChatGptAccountRepository.kt")
        assertTrue("token 必须加密落盘", repo.contains("keystore.encrypt"))
        assertTrue("必须能刷新登录态", repo.contains("oauth.refresh"))
        assertTrue("必须支持设备码轮询", repo.contains("pollDeviceLogin"))
        val oauth = source("data/remote/ChatGptOAuth.kt")
        assertTrue("设备码端点固化", oauth.contains("oauth/device/code"))
        assertTrue("额度接口固化", oauth.contains("wham/usage"))
        val vm = source("ui/settings/SettingsViewModel.kt")
        assertTrue("UI 必须有登录入口", vm.contains("fun startChatGptLogin()"))
        assertTrue("登录后要刷新已配置状态", vm.contains("refreshLinkedAccountIds()"))
        // 安全：不得把 token 打进日志
        assertFalse("不得 log token", repo.contains("Log.") && repo.contains("accessToken"))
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
