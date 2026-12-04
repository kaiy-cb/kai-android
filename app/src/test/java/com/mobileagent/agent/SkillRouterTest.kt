package com.mobileagent.agent

import com.mobileagent.data.db.SkillEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillRouterTest {

    private fun skill(name: String, content: String = "步骤：1. 先分诊 2. 再动手", enabled: Boolean = true) =
        SkillEntity(
            id = 0,
            name = name,
            description = "desc of " + name,
            content = content,
            enabled = enabled,
            builtin = true,
            createdAt = 0,
        )

    @Test
    fun `routes android reverse for apk task`() {
        val matches = SkillRouter.route("帮我把这个 APK 脱壳并 hook，用的是 frida", listOf(skill("android-reverse"), skill("game-hacking")))
        assertEquals(listOf("android-reverse"), matches.map { it.skill.name })
    }

    @Test
    fun `routes game skill before reverse for cheating task`() {
        val matches = SkillRouter.route("做一个疯狂之墙的外挂，需要内存修改", listOf(skill("android-reverse"), skill("game-hacking")))
        assertEquals("game-hacking", matches.first().skill.name)
    }

    @Test
    fun `short greeting routes nothing`() {
        assertTrue(SkillRouter.route("你好", listOf(skill("android-reverse"))).isEmpty())
    }

    @Test
    fun `user can opt out of skills`() {
        assertTrue(SkillRouter.route("这个 APK 逆向不要用技能", listOf(skill("android-reverse"))).isEmpty())
    }

    @Test
    fun `matches custom skill by name`() {
        val matches = SkillRouter.route("用 my-skill 帮我跑一下流程", listOf(skill("my-skill")))
        assertEquals(listOf("my-skill"), matches.map { it.skill.name })
    }

    @Test
    fun `respects max two matches`() {
        val matches = SkillRouter.route("Unity 游戏外挂，要做内存修改、il2cpp 逆向", listOf(
            skill("game-hacking"),
            skill("game-engine-resources"),
            skill("android-reverse"),
            skill("anti-cheat-analysis"),
        ))
        assertTrue(matches.size <= 2)
    }

    @Test
    fun `skips disabled and empty skills`() {
        val matches = SkillRouter.route("APK 脱壳", listOf(
            skill("android-reverse", enabled = false),
            skill("mobile-security", content = "   "),
        ))
        assertTrue(matches.isEmpty())
    }

    @Test
    fun `render section contains skill body and reason`() {
        val matches = SkillRouter.route("APK 脱壳", listOf(skill("android-reverse", content = "先看 dex 再看 so")))
        val text = SkillRouter.renderSection(matches)
        assertTrue(text.contains("android-reverse"))
        assertTrue(text.contains("先看 dex 再看 so"))
        assertTrue(text.contains("技能路由器"))
    }

    @Test
    fun `prefers game reverse workflow before cheat dev`() {
        val matches = SkillRouter.route(
            "做一个游戏辅助，自瞄加透视",
            listOf(skill("game-cheat-dev"), skill("game-reverse-workflow"), skill("game-hacking")),
        )
        assertEquals("game-reverse-workflow", matches.first().skill.name)
    }

    @Test
    fun `expanded reverse keywords cover so files and anti debugging`() {
        val matches = SkillRouter.route(
            "这个 so 文件要逆向，先看看反调试",
            listOf(skill("apk-triage"), skill("frida-workflow"), skill("android-reverse")),
        )
        assertTrue(matches.map { it.skill.name }.contains("android-reverse"))
        assertTrue(matches.map { it.skill.name }.contains("frida-workflow"))
    }

    @Test
    fun `caps full skill injection at three`() {
        val matches = SkillRouter.route(
            "游戏辅助 外挂 修改器 自瞄 透视 内存修改 挂机 游戏脚本",
            listOf(
                skill("game-reverse-workflow"), skill("game-cheat-dev"), skill("game-hacking"),
                skill("android-memory"), skill("game-engine-resources"),
            ),
            limit = 10,
        )
        assertEquals(SkillRouter.MAX_MATCHES, matches.size)
    }

    @Test
    fun `render truncates each skill body to the per-skill cap`() {
        val matches = SkillRouter.route(
            "APK 脱壳",
            listOf(skill("android-reverse", content = "长".repeat(SkillRouter.MAX_CHARS_PER_SKILL + 1000))),
        )
        val text = SkillRouter.renderSection(matches)
        assertTrue(text.contains("…（技能正文较长，已截断"))
        assertTrue(text.length < SkillRouter.MAX_CHARS_PER_SKILL + 1000)
    }
}
