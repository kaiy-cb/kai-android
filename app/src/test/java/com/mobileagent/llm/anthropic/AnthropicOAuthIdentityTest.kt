package com.mobileagent.llm.anthropic

import com.mobileagent.data.remote.ClaudeOAuth
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Claude 订阅账号（OAuth）请求体契约（2026-11-04 P2）。
 *
 * Claude Code 订阅 token 的推理请求必须：
 * - system 第一块 = 官方身份句（否则 403）；
 * - 实际系统提示词放在后面（带缓存断点）。
 * 这里直接解析生成的 JSON 断言结构，防止以后重构时把这个"隐形要求"弄丢。
 */
class AnthropicOAuthIdentityTest {

    private fun systemBlocks(body: String): List<String> =
        Json.parseToJsonElement(body).jsonObject["system"]!!.jsonArray.map {
            it.jsonObject["text"]!!.jsonPrimitive.content
        }

    @Test
    fun oauthRequestPrependsClaudeCodeIdentityBlock() {
        val body = AnthropicMapper.buildRequestBody(
            model = "claude-sonnet-4-5",
            messages = listOf(
                LlmMessage(Role.SYSTEM, "KAI 的系统提示词"),
                LlmMessage(Role.USER, "你好"),
            ),
            tools = emptyList(),
            stream = true,
            oauthIdentity = true,
        )
        val blocks = systemBlocks(body)
        assertEquals(2, blocks.size)
        assertEquals(ClaudeOAuth.IDENTITY, blocks[0])
        assertTrue(blocks[1].contains("KAI 的系统提示词"))
    }

    @Test
    fun apiKeyRequestKeepsSingleSystemBlock() {
        val body = AnthropicMapper.buildRequestBody(
            model = "claude-sonnet-4-5",
            messages = listOf(
                LlmMessage(Role.SYSTEM, "KAI 的系统提示词"),
                LlmMessage(Role.USER, "你好"),
            ),
            tools = emptyList(),
            stream = false,
        )
        val blocks = systemBlocks(body)
        assertEquals(1, blocks.size)
        assertTrue(blocks[0].contains("KAI 的系统提示词"))
    }

    @Test
    fun oauthRequestWithoutSystemStillCarriesIdentity() {
        val body = AnthropicMapper.buildRequestBody(
            model = "claude-sonnet-4-5",
            messages = listOf(LlmMessage(Role.USER, "只发用户消息")),
            tools = emptyList(),
            stream = false,
            oauthIdentity = true,
        )
        val blocks = systemBlocks(body)
        assertEquals(1, blocks.size)
        assertEquals(ClaudeOAuth.IDENTITY, blocks[0])
    }
}
