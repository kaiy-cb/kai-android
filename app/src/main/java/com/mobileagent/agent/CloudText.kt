package com.mobileagent.agent

import com.mobileagent.data.repo.CloudPackStore

/**
 * 云端方法论话术读取：**云端优先 + 极短中性兜底**（2026-10-28 内容上云 B 路）。
 *
 * 为什么集中一处：方法论正文已经从客户端搬到云端内容包（`AgentPack.prompts`），
 * 客户端只留一句字级别的兜底。断网/首登未拉到时用兜底继续跑，绝不因为拿不到文案
 * 而阻断任务（用户要求：不打回任务，只是模型少一点指导）。
 *
 * 占位符用 `<name>` 而不是 `{name}`：云端正文里会出现 JSON 示例（花括号很多），
 * 用尖括号可以避免把 JSON 误当占位符替换。运行时统一替换成事实值（步数/工具名/次数…）。
 */
object CloudText {

    /**
     * 读一段给模型看的文字。
     *
     * @param key 云端内容包 `prompts` 段的 key（小写点分；见 `assets/_frag_prompts_b.json`）。
     * @param fallback 未加载/为空时的**极短中性兜底**（保证断网仍可执行，只是指导变少）。
     * @param vars `<占位符名>` → 运行时事实值；云端正文和兜底句共用同一套占位符。
     */
    fun text(key: String, fallback: String, vararg vars: Pair<String, Any?>): String {
        val template = CloudPackStore.prompt(key) ?: fallback
        if (vars.isEmpty()) return template
        var out = template
        for ((name, value) in vars) {
            out = out.replace("<$name>", value?.toString().orEmpty())
        }
        return out
    }
}
