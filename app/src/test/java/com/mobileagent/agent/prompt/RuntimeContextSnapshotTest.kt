package com.mobileagent.agent.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1.2 运行时上下文快照（DSH PromptContext 的 KAI 版）行为锁定。
 *
 * 这些断言保护三件事：
 * 1. **空事实不注入**（不白花 token、不给模型塞空消息）；
 * 2. 文案明确"不是用户新消息"（否则模型可能把快照当新任务、跑偏）；
 * 3. 渲染确定性（同样的输入逐字节相同）——它是 prompt cache 的尾段，抖动越小越好。
 */
class RuntimeContextSnapshotTest {

    @Test
    fun emptyFactsRenderNothing() {
        assertNull(RuntimeContextSnapshot.render(RuntimeContextFacts()))
        assertNull(
            RuntimeContextSnapshot.render(
                RuntimeContextFacts(droppedCount = 0, currentTime = "   "),
            ),
        )
        assertTrue(RuntimeContextFacts(droppedCount = 0, currentTime = "").isEmpty)
    }

    @Test
    fun droppedCountOnly() {
        val text = RuntimeContextSnapshot.render(RuntimeContextFacts(droppedCount = 3))!!
        assertTrue(text.startsWith(RuntimeContextSnapshot.HEADER))
        assertTrue(text.contains("最早的 3 条"))
        assertFalse(text.contains("当前时间"))
    }

    @Test
    fun timeOnly() {
        val text = RuntimeContextSnapshot.render(
            RuntimeContextFacts(currentTime = "2026-11-07 19:30"),
        )!!
        assertTrue(text.startsWith(RuntimeContextSnapshot.HEADER))
        assertTrue(text.contains("当前时间：2026-11-07 19:30"))
        assertFalse(text.contains("历史省略"))
    }

    @Test
    fun bothFactsKeepStableOrder() {
        val text = RuntimeContextSnapshot.render(
            RuntimeContextFacts(droppedCount = 12, currentTime = "2026-11-07 19:30"),
        )!!
        val droppedAt = text.indexOf("历史省略")
        val timeAt = text.indexOf("当前时间")
        assertTrue("历史省略应在时间之前（顺序稳定）", droppedAt in 0 until timeAt)
    }

    @Test
    fun headerMakesItClearThisIsNotAUserMessage() {
        // 关键防呆：快照是模型可见的 user-role 消息，必须防止被当成"用户刚下达的新任务"。
        assertTrue(RuntimeContextSnapshot.HEADER.contains("不是用户新消息"))
        assertTrue(RuntimeContextSnapshot.HEADER.contains("事实快照"))
        // 不能暴露内部实现/服务端细节（R12）。
        assertFalse(RuntimeContextSnapshot.HEADER.contains("服务端"))
        assertFalse(RuntimeContextSnapshot.HEADER.contains("prompt"))
    }

    @Test
    fun renderingIsDeterministic() {
        val facts = RuntimeContextFacts(droppedCount = 5, currentTime = "2026-11-07 19:30")
        assertEquals(
            RuntimeContextSnapshot.render(facts),
            RuntimeContextSnapshot.render(facts),
        )
    }

    @Test
    fun unfinishedWorkflowIsAFactWithResumeHint() {
        // P1.3 步2：上次团队任务被中断 → 快照要告诉模型"有未完成运行 + 怎么续跑"。
        val notice = "未完成的团队任务 wf-1700000000000-0042（已完成 1/3 步）。还有 2 步要执行（#2、#3）；" +
            "已完成步骤的交接会复用。 如需继续，调用 spawn_agents 并传 resume_run_id=wf-1700000000000-0042。"
        val text = RuntimeContextSnapshot.render(
            RuntimeContextFacts(currentTime = "2026-11-07 19:30", unfinishedWorkflow = notice),
        )!!
        assertTrue(text.contains("未完成团队任务"))
        assertTrue(text.contains("resume_run_id=wf-1700000000000-0042"))
        assertTrue("顺序稳定：未完成团队任务在时间之前", text.indexOf("未完成团队任务") < text.indexOf("当前时间"))
    }

    @Test
    fun blankUnfinishedWorkflowIsNotRendered() {
        val text = RuntimeContextSnapshot.render(
            RuntimeContextFacts(currentTime = "2026-11-07 19:30", unfinishedWorkflow = "   "),
        )!!
        assertFalse(text.contains("未完成团队任务"))
    }

    @Test
    fun unfinishedWorkflowAloneIsEnoughToInject() {
        val facts = RuntimeContextFacts(unfinishedWorkflow = "未完成的团队任务 wf-1（已完成 0/2 步）。")
        assertFalse("只有这一个事实也必须注入", facts.isEmpty)
        assertTrue(RuntimeContextSnapshot.render(facts)!!.contains("wf-1"))
    }

    // ---------- 2026-11-19 防遗忘（用户实机"还没压缩就开始忘记上面的内容"） ----------

    @Test
    fun taskGoalTodoAndPlanAreInjectedEveryStep() {
        // 业界做法（Claude Code todo / SCAN / 状态外部化）：任务状态每步重注入尾部，
        // 历史被裁掉的是过程，目标/清单/计划永远在。
        val text = RuntimeContextSnapshot.render(
            RuntimeContextFacts(
                droppedCount = 20,
                currentTask = "分析这个 APK 的反调试逻辑并给绕过方案",
                todoLines = listOf("▶ 定位 ptrace 检测点", "· 写 Frida hook", "· 验证"),
                planLines = listOf("1. [pending] 静态扫描 native 库"),
            ),
        )!!
        assertTrue(text.contains("本轮任务目标"))
        assertTrue(text.contains("反调试逻辑"))
        assertTrue(text.contains("任务清单"))
        assertTrue(text.contains("▶ 定位 ptrace 检测点"))
        assertTrue(text.contains("计划未完成步骤"))
        assertTrue(text.contains("静态扫描 native 库"))
        // 裁掉历史时明确告诉模型"以目标/清单为准"，而不是让它猜
        assertTrue(text.contains("以上面的任务目标/清单为准"))
    }

    @Test
    fun taskGoalAloneTriggersInjectionAndOrderIsStable() {
        val facts = RuntimeContextFacts(currentTask = "给 dice.html 加音效")
        assertFalse("只有任务目标也必须注入（历史还没裁时同样适用）", facts.isEmpty)
        val text = RuntimeContextSnapshot.render(
            facts.copy(droppedCount = 8, todoLines = listOf("· 找音效素材")),
        )!!
        val order = listOf(
            text.indexOf("本轮任务目标"),
            text.indexOf("当前任务清单"),
            text.indexOf("历史省略"),
        )
        assertTrue("顺序稳定：目标 → 清单 → 历史省略（$order）", order == order.sorted() && order.none { it < 0 })
    }

    @Test
    fun doneTodosAreNotInjectedByCallerConvention() {
        // 调用方只传未完成项（filter !isDone）；这里锁渲染端：空清单不输出空标题
        val text = RuntimeContextSnapshot.render(
            RuntimeContextFacts(currentTask = "x", todoLines = emptyList(), planLines = emptyList()),
        )!!
        assertFalse(text.contains("任务清单"))
        assertFalse(text.contains("计划未完成步骤"))
    }
}
