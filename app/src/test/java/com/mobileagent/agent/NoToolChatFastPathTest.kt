package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P0 固定开销：纯文本任务（翻译/解释/改写）不暴露工具、不路由技能。 */
class NoToolChatFastPathTest {

    @Test
    fun `translation and explanation are no-tool tasks`() {
        assertTrue(AgentLevels.isNoToolChatTask("Translate this sentence into Chinese: The quick brown fox jumps over the lazy dog."))
        assertTrue(AgentLevels.isNoToolChatTask("解释一下什么是幂等性"))
        assertTrue(AgentLevels.isNoToolChatTask("把这段话润色一下"))
    }

    @Test
    fun `tool-like or device tasks are not no-tool`() {
        listOf(
            "翻译这个文件里的内容",
            "解释一下这段 shell 命令并执行",
            "查一下今天的最新版本",
            "帮我安装这个 app",
            "分析这个 APK",
            "解释一下网页里的接口",
        ).forEach { assertFalse("不能误判：$it", AgentLevels.isNoToolChatTask(it)) }
    }

    @Test
    fun `agent loop wires the no-tool fast path`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        assertTrue(src.contains("val noToolChat = AgentLevels.isNoToolChatTask(userText)"))
        assertTrue(src.contains("if (noToolChat) {"))
        assertTrue(src.contains("invokedSkills.isEmpty() && !chitchat && !noToolChat && !consultOnly"))
        assertTrue(src.contains("if (chitchat || noToolChat || consultOnly) null"))
        assertTrue(src.contains("noToolChat = noToolChat,"))
    }
}
