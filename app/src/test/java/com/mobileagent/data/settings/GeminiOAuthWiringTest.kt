package com.mobileagent.data.settings

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接线守卫（2026-11-04 P2，Gemini CLI 订阅账号）：登录、Code Assist 包装协议、项目 id、
 * 渠道构建、额度必须真的接上。
 */
class GeminiOAuthWiringTest {

    @Test
    fun routesUseGeminiAccountAndCodeAssistProtocol() {
        val src = source("data/settings/SettingsRepository.kt")
        assertTrue("failoverRoutes 必须走 geminiAccount.validAccount()", src.contains("geminiAccount.validAccount()"))
        assertTrue("必须带 Code Assist 项目 id", src.contains("codeAssistProject = account.project"))
        assertTrue("currentConfig 也要支持 Gemini 订阅账号",
            src.contains("preset.authKind == com.mobileagent.llm.ProviderAuth.GEMINI_OAUTH"))
        assertTrue("已登录判定要合并四个账号",
            src.contains("claudeLinked || chatGptLinked || copilotLinked || geminiLinked"))
    }

    @Test
    fun geminiClientWrapsCodeAssistRequestsAndUnwrapsResponses() {
        val client = source("llm/gemini/GeminiClient.kt")
        assertTrue("必须识别 Code Assist 协议", client.contains("GEMINI_CODE_ASSIST"))
        assertTrue("请求必须包一层 {model, project, request}", client.contains("wrapCodeAssistIfNeeded"))
        assertTrue("响应必须拆一层 {response}", client.contains("unwrapCodeAssist"))
        assertTrue("OAuth 必须用 Bearer 而不是 x-goog-api-key", client.contains("Authorization") && client.contains("Bearer"))
        val models = source("llm/LlmModels.kt")
        assertTrue("LlmConfig 要带 codeAssistProject", models.contains("codeAssistProject"))
        val dispatcher = source("llm/LlmDispatcher.kt")
        assertTrue("分发器要接 Code Assist", dispatcher.contains("GEMINI_CODE_ASSIST -> gemini"))
    }

    @Test
    fun accountRepositorySupportsLoopbackLoginAndEncryptsTokens() {
        val repo = source("data/remote/GeminiAccountRepository.kt")
        assertTrue("必须起本地回调服务", repo.contains("ServerSocket"))
        assertTrue("必须支持粘贴回调链接兜底", repo.contains("finishWithCallback"))
        assertTrue("token 必须加密落盘", repo.contains("keystore.encrypt"))
        assertTrue("必须能刷新登录态", repo.contains("client.refresh"))
        val oauth = source("data/remote/GeminiOAuth.kt")
        assertTrue("项目发现端点固化", oauth.contains("loadCodeAssist"))
        assertTrue("额度端点固化", oauth.contains("retrieveUserQuota"))
        val vm = source("ui/settings/SettingsViewModel.kt")
        assertTrue("UI 必须有登录入口", vm.contains("fun startGeminiLogin()"))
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
