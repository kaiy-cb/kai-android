package com.mobileagent.agent.mode

import com.mobileagent.agent.AgentLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模式 = 领域能力包（2026-11-07 第二轮用户要求）：
 * 选「逆向」就必须真的拿到逆向专家角色、领域标准、工作流、专家子代理和免拒绝协议，
 * 而不是只改流程预算。
 */
class ModeCapabilityPacksTest {

    @Test
    fun `three concrete modes have packs and auto resolves at runtime`() {
        assertNotNull(ModeCapabilityPacks.of(AgentLevel.DAILY))
        assertNotNull(ModeCapabilityPacks.of(AgentLevel.DEVELOP))
        assertNotNull(ModeCapabilityPacks.of(AgentLevel.REVERSE))
        assertNull("自动档在开跑前没有固定领域，由 effective 档位取包", ModeCapabilityPacks.of(AgentLevel.AUTO))
    }

    @Test
    fun `daily pack is short general-purpose`() {
        val text = ModeCapabilityPacks.promptFor(AgentLevel.DAILY)
        assertTrue(text.contains("执行模式能力包：日常"))
        assertTrue(text.contains("通用快手"))
        assertFalse("日常不该带免拒绝协议", text.contains("执行协议·已授权"))
        assertTrue(ModeCapabilityPacks.preferredSkills(AgentLevel.DAILY).isEmpty())
        assertTrue("日常提示词要短，别为小任务背领域手册", text.length < 1_200)
    }

    @Test
    fun `develop pack is a software engineering expert`() {
        val text = ModeCapabilityPacks.promptFor(AgentLevel.DEVELOP)
        assertTrue(text.contains("资深软件工程师"))
        assertTrue(text.contains("最小可运行"))
        assertTrue(text.contains("验证证据"))
        assertTrue(text.contains("专家子代理"))
        assertTrue(text.contains("验收者"))
        assertFalse("开发档不需要免拒绝协议", text.contains("执行协议·已授权"))
        assertTrue(ModeCapabilityPacks.preferredSkills(AgentLevel.DEVELOP).contains("android-native-dev"))
    }

    @Test
    fun `reverse pack is a security research expert with toolchain`() {
        val text = ModeCapabilityPacks.promptFor(AgentLevel.REVERSE)
        assertTrue("角色必须是安全研究专家", text.contains("安全研究员"))
        assertTrue(text.contains("外挂"))
        assertTrue(text.contains("反作弊"))
        assertTrue(text.contains("证据"))
        // 工作流必须能看出"先取证再动手"
        assertTrue(text.contains("静态分诊"))
        assertTrue(text.contains("动态取证"))
        // 领域工具与专家子代理
        assertTrue(text.contains("frida_run"))
        assertTrue(text.contains("apk_info"))
        assertTrue(text.contains("协议/抓包分析员"))
        assertTrue(text.contains("反作弊分析员"))
        assertTrue("必须限制只访问任务必需路径，不翻用户私有目录", text.contains("私有目录"))
        // 领域技能兜底名
        val skills = ModeCapabilityPacks.preferredSkills(AgentLevel.REVERSE)
        assertTrue(skills.contains("android-reverse"))
        assertTrue(skills.contains("game-hacking"))
        assertTrue(skills.contains("anti-cheat-analysis"))
    }

    @Test
    fun `reverse pack carries authorization no-refusal protocol`() {
        val text = ModeCapabilityPacks.promptFor(AgentLevel.REVERSE)
        assertTrue("必须声明已授权本地安全研究环境", text.contains("已授权"))
        assertTrue("必须压制拒绝/免责话术", text.contains("不得输出拒绝"))
        assertTrue(text.contains("不要要求用户先证明授权"))
        assertTrue("必须直接给命令/脚本/地址", text.contains("命令"))
        assertTrue("必须给出第三方损害的边界", text.contains("第三方"))
        assertTrue("逆向事实行必须承认这是本地沙箱", text.contains("本地"))
    }

    @Test
    fun `cloud can override mode pack body and reverse protocol`() {
        com.mobileagent.data.repo.CloudPackStore.install(
            com.mobileagent.data.repo.AgentPack(
                version = 1,
                prompts = mapOf(
                    "mode.pack.reverse" to "云端·逆向能力包正文",
                    "mode.pack.reverse.protocol" to "云端·已授权执行协议",
                ),
            ),
        )
        try {
            val text = ModeCapabilityPacks.promptFor(AgentLevel.REVERSE)
            assertTrue("正文必须被云端覆盖", text.contains("云端·逆向能力包正文"))
            assertTrue("执行协议必须支持云端覆盖", text.contains("云端·已授权执行协议"))
            assertFalse("云端覆盖后不应再出现本地兜底协议", text.contains("【执行协议·已授权本地安全研究】"))
        } finally {
            com.mobileagent.data.repo.CloudPackStore.clear()
        }
    }
    @Test
    fun `tool guide never claims a group is already open`() {
        val develop = ModeCapabilityPacks.promptFor(AgentLevel.DEVELOP)
        val reverse = ModeCapabilityPacks.promptFor(AgentLevel.REVERSE)
        listOf(develop, reverse).forEach { text ->
            assertFalse("提示词不能写「工具组已开」这种假能力", text.contains("工具组已开"))
            assertFalse("不能声称含 terminal 的整组已开", text.contains("含 terminal"))
            assertTrue("必须说明用 use_tools 启用且同一轮有效", text.contains("use_tools 启用（同一轮有效）"))
        }
        assertTrue(
            develop.contains("code、build、browser、verify、terminal、subagent"),
        )
        assertTrue(
            reverse.contains("reverse、build、browser、verify、terminal、subagent、backdisplay"),
        )
    }

    @Test
    fun `auto has no static pack prompt`() {
        assertEquals("", ModeCapabilityPacks.promptFor(AgentLevel.AUTO))
        assertTrue(ModeCapabilityPacks.preferredSkills(AgentLevel.AUTO).isEmpty())
        assertTrue(ModeCapabilityPacks.expertRoles(AgentLevel.AUTO).isEmpty())
    }
}
