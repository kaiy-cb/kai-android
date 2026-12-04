package com.mobileagent.tools

import com.mobileagent.agent.AgentLevel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * use_tools 的**免费边界**（2026-11-07 用户拍板：除云同步外全部免费）。
 *
 * 旧行为：逆向档但非会员 → 连"看/开子代理组"都拒绝（会员门禁）。
 * 新行为：**会员态不再参与任何判定**；只剩"档位/域"这一能力边界（专家/自动可开子代理）。
 * 本文件钉住：非会员的逆向档能看见并能开启；开发档仍然按档位拒绝，且不能出现付费话术。
 */
class UseToolsToolFreeAccessTest {

    private fun list(tool: UseToolsTool): ToolResult = runBlocking {
        tool.execute(buildJsonObject { put("group", JsonPrimitive("list")) })
    }

    private fun use(tool: UseToolsTool, group: String): ToolResult = runBlocking {
        tool.execute(buildJsonObject { put("group", JsonPrimitive(group)) })
    }

    @Test
    fun `expert without membership can see and enable subagent group`() = runBlocking {
        RunContextHolder.enter(4343L, null, null)
        AgentRunLevelHolder.set(4343L, AgentLevel.REVERSE)
        try {
            val tool = UseToolsTool(hasMembership = { false })
            val catalog = list(tool)
            assertTrue(catalog.ok)
            assertTrue("子代理已免费：非会员的逆向档目录里应出现 subagent 组", catalog.output.contains("`subagent`"))

            val enabled = use(tool, "subagent")
            assertTrue("非会员也应该能开子代理组", enabled.ok)
            assertTrue(ToolScopeState.groups(4343L).contains("subagent"))
        } finally {
            ToolScopeState.clear(4343L)
            AgentRunLevelHolder.clear(4343L)
            RunContextHolder.clear()
        }
    }

    @Test
    fun `membership flag no longer changes the catalog`() = runBlocking {
        RunContextHolder.enter(4346L, null, null)
        AgentRunLevelHolder.set(4346L, AgentLevel.REVERSE)
        try {
            val nonMember = list(UseToolsTool(hasMembership = { false })).output
            val member = list(UseToolsTool(hasMembership = { true })).output
            assertEquals("会员态不应再影响 use_tools 目录", member, nonMember)
        } finally {
            ToolScopeState.clear(4346L)
            AgentRunLevelHolder.clear(4346L)
            RunContextHolder.clear()
        }
    }

    @Test
    fun `standard level still reports expert lock without payment wording`() = runBlocking {
        RunContextHolder.enter(4345L, null, null)
        AgentRunLevelHolder.set(4345L, AgentLevel.DAILY)
        try {
            val denied = use(UseToolsTool(hasMembership = { true }), "subagent")
            assertFalse(denied.ok)
            assertTrue("档位不够时先讲档位", denied.output.contains("日常"))
            assertFalse("子代理已免费，不能出现付费话术", denied.output.contains("付费"))
            assertFalse("子代理已免费，不能出现会员话术", denied.output.contains("会员"))
        } finally {
            ToolScopeState.clear(4345L)
            AgentRunLevelHolder.clear(4345L)
            RunContextHolder.clear()
        }
    }
}
