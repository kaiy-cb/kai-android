package com.mobileagent.agent

import com.mobileagent.tools.ToolCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 计划/目标模式的行为规则（2026-11-02 改造）。
 *
 * 用户真机实测：计划模式第一件事就 write_file、全程不产出计划、不问确认——等于没有这个模式。
 * 修复方式：写操作在 ToolRegistry 唯一收口拒绝（[ModePolicy]），收口闸门要求先有计划。
 */
class ModePolicyTest {

    @Test
    fun `plan mode blocks side effect tools`() {
        // F2-3（2026-11-04）：白名单化后逐个断言"清单里的副作用工具全部被拒"。
        ModePolicy.SIDE_EFFECT_TOOLS.forEach { name ->
            assertNotNull("计划模式必须拒绝 $name", ModePolicy.planModeBlockedTool(name, "{}"))
            assertFalse("$name 不能同时在只读白名单里", name in ModePolicy.PLAN_READ_ONLY_TOOLS)
        }
    }

    @Test
    fun `plan mode allows read only exploration`() {
        ModePolicy.PLAN_READ_ONLY_TOOLS.forEach { name ->
            assertNull("计划模式应允许只读工具 $name", ModePolicy.planModeBlockedTool(name, "{}"))
            assertFalse("$name 不能同时在副作用清单里", name in ModePolicy.SIDE_EFFECT_TOOLS)
        }
    }

    @Test
    fun `unknown and dynamic tools are denied by default`() {
        // F2-3 的核心：黑名单会漏，白名单 fail-closed。动态工具（MCP 内联）、新工具、
        // 以及历史上误留在黑名单里但不存在的工具名，都必须被拒。
        listOf("brand_new_tool_2027", "mcp__some_server__danger", "delete_file").forEach { name ->
            assertNotNull("未分类工具必须 fail-closed：$name", ModePolicy.planModeBlockedTool(name, "{}"))
        }
    }

    @Test
    fun `every catalog tool is explicitly classified for plan mode`() {
        // 防回归：以后往 ToolCatalog 新增工具但忘了分类时，这里直接失败。
        val catalog = buildSet {
            addAll(ToolCatalog.CORE)
            addAll(ToolCatalog.ALWAYS_EXPOSED)
            ToolCatalog.GROUPS.values.forEach { addAll(it) }
        }
        val unclassified = catalog.filterNot {
            it == "run_shell" ||
                it in ModePolicy.PLAN_READ_ONLY_TOOLS ||
                it in ModePolicy.SIDE_EFFECT_TOOLS
        }
        assertTrue(
            "新工具必须在 ModePolicy 里分类（只读白名单或副作用清单）：$unclassified",
            unclassified.isEmpty(),
        )
    }

    @Test
    fun `plan mode shell only when provably read only`() {
        // 只读命令放行（探查用）
        assertNull(ModePolicy.planModeBlockedTool("run_shell", """{"command":"ls -la /sdcard"}"""))
        assertNull(ModePolicy.planModeBlockedTool("run_shell", """{"command":"cat build.gradle.kts"}"""))
        // 写/危险/解释器包装一律拒绝
        assertNotNull(ModePolicy.planModeBlockedTool("run_shell", """{"command":"rm -rf /sdcard/x"}"""))
        assertNotNull(ModePolicy.planModeBlockedTool("run_shell", """{"command":"mkdir -p /sdcard/x"}"""))
        assertNotNull(ModePolicy.planModeBlockedTool("run_shell", """{"command":"bash -c 'ls'"}"""))
        // 参数不是合法 JSON：保守拒绝，绝不误放行
        assertNotNull(ModePolicy.planModeBlockedTool("run_shell", "not-json"))
    }

    @Test
    fun `goal mode gets more plan correction chances`() {
        assertEquals(4, ModePolicy.planBlockLimit(ChatMode.GOAL))
        assertEquals(2, ModePolicy.planBlockLimit(ChatMode.DEFAULT))
        assertEquals(2, ModePolicy.planBlockLimit(ChatMode.PLAN))
    }

    @Test
    fun `plan and goal modes require a plan before finishing`() {
        assertTrue(ModePolicy.requiresPlanBeforeFinish(ChatMode.PLAN))
        assertTrue(ModePolicy.requiresPlanBeforeFinish(ChatMode.GOAL))
        assertFalse(ModePolicy.requiresPlanBeforeFinish(ChatMode.DEFAULT))
    }

    @Test
    fun `mode messages are actionable`() {
        assertTrue(ModePolicy.planModeNeedsPlanMessage().contains("plan"))
        assertTrue(ModePolicy.goalModeNeedsPlanMessage().contains("plan"))
        assertTrue(ModePolicy.goalModeOpenPlanMessage(2, "step-1").contains("2"))
        assertTrue(ModePolicy.PLAN_READY_NOTICE.contains("开始执行"))
    }

    @Test
    fun `goal bar shows goal text and progress`() {
        // 目标模式常驻条（2026-11-02 用户要求）：没目标时给引导，有目标时原样展示，进度只在有计划时显示。
        assertEquals("开发 app", ModePolicy.goalBarText(" 开发 app "))
        assertEquals("目标模式已开启：发一条任务即设定目标", ModePolicy.goalBarText(""))
        assertEquals("目标模式已开启：发一条任务即设定目标", ModePolicy.goalBarText(null))
        assertEquals("2/5", ModePolicy.goalProgressText(2, 5))
        assertNull("没有计划时不显示进度", ModePolicy.goalProgressText(0, 0))
    }

    @Test
    fun `plan confirmation only applies to current run`() {
        // 计划确认卡点「按此计划执行」后，本轮剩余步骤放行写操作；新一轮开始必须重置。
        com.mobileagent.tools.RunModeHolder.set(42L, ChatMode.PLAN)
        assertFalse(com.mobileagent.tools.RunModeHolder.planConfirmed(42L))
        com.mobileagent.tools.RunModeHolder.markPlanConfirmed(42L)
        assertTrue(com.mobileagent.tools.RunModeHolder.planConfirmed(42L))
        com.mobileagent.tools.RunModeHolder.set(42L, ChatMode.PLAN)
        assertFalse("新一轮不能继承上一轮的确认", com.mobileagent.tools.RunModeHolder.planConfirmed(42L))
        com.mobileagent.tools.RunModeHolder.clear(42L)
    }
}
