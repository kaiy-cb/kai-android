package com.mobileagent.llm

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 协议硬约束回归测试。
 *
 * 真机事故：DeepSeek 的协议被写成 OPENAI_RESPONSES → 请求打到
 * https://api.deepseek.com/v1/responses（DeepSeek 不认这个路径）→ 上游既不返回也不报错，
 * 聊天页「正在思考…」卡 100 多秒。根因是协议可以被人为/历史配置改错。
 *
 * 规则：**非自定义供应商一律用预设协议**；只有自定义配置（中转站/自建端点）可以自选。
 */
class ProviderProtocolRuleTest {

    @Test
    fun knownProvidersAlwaysUseTheirNativeProtocol() {
        // DeepSeek 只实现 OpenAI 兼容：就算存储里是 Responses（历史误配置），也必须纠正回 OPENAI
        assertEquals(ProviderProtocol.OPENAI, ProviderRegistry.effectiveProtocol("deepseek", ProviderProtocol.OPENAI_RESPONSES))
        assertEquals(ProviderProtocol.OPENAI, ProviderRegistry.effectiveProtocol("moonshot", ProviderProtocol.GEMINI))
        assertEquals(ProviderProtocol.OPENAI, ProviderRegistry.effectiveProtocol("openai", ProviderProtocol.OPENAI_RESPONSES))
        // 原生就是别的协议的，也不会被改错
        assertEquals(ProviderProtocol.ANTHROPIC, ProviderRegistry.effectiveProtocol("anthropic", ProviderProtocol.OPENAI))
        assertEquals(ProviderProtocol.GEMINI, ProviderRegistry.effectiveProtocol("gemini", ProviderProtocol.OPENAI))
    }

    @Test
    fun customEndpointsKeepTheUserChosenProtocol() {
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, ProviderRegistry.effectiveProtocol("custom", ProviderProtocol.OPENAI_RESPONSES))
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, ProviderRegistry.effectiveProtocol("custom_3", ProviderProtocol.OPENAI_RESPONSES))
        assertEquals(ProviderProtocol.ANTHROPIC, ProviderRegistry.effectiveProtocol("custom_2", ProviderProtocol.ANTHROPIC))
    }
}
