package com.mobileagent.tools

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-07 用户拍板的免费边界：**只有云同步收费，其他全部免费**。
 *
 * 本文件是"政策接线守卫"：客户端所有非云同步的会员/权益门禁必须真的被拆掉（删代码后测试变红）。
 * 只锁源码事实，不重复测业务逻辑（业务行为另有单测：ToolAdmissionTest / UseToolsToolFreeAccessTest）。
 *
 * 允许保留的收费面**只有**云同步：CloudSync.isCloudSyncEntitled + 4 类数据同步开关/恢复/指示器。
 */
class FreeAccessWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relative"),
            File("app/src/main/java/com/mobileagent/$relative"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $relative（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun `expert and subagent entitlements are unconditionally free`() {
        val repo = source("data/repo/EntitlementRepository.kt")
        assertTrue(
            "canUseExpertModes 必须恒 true（除云同步外全免费）",
            Regex("fun canUseExpertModes\\(\\): Boolean =\\s*\\n\\s*(//[^\\n]*\\n\\s*)*true").containsMatchIn(repo),
        )
        assertTrue(
            "canUseSubagentTools 必须恒 true（子代理已免费）",
            Regex("fun canUseSubagentTools\\(\\): Boolean =\\s*\\n\\s*(//[^\\n]*\\n\\s*)*true").containsMatchIn(repo),
        )
    }

    @Test
    fun `tool feature mapping is empty so no tool is paywalled`() {
        val catalog = source("tools/ToolCatalog.kt")
        assertTrue("工具功能点映射必须为空", catalog.contains("val FEATURE_OF_TOOL: Map<String, String> = emptyMap()"))
        val admission = source("tools/pipeline/ToolAdmission.kt")
        assertFalse("执行准入不能再有子代理会员门禁", admission.contains("!ctx.subagentEntitled"))
        assertFalse("执行准入不能再引用会员门禁文案", admission.contains("MembershipGate."))
    }

    @Test
    fun `subagent tools run best effort without membership permit`() {
        val spawn = source("tools/SpawnAgentsTool.kt")
        assertTrue(
            "spawn_agents 的服务端许可必须是尽力而为（拿不到也本地跑）",
            spawn.contains("runGuard.authorize(\"subagent\", \"spawn_agents\").getOrNull()"),
        )
        assertFalse("不能再因许可失败直接拒绝用户", spawn.contains("return ToolResult.error(com.mobileagent.data.repo.RunGuard.friendly(it)"))
        val subagent = source("tools/SubagentTool.kt")
        assertTrue(
            "spawn_agent 的服务端许可必须是尽力而为",
            subagent.contains("runGuard.authorize(\"subagent\", \"spawn_agent\").getOrNull()"),
        )
    }

    @Test
    fun `agent level is not downgraded by membership anymore`() {
        val loop = source("agent/AgentLoop.kt")
        assertFalse("档位不应再按会员态降级", loop.contains("effectiveWithMembership("))
        assertFalse("不应再 emit 会员降级提示", loop.contains("MembershipGate.DOWNGRADE_NOTICE"))
        val prompt = source("agent/SystemPrompt.kt")
        assertTrue("能力目录不再乘会员态", prompt.contains("includeSubagent = subagentUsable,"))
        assertFalse(prompt.contains("includeSubagent = subagentUsable && membershipActive"))
    }

    @Test
    fun `pro content pack is free for all logged in users`() {
        val content = source("data/repo/ContentSync.kt")
        val proSection = content.substringAfter("suspend fun syncAgentPackPro")
            .substringBefore("// ----------")
        assertFalse(
            "pro 内容包不能再按会员跳过",
            proSection.contains("if (!member)") || proSection.contains("isMemberUsable()"),
        )
        assertTrue("仍然要能处理服务端 403（内容未开放时清缓存）", proSection.contains("Forbidden"))
    }

    @Test
    fun `cloud sync remains the only paid feature and keeps its gate`() {
        val cloud = source("data/repo/CloudSync.kt")
        assertTrue("云同步收费判定必须保留", cloud.contains("isCloudSyncEntitled"))
        assertTrue("云同步会员文案必须保留", cloud.contains("云同步是会员功能"))
        val ui = source("ui/settings/CloudSyncMembershipUi.kt")
        assertTrue("云同步锁 UI 必须保留", ui.contains("LOCK_TITLE") && ui.contains("shouldAllowToggle"))
    }
}
