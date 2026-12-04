package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 完成判定接线守卫（2026-11-10）。
 *
 * 本仓库有过"单测全绿但生产没接线"的事故，所以把关键接线钉在源码上：
 * ① 未完成时 journal 写 partial（不写 completed）并发 RunIncomplete + 持久 NOTICE；
 * ② 计划闸门 3 次、failed/blocked 必须带原因；
 * ③ 强验收闸门最多 2 次；
 * ④ Todo 闸门（仅本轮建过清单时）；
 * ⑤ 云端 preflight 只在第一步注入一次；
 * ⑥ 有界交付物不再清空工具。
 */
class CompletionGateWiringTest {

    private fun agentLoopSource(): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到 AgentLoop.kt（工作目录=${File(".").absolutePath}）")
    }

    @Test
    fun `incomplete runs write partial journal and emit RunIncomplete`() {
        val src = agentLoopSource()
        assertTrue(src.contains("RunJournalStore.finish(appContext, conversationId, runTag, \"partial\")"))
        assertTrue(src.contains("AgentEvent.RunIncomplete("))
        assertTrue(src.contains("verdict.incomplete"))
        assertTrue(src.contains("conversations.addNoticeMessage(conversationId, incompleteNotice)"))
        // 老客户端只认识 RunCompleted：未完成时不能提前发完成事件。
        assertFalse(
            "未完成分支必须在 RunCompleted 之前 return",
            Regex("RunIncomplete\\([\\s\\S]{0,400}?RunCompleted\\(").containsMatchIn(src),
        )
    }

    @Test
    fun `plan gate requires reasons and allows three rejections`() {
        val src = agentLoopSource()
        assertTrue(src.contains("RunCompletionGate.isPlanStepOpen(it)"))
        assertTrue(src.contains("maxOf(3, ModePolicy.planBlockLimit(effectiveMode))"))
        assertTrue(src.contains("RunCompletionGate.planOpenCount(planForCompletion?.steps.orEmpty())"))
    }

    @Test
    fun `strong acceptance gate is wired with two rejections`() {
        val src = agentLoopSource()
        assertTrue(src.contains("EvidenceGate.needsStrongEvidence(evidence)"))
        assertTrue(src.contains("gates.strongEvidenceBlocks < 2"))
        assertTrue(src.contains("EvidenceGate.strongInstruction()"))
        // 弱证据不再参与收口判定。
        assertFalse(src.contains("val needsEvidenceNow = agentSpec.evidenceGate && EvidenceGate.needsEvidence(evidence)"))
    }

    @Test
    fun `todo gate and retention are wired`() {
        val src = agentLoopSource()
        assertTrue(src.contains("gates.todoTouched"))
        assertTrue(src.contains("RunCompletionGate.todoOpenCount(gates.todoItems)"))
        assertTrue(src.contains("RunCompletionGate.todoGateMessage("))
        assertTrue(src.contains("RunCompletionGate.removedOpenTodos(gates.todoItems, updatedTodos)"))
        val store = File("app/src/main/java/com/mobileagent/agent/TodoStore.kt").takeIf { it.isFile }
            ?: File("src/main/java/com/mobileagent/agent/TodoStore.kt")
        val storeSrc = store.readText()
        assertTrue(storeSrc.contains("fun onRunEnded(conversationId: Long, status: String = \"completed\")"))
        assertTrue(storeSrc.contains("if (status == \"completed\")"))
    }

    @Test
    fun `cloud preflight is injected once on the first step`() {
        val src = agentLoopSource()
        // 2026-11-10：云端 preflight 既要开关开着，也要当前账号是会员（非会员不暴露云端、不注入）。
        assertTrue(src.contains("appSettings.cloudBuildEnabled && toolRegistry.cloudBuildAllowed()"))
        assertTrue(src.contains("CloudPreflight.needed(userText)"))
        assertTrue(src.contains("CloudPreflight.instruction()"))
        assertTrue(src.contains("gates.cloudEnvCalled = true"))
    }

    @Test
    fun `small scope no longer clears tools`() {
        val src = agentLoopSource()
        assertTrue(src.contains("【客户端·预算提示】有界交付物本轮已执行"))
        assertFalse(src.contains("有界交付物的验证预算已用完"))
        assertFalse(src.contains("有界逆向任务已到 "))
    }
}
