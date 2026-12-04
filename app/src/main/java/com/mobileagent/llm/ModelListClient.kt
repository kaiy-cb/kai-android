package com.mobileagent.llm

import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 从供应商的 GET /models 拉取模型列表，用于「同步官方最新模型」。
 * 兼容不同供应商的字段差异（id/name/created/context_window/max_output_tokens）。
 */
@Singleton
class ModelListClient @Inject constructor(
    private val json: Json,
    private val http: OkHttpClient,
) {

    suspend fun fetch(baseUrl: String, apiKey: String): Result<List<ModelInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val raw = baseUrl.trim().trimEnd('/')
            if (raw.isEmpty()) throw IOException("Base URL 未配置")
            // 2026-10-28 放松风控：不再拦私网/回环/明文 http；只保证拼出来是完整 http(s) 地址
            val base = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
            val url = if (base.endsWith("/models")) base else "$base/models"

            val requestBuilder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
            if (apiKey.isNotBlank()) {
                requestBuilder.header("Authorization", "Bearer $apiKey")
            }
            http.newCall(requestBuilder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}：${body.take(200).ifBlank { "无响应体" }}")
                }
                val list = parseModels(json, body)
                if (list.isEmpty()) throw IOException("接口返回了空的模型列表")
                list
            }
        }
    }

    companion object {
        /** 纯解析函数（可单测）：兼容 data[].id / name / created / context_window / max_output_tokens。 */
        fun parseModels(json: Json, body: String): List<ModelInfo> {
            val root = try {
                json.parseToJsonElement(body) as? JsonObject
            } catch (t: Throwable) {
                null
            } ?: return emptyList()

            val data = when (val d = root["data"]) {
                is JsonArray -> d
                else -> root["models"] as? JsonArray ?: return emptyList()
            }
            val out = ArrayList<ModelInfo>(data.size)
            for (element in data) {
                when (element) {
                    is JsonObject -> {
                        val id = (element["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                            ?: (element["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                            ?: continue
                        // 官方声明的推理强度档位（DeepSeek: effort.supported_levels / default_level）
                        val effortObj = element["effort"] as? JsonObject
                        val supportedEfforts = (effortObj?.get("supported_levels") as? JsonArray)
                            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { s -> s.isNotBlank() } }
                            .orEmpty()
                        val defaultEffort = (effortObj?.get("default_level") as? JsonPrimitive)?.content
                        // 官方声明的输入模态：DeepSeek 等新接口会返回 ["text","image"]。
                        // 以前跳过了这个字段 —— 于是"这个模型能不能看图"只能靠猜。
                        val inputModalities = (element["input_modalities"] as? JsonArray)
                            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { s -> s.isNotBlank() } }
                            .orEmpty()
                        out.add(
                            ModelInfo(
                                id = id,
                                displayName = (element["name"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != id },
                                created = (element["created"] as? JsonPrimitive)?.content?.toLongOrNull()
                                    ?: (element["created_at"] as? JsonPrimitive)?.content?.toLongOrNull(),
                                contextWindow = (element["context_window"] as? JsonPrimitive)?.intOrNull
                                    ?: (element["context_length"] as? JsonPrimitive)?.intOrNull
                                    ?: (element["max_context_length"] as? JsonPrimitive)?.intOrNull,
                                maxOutputTokens = (element["max_output_tokens"] as? JsonPrimitive)?.intOrNull
                                    ?: (element["max_tokens"] as? JsonPrimitive)?.intOrNull,
                                nonChat = !ModelHeuristics.isChatModel(id),
                                supportedEfforts = supportedEfforts,
                                defaultEffort = defaultEffort,
                                inputModalities = inputModalities,
                            ),
                        )
                    }

                    is JsonPrimitive -> {
                        val id = element.content
                        if (id.isNotBlank()) {
                            out.add(ModelInfo(id = id, nonChat = !ModelHeuristics.isChatModel(id)))
                        }
                    }

                    else -> Unit
                }
            }
            return out.distinctBy { it.id }
        }
    }
}
