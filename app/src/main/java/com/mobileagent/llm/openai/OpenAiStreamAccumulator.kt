package com.mobileagent.llm.openai

import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.StreamEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * 累积 OpenAI 兼容接口的流式分片（chat.completion.chunk）。
 *
 * 处理要点：
 * - 文本以 delta.content 增量到达；
 * - 工具调用以 delta.tool_calls[] 分片到达，同一 index 的 name/arguments 需要拼接；
 * - 容错：非法 JSON、空 choice、仅 role 的分片一律忽略。
 */
class OpenAiStreamAccumulator(private val json: Json = Json) {

    private class ToolAccum(
        var id: String = "",
        val name: StringBuilder = StringBuilder(),
        val args: StringBuilder = StringBuilder(),
    )

    private val text = StringBuilder()
    private val thinking = StringBuilder()
    private val tools = sortedMapOf<Int, ToolAccum>()
    private var finishReason: String? = null
    private var promptTokens: Int? = null
    private var completionTokens: Int? = null
    private var cachedTokens: Int? = null

    /**
     * 处理一个 SSE data 负载。
     * @return 本次新增的文本增量（没有则返回 null）
     */
    fun onChunk(data: String): String? = onChunkFull(data).first

    /**
     * 同 [onChunk]，但同时返回思考增量（DeepSeek 的 reasoning_content、
     * 部分兼容端点的 reasoning 字段）。first=文本增量，second=思考增量。
     */
    fun onChunkFull(data: String): Pair<String?, String?> {
        val root = (try {
            json.parseToJsonElement(data)
        } catch (t: Throwable) {
            null
        } as? JsonObject) ?: return null to null

        (root["usage"] as? JsonObject)?.let { usage ->
            promptTokens = usage["prompt_tokens"].asIntOrNull() ?: promptTokens
            completionTokens = usage["completion_tokens"].asIntOrNull() ?: completionTokens
            // 缓存命中：OpenAI 标准 prompt_tokens_details.cached_tokens；
            // DeepSeek 自有字段 prompt_cache_hit_tokens（口径相同），两者取先出现者
            cachedTokens = usage["prompt_cache_hit_tokens"].asIntOrNull()
                ?: ((usage["prompt_tokens_details"] as? JsonObject)?.get("cached_tokens"))?.asIntOrNull()
                ?: cachedTokens
        }

        val choices = root["choices"] as? JsonArray ?: return null to null
        val choice = choices.firstOrNull() as? JsonObject ?: return null to null

        val fr = choice["finish_reason"]
        if (fr != null && fr !is JsonNull) {
            finishReason = (fr as? JsonPrimitive)?.content
        }

        val delta = choice["delta"] as? JsonObject ?: return null to null

        // 思考增量：DeepSeek V3.1+/R1 用 reasoning_content，部分端点用 reasoning
        var thinkingDelta: String? = null
        for (key in listOf("reasoning_content", "reasoning")) {
            val el = delta[key]
            if (el is JsonPrimitive && el.isString && el.content.isNotEmpty()) {
                thinking.append(el.content)
                thinkingDelta = el.content
                break
            }
        }

        var deltaText: String? = null
        val contentEl = delta["content"]
        if (contentEl is JsonPrimitive && contentEl.isString) {
            val c = contentEl.content
            if (c.isNotEmpty()) {
                text.append(c)
                deltaText = c
            }
        }

        val toolCallsEl = delta["tool_calls"]
        if (toolCallsEl is JsonArray) {
            for (el in toolCallsEl) {
                val tc = el as? JsonObject ?: continue
                val incomingId = (tc["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val index = indexFor(tc, incomingId)
                val accum = tools.getOrPut(index) { ToolAccum() }
                if (!incomingId.isNullOrBlank()) accum.id = incomingId
                val fn = tc["function"] as? JsonObject ?: continue
                val nameEl = fn["name"]
                if (nameEl is JsonPrimitive && nameEl.isString) accum.name.append(nameEl.content)
                val argsEl = fn["arguments"] as? JsonPrimitive
                if (argsEl != null && argsEl.isString) accum.args.append(argsEl.content)
            }
        }
        return deltaText to thinkingDelta
    }

    /**
     * 决定一个 tool_call 分片归并到哪个槽。
     *
     * 官方一定带 `index`；但 Ollama / 部分自建中转不带（审计 P2-3：以前一律归 0，
     * 多个并行调用会被拼成一段非法 JSON）。兜底规则：
     * - 带 index → 直接用；
     * - 不带 index：有 id 且能匹配已有槽 → 复用；新 id → 开新槽；
     *   没有 id → 归到当前最后一个槽（视为同一调用的后续参数分片）。
     */
    private fun indexFor(tc: JsonObject, incomingId: String?): Int {
        tc["index"].asIntOrNull()?.let { return it }
        if (!incomingId.isNullOrBlank()) {
            tools.entries.firstOrNull { it.value.id == incomingId }?.let { return it.key }
        }
        val lastKey = tools.keys.lastOrNull()
        if (lastKey == null) return 0
        if (incomingId.isNullOrBlank()) return lastKey
        val last = tools[lastKey]
        // 上一个槽还没拿到 id（或 id 相同）→ 继续追加；否则视为新的并行调用
        return if (last == null || last.id.isBlank() || last.id == incomingId) lastKey else lastKey + 1
    }

    /**
     * 是否收到了"上游正常终止"的信号（finish_reason 帧）。
     *
     * 协议健壮性（2026-10 审计 P1-2）：SSE 被代理/网络切断时 `readUtf8Line()` 只是返回 null，
     * 客户端必须能分辨"正常结束"与"半截 EOF"——后者要抛可重试错误，不能当成功 Completed。
     * OpenAI 的强终止标记是 `[DONE]`（客户端判断）；兼容端点若只发 finish_reason 不发 [DONE]，
     * 这里作为兜底终止信号。
     */
    fun sawTerminalEvent(): Boolean = finishReason != null

    /** 流结束后构建最终结果。 */
    fun build(): StreamEvent.Completed = StreamEvent.Completed(
        fullText = text.toString(),
        toolCalls = tools.entries.mapNotNull { (index, accum) ->
            val name = accum.name.toString().trim()
            if (name.isEmpty()) {
                null
            } else {
                LlmToolCall(
                    id = accum.id.ifBlank { "call_$index" },
                    name = name,
                    arguments = accum.args.toString().ifBlank { "{}" },
                )
            }
        },
        finishReason = finishReason,
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        cachedTokens = cachedTokens,
        fullThinking = thinking.toString().takeIf { it.isNotEmpty() },
    )
}

private fun JsonElement?.asIntOrNull(): Int? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    return primitive.intOrNull ?: primitive.content.toIntOrNull()
}
