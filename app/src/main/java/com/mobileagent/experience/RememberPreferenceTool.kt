package com.mobileagent.experience

import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/**
 * remember_preference：让 Agent 把**用出来的记忆**写下来。
 *
 * 为什么是一个工具而不是"收尾时自动总结"：
 * - 时机更准。纠正发生在对话中间（用户说"这也要问？"的那一刻），收尾时模型早忘了细节；
 * - 不用多花一次模型调用，也不依赖解析约定格式（解析会随模型措辞变化而失效）；
 * - 由模型自己判断"什么值得记"——这正是我们要的判断力，而不是再写一套"该记哪些"的规则。
 *
 * 记忆分两种，区别只在"用来避免什么":
 * - preference：用户的偏好/默认值 → 以后直接照做，不用再问
 * - correction：用户纠正过的一个判断 → 以后别再犯
 */
@Singleton
class RememberPreferenceTool @Inject constructor(
    private val store: ExperienceStore,
) : AgentTool {

    override val name = "remember_preference"

    override val description =
        "记下一条用出来的偏好或纠正（一句话、一个事实，别写整段要求），下次任务自动带上"

    override val parameters = schemaObject(
        properties = mapOf(
            "text" to prop(
                "string",
                description = "一句话结论（≤40 字，只记一个事实；系统会压缩到 80 字内）",
            ),
            "kind" to prop("string", listOf("preference", "correction")),
        ),
        required = listOf("text"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val clean = ExperienceFiles.normalize(args.str("text").orEmpty())
            ?: return ToolResult.error("缺少 text 参数：要记的那条结论")
        val isCorrection = args.str("kind")?.equals("correction", ignoreCase = true) == true
        val isNew = if (isCorrection) store.addCorrection(clean) else store.addPreference(clean)
        return if (isNew) {
            ToolResult.ok(if (isCorrection) "已记住（纠正）：$clean" else "已记住（偏好）：$clean")
        } else {
            ToolResult.ok("这条之前已经记过了，没有重复写入：$clean")
        }
    }
}
