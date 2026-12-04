package com.mobileagent.data.settings

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接线守卫（2026-11-04 P2，Claude Code 订阅账号）：光有 OAuth 流程不够，
 * 必须真的接进「渠道构建 → 请求头 → system 身份块 → 额度查询」整条链路，
 * 否则用户在设置里登录成功、聊天却还是用 x-api-key 空 key 发请求。
 *
 * 仓库先例：SpawnAgentsTimeoutWiringTest / BackgroundVerifyExposureWiringTest /
 * PlanModeGateWiringTest（只改纯逻辑不接线 = 生产不生效、单测还全绿）。
 */
class ClaudeOAuthWiringTest {

    @Test
    fun routesUseOauthTokenAndFlagForClaudeCode() {
        val src = source("data/settings/SettingsRepository.kt")
        assertTrue("failoverRoutes 必须走 claudeAccount.accessToken()", src.contains("claudeAccount.accessToken()"))
        assertTrue("OAuth 渠道必须标记 config.oauth = true", src.contains("oauth = true"))
        assertTrue("currentConfig 也必须支持 OAuth（标题生成/压缩等辅助请求）",
            src.contains("preset.authKind == com.mobileagent.llm.ProviderAuth.CLAUDE_OAUTH"))
    }

    @Test
    fun anthropicClientSwitchesAuthAndIdentityForOauth() {
        val client = source("llm/anthropic/AnthropicClient.kt")
        assertTrue("OAuth 时用 Authorization: Bearer", client.contains("\"Authorization\"") && client.contains("Bearer"))
        assertTrue("OAuth 时必须带 anthropic-beta 头", client.contains("ClaudeOAuth.BETA_HEADER"))
        assertTrue("请求体必须告知 mapper 注入身份块", client.contains("oauthIdentity = config.oauth"))
        val mapper = source("llm/anthropic/AnthropicMapper.kt")
        assertTrue("system 第一块必须是 Claude Code 身份句", mapper.contains("ClaudeOAuth.IDENTITY"))
        val models = source("llm/LlmModels.kt")
        assertTrue("LlmConfig 必须有 oauth 标记", models.contains("val oauth: Boolean = false"))
    }

    @Test
    fun accountRepositoryStoresEncryptedTokensAndRefreshes() {
        val repo = source("data/remote/ClaudeAccountRepository.kt")
        assertTrue("access token 必须加密落盘", repo.contains("keystore.encrypt"))
        assertTrue("临期必须用 refresh_token 刷新", repo.contains("oauth.refresh"))
        assertTrue("退出登录清空本地凭证", repo.contains("suspend fun clear()"))
        val oauth = source("data/remote/ClaudeOAuth.kt")
        assertTrue("官方 client_id 固化", oauth.contains("9d1c250a-e61b-44d9-88ed-5944d1962f5e"))
        assertTrue("额度接口固化", oauth.contains("api/oauth/usage"))
        // 安全：token 不得写进日志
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
