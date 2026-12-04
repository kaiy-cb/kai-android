package com.mobileagent.data.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * `api_keys_blob` 的编解码（多 Key 第一步）。
 *
 * 旧格式（v1，已有安装包写的就是它）：`{"providerId":"<cipher>"}`
 * 新格式（v2）：`{"providerId":["<cipher1>","<cipher2>"]}`
 *
 * 读取同时兼容两种；写入统一写 v2。旧用户升级后主 Key 自动成为列表第 1 项，
 * 不需要重填。这里只做**纯字符串转换**（不碰 Keystore/DataStore），便于单测。
 */
object ApiKeyCodec {

    /** 解析 Key blob；格式坏掉时返回空表（等同"没有 Key"），不抛异常。 */
    fun decode(blob: String?): Map<String, List<String>> {
        if (blob.isNullOrBlank()) return emptyMap()
        val root = runCatching { Json.parseToJsonElement(blob) as? JsonObject }.getOrNull()
            ?: return emptyMap()
        val out = LinkedHashMap<String, List<String>>()
        for ((providerId, value) in root) {
            val list = when (value) {
                is JsonPrimitive -> value.contentOrNull?.takeIf { it.isNotBlank() }
                    ?.let { listOf(it) }.orEmpty()

                is JsonArray -> value.mapNotNull { item ->
                    (item as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                }

                else -> emptyList()
            }
            if (list.isNotEmpty()) out[providerId] = list
        }
        return out
    }

    /** 统一写成 v2（数组）格式。空列表的供应商不落库。 */
    fun encode(keysByProvider: Map<String, List<String>>): String {
        val root = buildJsonObject {
            keysByProvider.forEach { (providerId, keys) ->
                val clean = keys.filter { it.isNotBlank() }
                if (clean.isNotEmpty()) {
                    put(providerId, buildJsonArray {
                        clean.forEach { add(JsonPrimitive(it)) }
                    })
                }
            }
        }
        return root.toString()
    }

    /**
     * UI 只显示后 4 位（Key 不明文展示）。太短的 Key 干脆不露内容。
     */
    fun mask(key: String): String {
        val clean = key.trim()
        if (clean.isEmpty()) return ""
        val tail = clean.takeLast(4)
        return if (clean.length <= 8) "••••" else "••••" + tail
    }
}
