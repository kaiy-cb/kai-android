package com.mobileagent.agent

import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.llm.ChannelFailoverRunner
import com.mobileagent.llm.LlmDispatcher
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.Role
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 结构化计划的一步：标题 + 可核对的验收标准。 */
data class PlannedStep(
    val title: String,
    val acceptance: String? = null,
)

/**
 * 复杂任务的计划生成器（辅助请求，走多渠道故障转移）。
 *
 * 两档：
 * - [plan]：轻量 3 步文本计划（老接口，界面提示用）；
 * - [planDetailed]：一次 LLM 调用产出 3-8 步**结构化**计划（title + acceptance），
 *   给 `plan` 工具的「计划图」用；解析失败返回空列表，调用方自己决定要不要降级。
 */
@Singleton
class TaskPlanner @Inject constructor(
    private val client: LlmDispatcher,
    private val settings: SettingsRepository,
) {

    suspend fun plan(userText: String): List<String> = runCatching {
        val routes = settings.failoverRoutes()
        if (routes.isEmpty()) return emptyList()
        val raw = ChannelFailoverRunner.run(routes) { route ->
            client.complete(
                route.config,
                listOf(
                    LlmMessage(Role.SYSTEM, planSystemPrompt()),
                    LlmMessage(Role.USER, "用户任务：\n" + userText.take(2000)),
                ),
            ).getOrThrow()
        }
        parsePlan(raw)
    }.getOrDefault(emptyList())

    /**
     * 生成 3-8 步结构化计划（每步带验收标准）。
     *
     * 用一次非流式 LLM 调用（与 [plan] 同一套渠道故障转移）；模型输出不是合法 JSON、
     * 或有效步骤不足 2 步时返回空列表 —— 不抛异常、不阻断主任务。
     */
    suspend fun planDetailed(userText: String): List<PlannedStep> = runCatching {
        val routes = settings.failoverRoutes()
        if (routes.isEmpty()) return emptyList()
        val raw = ChannelFailoverRunner.run(routes) { route ->
            client.complete(
                route.config,
                listOf(
                    LlmMessage(Role.SYSTEM, detailedPlanSystemPrompt()),
                    LlmMessage(Role.USER, "用户任务：\n" + userText.take(2000)),
                ),
            ).getOrThrow()
        }
        parseDetailedPlan(raw)
    }.getOrDefault(emptyList())

    companion object {
        /**
         * 规划器 system 提示词：正文由云端内容包下发（`planner.simple` / `planner.detailed`），
         * 本地只留"必须遵守输出格式"的极短兜底（没有 JSON 围栏模型会解析失败，属协议兜底）。
         */
        private fun planSystemPrompt(): String = CloudText.text(
            "planner.simple",
            "你是任务规划器。给出 3 步可执行计划，每步一行，格式「1. ...」。",
        )

        private fun detailedPlanSystemPrompt(): String = CloudText.text(
            "planner.detailed",
            "你是任务规划器。拆 3-8 步，只输出 JSON：" +
                "{\"steps\":[{\"title\":\"\",\"acceptance\":\"\"}]}",
        )

        private val planJson = Json { ignoreUnknownKeys = true }

        /** 解析模型返回：只接受 2~5 条编号行，最多取 5 条。 */
        fun parsePlan(raw: String): List<String> {
            val steps = raw.lineSequence()
                .map { it.trim() }
                .mapNotNull { line ->
                    val m = Regex("^\\d{1,2}[.、)]\\s*(.+)$").find(line) ?: return@mapNotNull null
                    m.groupValues[1].trim().take(120).takeIf { it.isNotBlank() }
                }
                .take(5)
                .toList()
            return if (steps.size >= 2) steps else emptyList()
        }

        /**
         * 解析 [detailedPlanSystemPrompt] 要求的 JSON（纯函数，可单测）。
         *
         * 容错：模型可能把 JSON 包在 ```json 围栏或一句解释里 —— 从第一个 `{` 开始做
         * 括号配对提取（正确跳过字符串里的括号/转义），再按结构解析。
         * 有效步骤 < 2 或没有 steps 数组 → 空列表（视为规划失败）。
         */
        fun parseDetailedPlan(raw: String): List<PlannedStep> {
            val jsonText = extractFirstJsonObject(raw) ?: return emptyList()
            val root = runCatching {
                planJson.parseToJsonElement(jsonText) as? JsonObject
            }.getOrNull() ?: return emptyList()
            val stepsArray = root["steps"] as? JsonArray ?: return emptyList()
            val steps = stepsArray.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val title = (obj["title"] as? JsonPrimitive)?.content
                    ?.trim()
                    ?.replace(Regex("\\s+"), " ")
                    ?.take(120)
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val acceptance = (obj["acceptance"] as? JsonPrimitive)?.content
                    ?.trim()
                    ?.replace(Regex("\\s+"), " ")
                    ?.take(200)
                    ?.takeIf { it.isNotEmpty() }
                PlannedStep(title, acceptance)
            }
            return if (steps.size >= 2) steps.take(8) else emptyList()
        }

        /** 从任意文本里提取第一个括号配对的 JSON 对象（找不到返回 null）。 */
        private fun extractFirstJsonObject(raw: String): String? {
            val start = raw.indexOf('{')
            if (start < 0) return null
            var depth = 0
            var inString = false
            var escaped = false
            for (index in start until raw.length) {
                val ch = raw[index]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) return raw.substring(start, index + 1)
                        }
                    }
                }
            }
            return null
        }
    }
}
