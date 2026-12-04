package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P1 计划强制（2026-11-08）：复杂开发/逆向任务先用 plan 写 3 步计划，代码强制补提醒。 */
class PlanFirstEnforcementTest {

    @Test
    fun `complex develop and reverse tasks need a plan first`() {
        assertTrue(AgentLevels.needsPlanFirst(AgentLevel.REVERSE, "分析这个 APK 的加固方式和脱壳路线"))
        assertTrue(AgentLevels.needsPlanFirst(AgentLevel.REVERSE, "逆向分析应用的登录校验流程"))
        assertTrue(AgentLevels.needsPlanFirst(AgentLevel.DEVELOP, "实现一个多文件 Android 项目，包含 ViewModel 和 UI"))
        assertTrue(AgentLevels.needsPlanFirst(AgentLevel.DEVELOP, "帮我重构这个项目的网络层并补测试"))
    }

    @Test
    fun `simple or bounded tasks do not force a plan`() {
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.DEVELOP, "hi"))
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.DEVELOP, "写一个 Compose 页面"))
    }

    @Test
    fun `small fixes do not force a plan`() {
        // 2026-11-21 用户反馈"改了半年合着只是制定计划，根本不动手"：
        // 单文件修改/修小 bug/小优化直接动手，不再强制先写 3 步计划。
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.DEVELOP, "修复登录按钮点不了的问题"))
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.DEVELOP, "把 demo.py 的 print(1) 改成 print(2)"))
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.DEVELOP, "优化一下这个函数的性能"))
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.REVERSE, "分析一下这个函数为什么返回空"))
    }

    @Test
    fun `daily and bounded script tasks are exempt`() {
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.DAILY, "分析这个 APK 的加固方式和脱壳路线，给完整方案"))
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.REVERSE, "写一个 Frida hook 模板（脚本）"))
    }

    @Test
    fun `long task stage budget is meaningful and wired`() {
        org.junit.Assert.assertTrue(
            "前瞻式预算必须在 30k~80k",
            AgentLevels.LONG_TASK_MAX_PROMPT_TOKENS in 30_000..80_000,
        )
    }
    @Test
    fun `agent loop enforces and reinjects the plan nudge`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        assertTrue(src.contains("needsPlanFirst(agentSpec.effective, userText)"))
        assertTrue(src.contains("gates.planFirstNudges < 1"))
        assertTrue(src.contains("gates.planFirstInstruction = planNote"))
        assertTrue(src.contains("gates.planFirstInstruction?.let { add(LlmMessage(Role.USER, it)) }"))
        assertTrue(src.contains("result.toolCalls.none { it.name == \"plan\" || it.name == \"todo_write\" }"))
        assertTrue(src.contains("projectedNextPrompt >= stagePromptLimit"))
        assertTrue(src.contains("step > stageStepLimit"))
        assertTrue(src.contains("【客户端·自动继续】"))
        assertTrue(src.contains("gates.stageExtensions += 1"))
        assertTrue(src.contains("gates.stageClosed = true"))
        assertTrue(src.contains("if (gates.stageClosed) {"))
        assertTrue(src.contains("阶段预算已到：本轮先交付阶段成果"))
        assertTrue(src.contains("直接用已有证据回答用户原问题"))
        assertTrue(src.contains("【客户端·计划提示】"))
        assertTrue("计划提示必须要求立刻动手，不能停在计划上", src.contains("立刻开始第一步"))
        assertTrue("计划提醒不能只说计划", src.contains("不要只输出计划"))
    }
}
