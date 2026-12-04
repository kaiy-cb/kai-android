package com.mobileagent.tools

import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.llm.LlmToolDef
import kotlinx.serialization.json.JsonObject

/**
 * 统一构造「给模型看的工具定义」。
 *
 * 2026-10-28 迁移后：工具说明书与参数说明**只在云端内容包**里，
 * 客户端工具类只保留 ≤60 字的中性短句与参数结构（执行必需）。
 *
 * 所有需要把工具清单交给模型的地方都必须走这里——包括子代理
 * （`SpawnAgentsTool` / `SubagentTool` 直接拿 `readOnlyTools` 构造定义，
 * 绕开 ToolRegistry 的话子代理就只能看到短兜底，白白丢掉专业说明）。
 */
fun cloudToolDef(name: String, localDescription: String, localParameters: JsonObject): LlmToolDef =
    LlmToolDef(
        name = name,
        description = CloudPackStore.toolDescription(name) ?: localDescription,
        parametersJson = CloudPackStore.mergeParamDescriptions(name, localParameters),
    )
