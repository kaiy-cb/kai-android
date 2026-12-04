package com.mobileagent.ui.skills

import com.mobileagent.data.db.SkillEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 技能搜索 + 筛选（技能 60+ 以后，光靠滚找不到东西）。 */
class SkillFilteringTest {

    private fun skill(
        name: String,
        desc: String = "",
        enabled: Boolean = true,
        builtin: Boolean = false,
        id: Long = 0,
    ) = SkillEntity(
        id = id,
        name = name,
        description = desc,
        content = "正文",
        enabled = enabled,
        builtin = builtin,
        createdAt = 0,
    )

    private val all = listOf(
        skill("rescue-tokens", "遇到 token 浪费时救火", builtin = false, id = 1),
        skill("代码审查", "按严重度找缺陷", builtin = true, id = 2),
        skill("imgui-ui-design", "Android NDK ImGui 界面", enabled = false, builtin = true, id = 3),
    )

    @Test
    fun searchesNameAndDescriptionIgnoringCase() {
        assertEquals(listOf("rescue-tokens"), SkillFiltering.apply(all, "RESCUE", SkillFilter.ALL).map { it.name })
        assertEquals(listOf("代码审查"), SkillFiltering.apply(all, "缺陷", SkillFilter.ALL).map { it.name })
        assertEquals(all.size, SkillFiltering.apply(all, "  ", SkillFilter.ALL).size)
    }

    @Test
    fun acceptsSlashPrefixBecauseUsersTypeItThatWay() {
        assertEquals(listOf("rescue-tokens"), SkillFiltering.apply(all, "/rescue", SkillFilter.ALL).map { it.name })
    }

    @Test
    fun filtersByEnabledBuiltinAndCustom() {
        assertEquals(listOf("rescue-tokens", "代码审查"), SkillFiltering.apply(all, "", SkillFilter.ENABLED).map { it.name })
        assertEquals(listOf("代码审查", "imgui-ui-design"), SkillFiltering.apply(all, "", SkillFilter.BUILTIN).map { it.name })
        assertEquals(listOf("rescue-tokens"), SkillFiltering.apply(all, "", SkillFilter.CUSTOM).map { it.name })
    }

    @Test
    fun combinesQueryAndFilter() {
        assertTrue(SkillFiltering.apply(all, "imgui", SkillFilter.BUILTIN).isNotEmpty())
        assertFalse("关闭的技能不该出现在「已启用」里", SkillFiltering.apply(all, "imgui", SkillFilter.ENABLED).isNotEmpty())
    }
}
