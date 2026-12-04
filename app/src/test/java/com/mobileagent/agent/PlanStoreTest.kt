package com.mobileagent.agent

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 计划图（PlanStore）的纯逻辑 + 文件持久化测试。
 *
 * 全部用临时目录（`*In(dir, ...)` / `*From(dir, ...)` 入口），不需要 Android Context：
 * - create 生成稳定 step id 并落盘；
 * - done 必须带真实证据（没有证据的"完成"要被打回）；
 * - 未知 id / 未知 status 返回明确错误；
 * - render 带 [ ]/[>]/[x]/[!] 标记与验收/证据，且不超过 4000 字符；
 * - JSON 文件能原样 roundtrip，clear 能删掉文件。
 */
class PlanStoreTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("plan-store-test-").toFile()
    }

    @After
    fun tearDown() {
        runCatching { dir.deleteRecursively() }
    }

    private fun twoSteps(): List<PlanStore.StepDraft> = listOf(
        PlanStore.StepDraft("读取现有实现", "能说出关键文件与行号"),
        PlanStore.StepDraft("修改目标代码", "编译通过"),
    )

    @Test
    fun `create assigns stable ids and persists a plan`() {
        val before = System.currentTimeMillis()
        val plan = PlanStore.createIn(dir, 7L, "修复登录页崩溃", twoSteps())
        assertEquals(7L, plan.conversationId)
        assertEquals("修复登录页崩溃", plan.goal)
        assertEquals(listOf("step-1", "step-2"), plan.steps.map { it.id })
        assertEquals(listOf("pending", "pending"), plan.steps.map { it.status })
        assertTrue(plan.createdAt >= before)
        assertTrue(plan.updatedAt >= before)

        // 落盘：文件存在且能原样读回（JSON roundtrip）
        val file = File(dir, "conv-7.json")
        assertTrue(file.isFile)
        assertEquals(plan, PlanStore.loadFrom(dir, 7L))
    }

    @Test
    fun `load missing or corrupt file returns null`() {
        assertNull(PlanStore.loadFrom(dir, 42L))
        File(dir, "conv-42.json").writeText("{ this is not valid json")
        assertNull(PlanStore.loadFrom(dir, 42L))
        // 损坏的计划当"没有计划"处理，不崩、不阻断任务
        assertNull(PlanStore.loadFrom(dir, 43L))
    }

    @Test
    fun `update moves a step and saves evidence`() {
        PlanStore.createIn(dir, 1L, "目标", twoSteps())
        val running = PlanStore.updateStepIn(dir, 1L, "step-1", "in_progress")
        assertTrue(running.ok)
        assertEquals("in_progress", running.plan!!.steps[0].status)

        val done = PlanStore.updateStepIn(
            dir,
            1L,
            "step-1",
            "done",
            "  Main.kt:42 读到修复代码；构建输出 BUILD SUCCESSFUL  ",
        )
        assertTrue(done.ok)
        val step = done.plan!!.steps[0]
        assertEquals("done", step.status)
        assertEquals("Main.kt:42 读到修复代码；构建输出 BUILD SUCCESSFUL", step.evidence)
        // 落盘后读回也是同样的状态
        assertEquals("done", PlanStore.loadFrom(dir, 1L)!!.steps[0].status)
        // 第二步不受影响
        assertEquals("pending", PlanStore.loadFrom(dir, 1L)!!.steps[1].status)
    }

    @Test
    fun `done without evidence is rejected and leaves the plan untouched`() {
        PlanStore.createIn(dir, 1L, "目标", twoSteps())
        val noEvidence = PlanStore.updateStepIn(dir, 1L, "step-1", "done")
        assertFalse(noEvidence.ok)
        assertTrue(noEvidence.error!!.contains("evidence"))
        // 空白证据同样不算证据
        assertFalse(PlanStore.updateStepIn(dir, 1L, "step-1", "done", "   ").ok)
        // 计划文件没被写坏
        assertEquals("pending", PlanStore.loadFrom(dir, 1L)!!.steps[0].status)
    }

    @Test
    fun `unknown step id returns a clear error listing known ids`() {
        PlanStore.createIn(dir, 1L, "目标", twoSteps())
        val result = PlanStore.updateStepIn(dir, 1L, "step-9", "done", "证据")
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("step-9"))
        assertTrue(result.error!!.contains("step-1"))
        assertTrue(result.error!!.contains("step-2"))
    }

    @Test
    fun `unknown status is rejected`() {
        PlanStore.createIn(dir, 1L, "目标", twoSteps())
        val result = PlanStore.updateStepIn(dir, 1L, "step-1", "blocked", "证据")
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("pending"))
        assertTrue(result.error!!.contains("failed"))
        assertEquals("pending", PlanStore.loadFrom(dir, 1L)!!.steps[0].status)
    }

    @Test
    fun `update without a plan asks to create first`() {
        val result = PlanStore.updateStepIn(dir, 9L, "step-1", "in_progress")
        assertFalse(result.ok)
        assertTrue(result.error!!.contains("create"))
    }

    @Test
    fun `render shows marks acceptance evidence and progress`() {
        PlanStore.createIn(dir, 3L, "发布前检查", twoSteps())
        PlanStore.updateStepIn(dir, 3L, "step-1", "in_progress")
        PlanStore.updateStepIn(dir, 3L, "step-1", "done", "构建通过")
        PlanStore.updateStepIn(dir, 3L, "step-2", "failed", "测试失败：3 个用例红")
        val plan = PlanStore.loadFrom(dir, 3L)!!
        val text = PlanStore.render(plan)
        assertTrue(text.contains("计划：发布前检查"))
        assertTrue(text.contains("[x] step-1"))
        assertTrue(text.contains("[!] step-2"))
        assertTrue(text.contains("验收："))
        assertTrue(text.contains("证据：构建通过"))
        assertTrue(text.contains("证据：测试失败"))
        assertTrue(text.contains("1/2 完成"))
        assertTrue(text.contains("1 失败"))
    }

    @Test
    fun `render is capped at 4000 chars`() {
        val drafts = (1..PlanStore.MAX_STEPS).map {
            PlanStore.StepDraft("步骤".repeat(60), "验收标准".repeat(50))
        }
        PlanStore.createIn(dir, 5L, "超长计划", drafts)
        // 给每一步都塞满证据，确保原文远超 4000 字符
        (1..PlanStore.MAX_STEPS).forEach { i ->
            PlanStore.updateStepIn(dir, 5L, "step-$i", "done", "证据".repeat(100))
        }
        val text = PlanStore.render(PlanStore.loadFrom(dir, 5L)!!)
        assertTrue(text.length <= PlanStore.MAX_RENDER_CHARS)
        assertTrue(text.contains("已截断"))
    }

    @Test
    fun `clear deletes the plan file`() {
        PlanStore.createIn(dir, 2L, "目标", twoSteps())
        assertTrue(File(dir, "conv-2.json").isFile)
        PlanStore.clearIn(dir, 2L)
        assertNull(PlanStore.loadFrom(dir, 2L))
        assertFalse(File(dir, "conv-2.json").exists())
        // 清一个不存在的计划也不抛异常
        PlanStore.clearIn(dir, 2L)
    }

    @Test
    fun `create replaces the previous plan of the same conversation`() {
        PlanStore.createIn(dir, 4L, "旧目标", twoSteps())
        val replacement = PlanStore.createIn(
            dir,
            4L,
            "新目标",
            listOf(
                PlanStore.StepDraft("A"),
                PlanStore.StepDraft("B"),
                PlanStore.StepDraft("C"),
            ),
        )
        assertEquals(3, replacement.steps.size)
        val loaded = PlanStore.loadFrom(dir, 4L)!!
        assertEquals("新目标", loaded.goal)
        assertEquals(listOf("step-1", "step-2", "step-3"), loaded.steps.map { it.id })
        // 各会话互不影响
        assertNull(PlanStore.loadFrom(dir, 5L))
    }

    @Test
    fun `newPlan drops blank titles and caps step count`() {
        val drafts = listOf(
            PlanStore.StepDraft("  ", "空标题应被丢弃"),
            PlanStore.StepDraft("真步骤", "验收"),
        ) + (1..PlanStore.MAX_STEPS).map { PlanStore.StepDraft("多余的$it") }
        val plan = PlanStore.newPlan(1L, " 目标 ", drafts, now = 123L)
        assertEquals(PlanStore.MAX_STEPS, plan.steps.size)
        // 空标题被丢弃后重新从 1 编号；纯函数不落盘
        assertEquals("真步骤", plan.steps[0].title)
        assertEquals("step-1", plan.steps[0].id)
        assertEquals(123L, plan.createdAt)
        assertEquals(123L, plan.updatedAt)
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun `clip never exceeds the limit`() {
        val long = "x".repeat(10_000)
        val clipped = PlanStore.clip(long, PlanStore.MAX_RENDER_CHARS)
        assertTrue(clipped.length <= PlanStore.MAX_RENDER_CHARS)
        assertTrue(clipped.contains("已截断"))
        assertEquals("short", PlanStore.clip("short"))
    }

    @Test
    fun `editing goal keeps steps and progress`() {
        // 目标模式常驻条「编辑」的落盘契约（2026-11-02）：改 goal 不能动 steps/进度。
        val plan = PlanStore.createIn(dir, 9L, "旧目标", twoSteps())
        PlanStore.updateStepIn(dir, 9L, "step-1", "done", evidence = "读取完成")
        val loaded = PlanStore.loadFrom(dir, 9L)!!
        PlanStore.saveTo(
            dir,
            loaded.copy(goal = "新目标：修好登录页", updatedAt = System.currentTimeMillis()),
        )
        val reloaded = PlanStore.loadFrom(dir, 9L)!!
        assertEquals("新目标：修好登录页", reloaded.goal)
        assertEquals(loaded.steps.size, reloaded.steps.size)
        assertEquals(1, reloaded.doneCount)
    }
}
