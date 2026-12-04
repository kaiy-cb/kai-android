package com.mobileagent.agent

import com.mobileagent.data.db.SkillEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模式领域技能路由（2026-11-07 第二轮）：
 * 选逆向/开发后，即使任务说法很泛，也要至少加载本领域技能，否则"切换模式"等于没切。
 */
class SkillRouterModeTest {

    private fun skill(name: String, enabled: Boolean = true): SkillEntity = SkillEntity(
        id = name.hashCode().toLong(),
        name = name,
        description = name + " 技能",
        content = "# " + name + "\n正文",
        enabled = enabled,
        builtin = true,
        createdAt = 0L,
    )

    private val catalog = listOf(
        skill("android-reverse"),
        skill("game-hacking"),
        skill("anti-cheat-analysis"),
        skill("reverse-engineering"),
        skill("frida-workflow"),
        skill("apk-triage"),
        skill("anti-cheat-response"),
        skill("game-cheat-dev"),
        skill("frontend"),
        skill("android-native-dev"),
        skill("code-review"),
        skill("tutorial-research"),
        skill("disabled-skill", enabled = false),
    )

    @Test
    fun `daily keeps generic keyword routing`() {
        val matches = SkillRouter.routeForMode(AgentLevel.DAILY, "逆向分析这个 apk", catalog, limit = 2)
        assertTrue("日常仍走通用路由（关键词命中即可）", matches.any { it.skill.name == "android-reverse" })
        val generic = SkillRouter.route("逆向分析这个 apk", catalog, limit = 2)
        assertEquals(generic.map { it.skill.name }, matches.map { it.skill.name })
    }

    @Test
    fun `reverse mode loads domain skill for game cheat request`() {
        val matches = SkillRouter.routeForMode(AgentLevel.REVERSE, "帮我搞个游戏外挂，过反作弊", catalog, limit = 2)
        val names = matches.map { it.skill.name }
        assertTrue("命中游戏/反作弊领域：" + names, names.contains("game-hacking") || names.contains("anti-cheat-analysis"))
    }

    @Test
    fun `reverse mode falls back to domain skills when text is vague`() {
        val matches = SkillRouter.routeForMode(AgentLevel.REVERSE, "帮我看看这个", catalog, limit = 2)
        val names = matches.map { it.skill.name }
        assertTrue("逆向档必须有领域技能陪跑：" + names, names.contains("android-reverse"))
        assertTrue(names.contains("game-hacking"))
    }

    @Test
    fun `reverse mode boosts domain skills over generic matches`() {
        // "抓包分析接口协议" 同时会命中逆向规则与"调研/教程"等通用规则；领域技能必须优先。
        val matches = SkillRouter.routeForMode(AgentLevel.REVERSE, "抓包分析接口协议", catalog, limit = 2)
        assertTrue(
            "领域技能优先：" + matches.map { it.skill.name },
            matches.first().skill.name in setOf(
                "android-reverse", "reverse-engineering", "game-hacking", "anti-cheat-analysis",
                "frida-workflow", "apk-triage", "anti-cheat-response", "game-cheat-dev",
            ),
        )
    }

    @Test
    fun `reverse mode routes frida requests to the frida workflow skill`() {
        val matches = SkillRouter.routeForMode(AgentLevel.REVERSE, "用 frida hook 这个 app 的登录方法", catalog, limit = 2)
        assertTrue("frida 请求应优先 frida-workflow：" + matches.map { it.skill.name }, matches.any { it.skill.name == "frida-workflow" })
    }

    @Test
    fun `reverse mode routes apk triage requests to apk-triage`() {
        val matches = SkillRouter.routeForMode(AgentLevel.REVERSE, "帮我分析这个 apk 有没有加固，怎么脱壳", catalog, limit = 2)
        assertTrue("APK 分诊应优先 apk-triage：" + matches.map { it.skill.name }, matches.any { it.skill.name == "apk-triage" })
    }

    @Test
    fun `reverse mode routes anti-cheat requests to anti-cheat-response`() {
        val matches = SkillRouter.routeForMode(AgentLevel.REVERSE, "这个游戏有反作弊，怎么过检测", catalog, limit = 2)
        assertTrue("反作弊应优先 anti-cheat-response：" + matches.map { it.skill.name }, matches.any { it.skill.name == "anti-cheat-response" })
    }

    @Test
    fun `reverse mode with limit 1 injects only the most specific skill`() {
        val matches = SkillRouter.routeForMode(AgentLevel.REVERSE, "用 frida hook 登录方法", catalog, limit = 1)
        assertEquals(1, matches.size)
        assertEquals("frida-workflow", matches.first().skill.name)
    }
    @Test
    fun `develop mode loads development skill and falls back when vague`() {
        val web = SkillRouter.routeForMode(AgentLevel.DEVELOP, "帮我做一个网页", catalog, limit = 2)
        assertTrue(web.any { it.skill.name == "frontend" })
        val vague = SkillRouter.routeForMode(AgentLevel.DEVELOP, "帮我处理一下这个", catalog, limit = 1)
        assertEquals(listOf("android-native-dev"), vague.map { it.skill.name })
    }

    @Test
    fun `disabled and missing skills are never loaded`() {
        val matches = SkillRouter.routeForMode(AgentLevel.DEVELOP, "处理", catalog, limit = 3)
        assertTrue(matches.none { it.skill.name == "disabled-skill" })
        val empty = SkillRouter.routeForMode(AgentLevel.REVERSE, "处理", emptyList(), limit = 2)
        assertTrue(empty.isEmpty())
    }
}
