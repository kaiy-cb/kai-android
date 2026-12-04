package com.mobileagent.tools

import com.mobileagent.data.repo.SkillRepository
import javax.inject.Inject
import kotlinx.serialization.json.JsonObject

/**
 * use_skill：让模型在任务与某个技能高度相关时，**主动加载**该技能的完整指令。
 *
 * 之前的缺口：系统提示里只有技能的名字+一句话说明，技能正文**只在用户显式 /技能名 调用时**
 * 才注入；模型自己判断"这个任务该用某个技能"时拿不到正文，只能照名字猜步骤。
 *
 * 2026-11-19：支持**一次加载多个技能**（用户反馈"想同时调用多个 skills"）——
 * name 参数可传逗号/顿号/分号分隔的多个名字（如 "frida-workflow, 抓包与协议还原"），
 * 跨领域任务（例：游戏逆向 = 逆向流程 + 抓包 + 反作弊）一次带齐，不再逼模型串行猜。
 * 2026-11-20 用户拍板：不再限制个数；单个技能正文可能上千字，模型应按需只读相关的，
 */
class SkillTool @Inject constructor(
    private val skills: SkillRepository,
) : AgentTool {

    override val name = "use_skill"
    override val description =
        "按名字加载技能的完整步骤。一次可传多个（逗号分隔，个数不限；技能正文会占用上下文，" +
            "只读这次任务真正相关的）。跨领域任务把相关技能一起加载。"

    override val parameters = schemaObject(
        properties = mapOf(
            "name" to prop(
                "string",
                "技能名；一次读多个用英文逗号分隔（如 \"frida-workflow,apk-triage\"）",
            ),
        ),
        required = listOf("name"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val raw = args.str("name")?.trim().orEmpty()
        if (raw.isEmpty()) return ToolResult.error("name 不能为空")
        val names = parseSkillNames(raw)
        if (names.isEmpty()) return ToolResult.error("name 不能为空")
        // 用「先扫磁盘」的版本：任务中途刚下载进 skills/ 的技能，这一步就能读到
        val enabled = skills.listEnabledFresh()
        if (enabled.isEmpty()) return ToolResult.error("当前没有启用的技能")

        val hits = mutableListOf<Pair<String, String>>() // name to content
        val missed = mutableListOf<String>()
        for (want in names) {
            val hit = enabled.firstOrNull { it.name.equals(want, ignoreCase = true) }
                ?: enabled.firstOrNull { it.name.contains(want, ignoreCase = true) }
            if (hit != null) hits.add(hit.name to hit.content) else missed.add(want)
        }
        if (hits.isEmpty()) {
            return ToolResult.error(
                "没有找到技能「" + names.joinToString("、") + "」。可用技能：" +
                    enabled.joinToString("、") { it.name },
            )
        }
        val body = buildString {
            hits.forEachIndexed { i, (hitName, content) ->
                if (i > 0) appendLine("\n——— 以上一个技能结束，下一个技能 ———\n")
                appendLine("技能「" + hitName + "」的完整步骤，请照此执行：")
                appendLine()
                append(content)
            }
        }
        val tail = if (missed.isEmpty()) "" else
            "\n\n（未找到：${missed.joinToString("、")}；可用技能：" +
                enabled.joinToString("、") { it.name } + "）"
        return ToolResult.ok(body + tail)
    }

    companion object {
        /**
         * 解析 name 参数为技能名列表：支持中英文逗号/顿号/分号分隔；单个名字原样返回；
         * 去重去空；每个名字再去掉可选的 "/" 前缀（用户手输习惯）。
         */
        fun parseSkillNames(raw: String): List<String> =
            raw.split(',', '，', '、', ';', '；')
                .map { it.trim().removePrefix("/").trim() }
                .filter { it.isNotEmpty() }
                .distinct()

    }
}
