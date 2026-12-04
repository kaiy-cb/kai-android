package com.mobileagent.agent

import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.experience.ExperienceStore
import com.mobileagent.llm.ChannelFailoverRunner
import com.mobileagent.llm.LlmDispatcher
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.Role
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 蒸馏结果：整理后的偏好与纠正（不超过 store 上限）。 */
data class DistilledMemory(
    val preferences: List<String>,
    val corrections: List<String>,
)

/**
 * 记忆蒸馏（自动整理的"智能层"，2026-11-02）。
 *
 * 参考 ChatGPT 的 memory dreaming：到量之后用一次便宜的模型调用把零散记忆**合并同类、删过时、留最有用的**，
 * 然后把结果写回。规则层（[com.mobileagent.experience.ExperienceFiles.mergeRedundant]）先兜底；
 * 模型不可用/输出不合法时返回 null，调用方保持原文（绝不因为整理把记忆弄丢）。
 */
@Singleton
class MemoryDistiller @Inject constructor(
    private val client: LlmDispatcher,
    private val settings: SettingsRepository,
) {

    /** 一次蒸馏调用；失败/无路由/内容太少返回 null。 */
    suspend fun distill(preferences: List<String>, corrections: List<String>): DistilledMemory? = runCatching {
        if (preferences.isEmpty() && corrections.isEmpty()) return null
        val routes = settings.failoverRoutes()
        if (routes.isEmpty()) return null
        val payload = buildString {
            appendLine("偏好：")
            preferences.forEach { appendLine("- " + it) }
            appendLine()
            appendLine("纠正：")
            corrections.forEach { appendLine("- " + it) }
        }
        val raw = ChannelFailoverRunner.run(routes) { route ->
            client.complete(
                route.config,
                listOf(
                    LlmMessage(Role.SYSTEM, systemPrompt()),
                    LlmMessage(Role.USER, payload.take(4_000)),
                ),
            ).getOrThrow()
        }
        parse(raw)
    }.getOrNull()

    companion object {
        /** 蒸馏后每条最多保留多少（与 ExperienceStore 上限一致，留点余量给后续新增）。 */
        const val MAX_ITEMS = 20

        private fun systemPrompt(): String = CloudText.text("memory.consolidate", FALLBACK_PROMPT)

        /**
         * 云端提示词兜底：只约束输出协议（JSON）与整理原则；具体话术可由云端内容包覆盖。
         */
        const val FALLBACK_PROMPT =
            "你是记忆整理器。输入是用户的偏好与被纠正过的记录。请：1) 合并重复或同类的条目；" +
                "2) 删除明显过时、矛盾、或只对一次性任务有意义的条目；3) 每条保持一句话、信息完整；" +
                "4) 最多保留 12 条偏好、12 条纠正；5) 只输出 JSON：{\"preferences\":[...],\"corrections\":[...]}，" +
                "不要解释、不要代码围栏。"

        /** 解析模型输出（容忍代码围栏/前后废话）：只认第一个 JSON 对象；不合法返回 null。 */
        fun parse(raw: String?): DistilledMemory? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val body = text.substring(start, end + 1)
            val obj = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            fun list(key: String): List<String> = (obj[key] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                ?.filter { it.isNotEmpty() }
                ?.take(MAX_ITEMS)
                ?: emptyList()
            val prefs = list("preferences")
            val corrs = list("corrections")
            if (prefs.isEmpty() && corrs.isEmpty()) return null
            return DistilledMemory(prefs, corrs)
        }
    }
}
