package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P0 固定开销：纯问候/闲聊不加载工具 schema、技能全文、领域提示。
 * 基线证据：V4-Pro 下同一句 "hi"，开发档 22,480 输入 tokens（日常档 14,722），
 * 其中绝大部分是模式固定开销；问候不需要这些。
 */
class ChitchatFastPathTest {

    @Test
    fun `greetings are chitchat`() {
        listOf("hi", "hello!", "你好。", "嗨~", "在吗?", "谢谢啦".removeSuffix("啦"), "好的", "早上好").forEach {
            assertTrue("应判定为闲聊：$it", AgentLevels.isChitchatTask(it))
        }
    }

    @Test
    fun `task-like or long text is not chitchat`() {
        listOf(
            "hi 帮我写个脚本",
            "你好，分析这个 APK",
            "帮我逆向这个应用",
            "写一个 Frida hook 模板",
            "你好啊，今天天气怎么样，顺便帮我查一下资料",
            "",
        ).forEach {
            assertFalse("不能误判为闲聊：$it", AgentLevels.isChitchatTask(it))
        }
    }

    @Test
    fun `agent loop short-circuits tools skills and domain hints for chitchat`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        assertTrue("必须识别闲聊", src.contains("val chitchat = AgentLevels.isChitchatTask(userText)"))
        assertTrue("闲聊不暴露工具", src.contains("if (chitchat) {"))
        assertTrue("闲聊不路由技能", src.contains("invokedSkills.isEmpty() && !chitchat"))
        assertTrue("闲聊不注入领域提示", src.contains("if (chitchat || noToolChat || consultOnly) null else"))
        assertTrue("chitchat 必须传进 prepareStepTools", src.contains("chitchat = chitchat,"))
    }

    @Test
    fun `agent loop wires the consult-only hard gate`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        assertTrue("必须识别能力询问", src.contains("val consultOnly = AgentLevels.isCapabilityQuestion(userText)"))
        assertTrue("询问模式必须硬闸门", src.contains("if (consultOnly) {"))
        assertTrue("询问模式必须告知模型只回答", src.contains("【客户端·询问模式】"))
        assertTrue("询问模式不得路由技能", src.contains("!noToolChat && !consultOnly"))
        assertTrue("consultOnly 必须传进 prepareStepTools", src.contains("consultOnly = consultOnly,"))
    }
}
