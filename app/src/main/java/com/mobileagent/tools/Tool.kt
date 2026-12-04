package com.mobileagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

enum class ToolRisk { LOW, MEDIUM, HIGH }

data class ToolResult(val ok: Boolean, val output: String) {
    companion object {
        fun ok(text: String) = ToolResult(true, text)
        fun error(text: String) = ToolResult(false, text)
    }
}

/**
 * 工具接口：name/description/parameters 会作为 function calling 定义发给模型。
 *
 * 2026-11-07 DSH 工具流水线移植：接口新增两个**宿主专用**元数据（默认值保持老工具零改动）：
 * 它们只被执行器使用，**绝不进模型请求**（DSH `ToolDefinition` 同款纪律：schemas() 只白名单
 * name/description/parameters）。含义与 DSH 一致：
 * - [timeoutMs]：单次调用的协作式超时预算（null = 不限时）。声明它的工具必须能响应取消；
 * - [concurrencySafe]：能否与其他调用同批并发（null = 未知，交给批次级冲突检测 ToolParallel 决定；
 *   false = 明确独占；true = 明确可并发）。保守默认 null，避免老工具被误判可并发。
 */
interface AgentTool {
    val name: String
    val description: String
    val parameters: JsonObject
    val risk: ToolRisk get() = ToolRisk.LOW

    /** 单次执行超时（毫秒）；null = 不设超时（长命令类工具应保持 null）。 */
    val timeoutMs: Long? get() = null

    /** 并发安全声明：null = 由批次级冲突检测决定（过渡期默认），false = 独占，true = 可并发。 */
    val concurrencySafe: Boolean? get() = null

    suspend fun execute(args: JsonObject): ToolResult
}

// ---------- JSON Schema 构造辅助 ----------

fun schemaObject(
    properties: Map<String, JsonObject> = emptyMap(),
    required: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    put("type", "object")
    put(
        "properties",
        JsonObject(properties),
    )
    if (required.isNotEmpty()) {
        putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
    }
}

/**
 * 参数 schema 辅助（2026-10-28 迁移）：`description` 默认空，**为空时连字段都不写**。
 *
 * 参数说明已搬到云端内容包，由 `CloudPackStore.mergeParamDescriptions` 按参数名注入
 * （只补 properties[*].description，不动结构）。客户端 schema 只保留执行必需的结构，
 * 拉不到云端包时模型靠参数名也能用。
 */
fun prop(
    type: String,
    description: String = "",
    enumValues: List<String>? = null,
): JsonObject = buildJsonObject {
    put("type", type)
    if (description.isNotEmpty()) put("description", description)
    if (enumValues != null && enumValues.isNotEmpty()) {
        putJsonArray("enum") { enumValues.forEach { add(JsonPrimitive(it)) } }
    }
}

/** 仅结构、无说明的参数（说明由云端下发）：type + 可选 enum。 */
fun prop(type: String, enumValues: List<String>?): JsonObject = prop(type, "", enumValues)

// ---------- 参数读取辅助（容忍模型把数字写成字符串） ----------

fun JsonObject.str(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    return primitive.content.takeIf { it.isNotEmpty() }
}

fun JsonObject.int(key: String): Int? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    return primitive.content.trim().toIntOrNull()
}

fun JsonObject.bool(key: String): Boolean? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    return primitive.content.trim().lowercase().let {
        when (it) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> null
        }
    }
}

fun JsonObject.raw(key: String): JsonElement? = this[key]
