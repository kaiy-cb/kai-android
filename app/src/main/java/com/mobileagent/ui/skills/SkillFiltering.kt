package com.mobileagent.ui.skills

import com.mobileagent.data.db.SkillEntity

/** 技能列表的筛选维度。 */
enum class SkillFilter(val label: String) {
    ALL("全部"),
    ENABLED("已启用"),
    BUILTIN("内置"),
    CUSTOM("自己装的"),
}

/**
 * 技能列表的搜索 + 筛选（纯逻辑，便于单测）。
 *
 * 背景：技能已经 61 个，滚到底要划上百次；找某个技能只能靠肉眼扫。
 */
object SkillFiltering {

    fun apply(skills: List<SkillEntity>, query: String, filter: SkillFilter): List<SkillEntity> =
        skills.filter { matches(it, query, filter) }

    fun matches(skill: SkillEntity, query: String, filter: SkillFilter): Boolean =
        matchesFilter(skill, filter) && matchesQuery(skill, query)

    fun matchesFilter(skill: SkillEntity, filter: SkillFilter): Boolean = when (filter) {
        SkillFilter.ALL -> true
        SkillFilter.ENABLED -> skill.enabled
        SkillFilter.BUILTIN -> skill.builtin
        // 「自己装的」= 从链接/文件夹装进来的（内置技能包之外的）
        SkillFilter.CUSTOM -> !skill.builtin
    }

    /** 名字或说明里包含关键词（忽略大小写；带 / 前缀也认，用户习惯打 /rescue）。 */
    fun matchesQuery(skill: SkillEntity, query: String): Boolean {
        val q = query.trim().removePrefix("/").trim().lowercase()
        if (q.isEmpty()) return true
        return skill.name.lowercase().contains(q) || skill.description.lowercase().contains(q)
    }
}
