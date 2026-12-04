package com.mobileagent.agent

import com.mobileagent.data.db.SkillEntity

/**
 * 用户显式选中/`/技能` 调用的多个技能，怎么拼进系统提示（2026-11-20 用户拍板"删掉个数限制"）。
 *
 * 为什么不再限制个数：个数是拍脑袋的硬顶（原 3 个），用户想同时用几个就该能选几个。
 * 真正有限制的是**上下文预算**——所以这里改成按字符预算展开：
 *   - 预算内的技能给全文；
 *   - 预算外的技能只列名字与一句话说明，并注明可用 use_skill 单独读取。
 * 这样"选多少个"不设限，提示词也不会被一次撑爆。
 */
internal object InvokedSkillsPrompt {

    /** 一次直接注入的全文上限（字符）。约 4.8 万字符 ≈ 1.2 万 token，主流窗口都放得下。 */
    const val MAX_INJECT_CHARS = 48_000

    /** 预算外技能保留的说明长度（字符）。 */
    private const val UNLOADED_DESC_CHARS = 120

    /**
     * 渲染调用技能段。
     * 单技能时与历史输出保持完全一致（SystemPromptParityTest 黄金基线锁字节）。
     */
    fun render(skills: List<SkillEntity>, maxChars: Int = MAX_INJECT_CHARS): String {
        if (skills.isEmpty()) return ""
        if (skills.size == 1) {
            val only = skills[0]
            return "### 本次用户调用了技能：" + only.name + "（全文如下）\n" + only.content.trim()
        }
        val loaded = ArrayList<SkillEntity>()
        val skipped = ArrayList<SkillEntity>()
        var used = 0
        for (skill in skills) {
            val body = skill.content.trim()
            if (loaded.isEmpty()) {
                // 第一个至少要给全文（否则用户选了个大技能却什么都拿不到）
                loaded.add(skill)
                used += body.length
                continue
            }
            if (used + body.length <= maxChars) {
                loaded.add(skill)
                used += body.length
            } else {
                skipped.add(skill)
            }
        }
        return buildString {
            append("### 本次用户调用了技能：")
            append(skills.joinToString("、") { it.name })
            append("（全文如下，共 ").append(skills.size).append(" 个）\n")
            loaded.forEachIndexed { index, skill ->
                if (index > 0) append("\n——— 上一个技能结束，下一个技能 ———\n\n")
                append("【").append(skill.name).append("】\n")
                append(skill.content.trim()).append("\n")
            }
            if (skipped.isNotEmpty()) {
                append("\n——— 以下技能未展开全文（本次注入预算已满，需要时用 use_skill 单独读取）———\n")
                skipped.forEach { skill ->
                    append("- /").append(skill.name)
                    val desc = skill.description.trim().take(UNLOADED_DESC_CHARS)
                    if (desc.isNotEmpty()) append("：").append(desc)
                    append("\n")
                }
            }
        }.trimEnd()
    }
}
