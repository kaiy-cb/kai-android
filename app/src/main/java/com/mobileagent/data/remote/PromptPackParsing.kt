package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `prompt_pack` 响应的**纯解析**（2026-10-28 v45 起多一个 `level_rules`）。
 *
 * 为什么单独抽出来：网络调用没法在 JVM 单测里跑，但"少解析一个字段/错误处理 level_rules"
 * 会直接让云端每档策略永远不生效（或更糟：把坏 JSON 当成规则注入）。
 * 本对象不碰网络与 Android，测试直接用契约 JSON 断言。
 */
internal object PromptPackParsing {

    /**
     * 解析提示词包。
     *
     * - `base_rules` / `extra_rules` 口径不变（完整性校验仍在 `SystemPrompt.isUsableCloudRules`，
     *   只针对 base_rules；level_rules 是小段策略，**不套**同一门槛）；
     * - `level_rules` 缺失/类型不对/解析失败 → 空 map（回退现有本地文案）。
     */
    fun parse(json: Json, text: String): KaiAccountClient.PromptPackPayload {
        val root = json.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalArgumentException("服务器返回格式异常")
        return KaiAccountClient.PromptPackPayload(
            version = ((root["version"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toInt(),
            extraRules = (root["extra_rules"] as? JsonPrimitive)?.content.orEmpty(),
            baseRules = (root["base_rules"] as? JsonPrimitive)?.content.orEmpty(),
            levelRules = PromptLevelRules.parseWire(root["level_rules"]),
        )
    }
}
