package com.mobileagent.llm.anthropic

import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.StreamEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * 累积 Anthropic Messages API 的流式事件。
 *
 * 事件类型：message_start / content_block_start / content_block_delta / content_block_stop /
 * message_delta / message_stop。
 * 文本走 text_delta；工具调用走 content_block_start(type=tool_use) + input_json_delta 分片累积。
 */
class AnthropicStreamAccumulator(private val json: Json = Json) {

    /** A parsed event's user-visible incremental pieces. */
    data class Deltas(
        val text: String? = null,
        val thinking: String? = null,
    )

    private class Block(
        var type: String = "",
        var id: String = "",
        var name: String = "",
        val args: StringBuilder = StringBuilder(),
        val text: StringBuilder = StringBuilder(),
        val thinking: StringBuilder = StringBuilder(),
        var signature: String? = null,
        var redactedData: String? = null,
    )

    private val blocks = HashMap<Int, Block>()
    private val text = StringBuilder()
    private val thinking = StringBuilder()
    private var stopReason: String? = null
    private var sawMessageStop = false
    private var inputTokens: Int? = null
    private var outputTokens: Int? = null
    private var cacheReadTokens: Int? = null
    private var cacheWriteTokens: Int? = null

    /** 处理一个 SSE data 负载并返回新增文本/思考片段。 */
    fun onEventDeltas(data: String): Deltas {
        val root = (try {
            json.parseToJsonElement(data)
        } catch (t: Throwable) {
            null
        } as? JsonObject) ?: return Deltas()

        when ((root["type"] as? JsonPrimitive)?.content) {
            "message_start" -> {
                val usage = (root["message"] as? JsonObject)?.get("usage") as? JsonObject
                inputTokens = (usage?.get("input_tokens") as? JsonPrimitive)?.intOrNull ?: inputTokens
                cacheReadTokens = (usage?.get("cache_read_input_tokens") as? JsonPrimitive)?.intOrNull
                    ?: cacheReadTokens
                cacheWriteTokens = (usage?.get("cache_creation_input_tokens") as? JsonPrimitive)?.intOrNull
                    ?: cacheWriteTokens
            }

            "content_block_start" -> {
                val index = (root["index"] as? JsonPrimitive)?.intOrNull ?: 0
                val cb = root["content_block"] as? JsonObject ?: return Deltas()
                val block = Block()
                block.type = (cb["type"] as? JsonPrimitive)?.content.orEmpty()
                block.id = (cb["id"] as? JsonPrimitive)?.content.orEmpty()
                block.name = (cb["name"] as? JsonPrimitive)?.content.orEmpty()
                // thinking 块可能自带初始 signature；redacted_thinking 的 payload 在 data 里
                block.signature = (cb["signature"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                block.redactedData = (cb["data"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                // tool_use 的初始 input 可能是空对象；arguments 由 input_json_delta 累积
                blocks[index] = block
            }

            "content_block_delta" -> {
                val index = (root["index"] as? JsonPrimitive)?.intOrNull ?: 0
                val delta = root["delta"] as? JsonObject ?: return Deltas()
                val block = blocks.getOrPut(index) { Block() }
                when ((delta["type"] as? JsonPrimitive)?.content) {
                    "text_delta" -> {
                        val piece = (delta["text"] as? JsonPrimitive)?.content ?: return Deltas()
                        if (piece.isEmpty()) return Deltas()
                        block.text.append(piece)
                        text.append(piece)
                        return Deltas(text = piece)
                    }

                    // Claude 扩展思考：thinking_delta 增量到达
                    "thinking_delta" -> {
                        val piece = (delta["thinking"] as? JsonPrimitive)?.content
                        if (!piece.isNullOrEmpty()) {
                            block.thinking.append(piece)
                            thinking.append(piece)
                            return Deltas(thinking = piece)
                        }
                    }

                    // 思考块签名（用于下一轮原样回传；丢了会被官方 400）
                    "signature_delta" -> {
                        (delta["signature"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                            ?.let { block.signature = it }
                    }

                    "input_json_delta" -> {
                        val piece = (delta["partial_json"] as? JsonPrimitive)?.content
                        if (!piece.isNullOrEmpty()) block.args.append(piece)
                    }
                }
            }

            "message_delta" -> {
                val delta = root["delta"] as? JsonObject
                (delta?.get("stop_reason") as? JsonPrimitive)?.content?.let { stopReason = it }
                val usage = root["usage"] as? JsonObject
                outputTokens = (usage?.get("output_tokens") as? JsonPrimitive)?.intOrNull ?: outputTokens
            }

            // 官方流的正常终止事件（2026-10 审计 P1-2：没有它就算半截 EOF）
            "message_stop" -> sawMessageStop = true
        }
        return Deltas()
    }

    /** 是否收到了上游正常终止信号（message_stop，或至少 message_delta.stop_reason）。 */
    fun sawTerminalEvent(): Boolean = sawMessageStop || stopReason != null

    /** Backwards-compatible text-only accessor for callers/tests that do not need thinking. */
    fun onEvent(data: String): String? = onEventDeltas(data).text

    fun build(): StreamEvent.Completed {
        val toolCalls = blocks.entries.sortedBy { it.key }.mapNotNull { (_, block) ->
            if (block.type != "tool_use" || block.name.isEmpty()) {
                null
            } else {
                LlmToolCall(
                    id = block.id.ifBlank { "toolu_${block.name}" },
                    name = block.name,
                    arguments = block.args.toString().ifBlank { "{}" },
                )
            }
        }
        // 协议私有状态：思考块（含 signature）必须原样回传，否则开思考+工具的下一次请求会被 400。
        val providerState = buildJsonArray {
            blocks.entries.sortedBy { it.key }.forEach { (_, block) ->
                when (block.type) {
                    "thinking" -> add(
                        buildJsonObject {
                            put("type", "thinking")
                            put("thinking", block.thinking.toString())
                            block.signature?.let { put("signature", it) }
                        },
                    )

                    "redacted_thinking" -> block.redactedData?.let { data ->
                        add(
                            buildJsonObject {
                                put("type", "redacted_thinking")
                                put("data", data)
                            },
                        )
                    }
                }
            }
        }.takeIf { it.isNotEmpty() }?.toString()
        return StreamEvent.Completed(
            fullText = text.toString(),
            toolCalls = toolCalls,
            finishReason = stopReason,
            // Anthropic 的 input_tokens 不含缓存部分；对齐 OpenAI 口径（prompt=总输入），
            // 这样缓存率 = cache_read / prompt 才不会超过 100%
            promptTokens = listOfNotNull(inputTokens, cacheReadTokens, cacheWriteTokens)
                .sumOf { it }.takeIf { it > 0 },
            completionTokens = outputTokens,
            cachedTokens = cacheReadTokens,
            fullThinking = thinking.toString().takeIf { it.isNotEmpty() },
            providerState = providerState,
        )
    }
}
