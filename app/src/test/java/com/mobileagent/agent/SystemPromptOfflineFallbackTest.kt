package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 开源单机模式的系统提示词契约。
 *
 * 原设计（商业版）：安装包不内置完整规则，没有云端提示词时 [SystemPrompt.build] 返回空串。
 * 开源版没有后端，若继续返回空串，BYOK 单机模式就是"裸模型 + 工具"，体验不可用。
 *
 * 因此开源版在**未配置后端**时回退到最小系统提示（环境事实 + 注意事项 + 规则优先级），
 * 完整商业规则正文仍然只从云端下发。
 */
class SystemPromptOfflineFallbackTest {

    @Test
    fun `未配置后端时给最小系统提示而不是空串`() {
        val prompt = SystemPrompt.build(deviceInfo = "设备：TestDevice（Android 15）")
        assertTrue("开源单机模式必须有最小系统提示", prompt.isNotEmpty())
        assertTrue("最小提示应说明身份", prompt.contains("KAI"))
        assertTrue("最小提示应带设备事实", prompt.contains("TestDevice"))
    }

    @Test
    fun `最小提示不包含完整云端规则正文`() {
        val prompt = SystemPrompt.build(deviceInfo = "设备：TestDevice（Android 15）")
        // 完整云端提示是几万字级别的规则正文；本地兜底只应是几百字的环境说明。
        assertTrue("本地兜底不应膨胀成完整规则正文，实际长度=" + prompt.length, prompt.length < 3000)
        assertFalse("本地兜底不应包含云端专属的策略标题", prompt.contains("## 全局纪律"))
    }
}
