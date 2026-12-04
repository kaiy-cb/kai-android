package com.mobileagent.data.remote

import com.mobileagent.data.settings.SettingsRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/** 一个额度窗口（OpenCode Go：5 小时滚动 / 每周 / 每月）。 */
data class UsageWindow(
    /** rolling / weekly / monthly */
    val key: String,
    val label: String,
    /** **已用**百分比 0..100（剩余 = 100 - percentUsed）。 */
    val percentUsed: Int,
    val status: String,
    /** 重置时间（接口原样字符串或格式化后的本地时间；可能为空）。 */
    val resetsAt: String,
) {
    val remainingPercent: Int get() = (100 - percentUsed).coerceIn(0, 100)
}

/** 某家供应商的订阅额度快照。 */
data class SubscriptionUsage(
    val providerId: String,
    val windows: List<UsageWindow>,
    val fetchedAt: Long,
)

/**
 * 订阅套餐「额度查询」（2026-11-04 P1）。
 *
 * 背景：用户反馈截图里 cc-switch 能显示 OpenCode Go 的 5 小时/周/月额度，rikkahub 没有；
 * 用户拍板 KAI 也要做。第一批只做**有官方用量接口、且用 API Key 就能查**的供应商：
 * OpenCode Go（`GET https://opencode.ai/zen/go/v1/usage`，Bearer 同一个 `oc_sk_` Key）。
 *
 * 设计边界：
 * - 查询**不消耗模型额度**（一次普通 HTTP GET）；
 * - 只读、失败不影响聊天（UI 显示错误可重试）；
 * - 官方接口是 2026-08 上线的新特性，响应结构可能变 → 解析容错，解析不到就显示"暂不可用"；
 * - 不把 KAI 的安装包签名/设备指纹等内部头泄露给第三方：这里用**独立** OkHttpClient
 *   （不复用全局带签名拦截器的 client）。
 */
@Singleton
class SubscriptionUsageClient @Inject constructor(
    private val settings: SettingsRepository,
) {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 查询某家供应商的订阅额度（目前只有 OpenCode Go 支持）。 */
    suspend fun query(providerId: String): Result<SubscriptionUsage> = withContext(Dispatchers.IO) {
        runCatching {
            require(supports(providerId)) { "这家供应商暂不支持在线查询额度" }
            val key = settings.getApiKey(providerId)?.takeIf { it.isNotBlank() }
                ?: error("先保存这家供应商的 API Key，再查询额度")
            fetchOpenCodeGo(providerId, key)
        }
    }

    private fun fetchOpenCodeGo(providerId: String, key: String): SubscriptionUsage {
        val urls = listOf(
            "https://opencode.ai/zen/go/v1/usage",
            "https://opencode.ai/inference/go/v1/usage",
        )
        var lastError: Throwable? = null
        for (url in urls) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $key")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                http.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        lastError = IllegalStateException("查询失败（HTTP ${response.code}）")
                        return@use
                    }
                    val windows = parseOpenCodeUsage(body)
                    if (windows.isEmpty()) {
                        lastError = IllegalStateException("接口没有返回可用额度（可能是新账号/接口变更）")
                        return@use
                    }
                    return SubscriptionUsage(providerId, windows, System.currentTimeMillis())
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("查询额度失败")
    }

    companion object {

        /** 支持在线查询额度的供应商（新增适配器时加在这里 + [parseOpenCodeUsage] 同级解析函数）。 */
        fun supports(providerId: String): Boolean = providerId == "opencode_go"

        private val WINDOW_LABELS = linkedMapOf(
            "rolling" to "5 小时（滚动）",
            "weekly" to "本周",
            "monthly" to "本月",
        )

        /**
         * 解析 OpenCode Go 用量响应（纯函数，可单测）。
         *
         * 期望结构（官方 2026-08 上线）：
         * `{"usage":{"rolling":{"status":"ok","percent":15,"resetsAt":...}, "weekly":{...}, "monthly":{...}}}`
         * percent = **已用**百分比。缺字段/坏 JSON 一律返回空列表（UI 显示不可用），绝不崩。
         */
        internal fun parseOpenCodeUsage(body: String): List<UsageWindow> = runCatching {
            val root = Json.parseToJsonElement(body).jsonObject
            val usage = root["usage"]?.jsonObject ?: return@runCatching emptyList()
            WINDOW_LABELS.mapNotNull { (key, label) ->
                val node = runCatching { usage[key]?.jsonObject }.getOrNull() ?: return@mapNotNull null
                val percent = node["percent"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                    ?.toInt() ?: return@mapNotNull null
                UsageWindow(
                    key = key,
                    label = label,
                    percentUsed = percent.coerceIn(0, 100),
                    status = node["status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    resetsAt = formatResetsAt(node["resetsAt"]),
                )
            }
        }.getOrDefault(emptyList())

        /** resetsAt 可能是 ISO 字符串或 epoch（秒/毫秒）；数字统一转成本地时间展示。 */
        internal fun formatResetsAt(element: JsonElement?): String {
            val primitive = element as? JsonPrimitive ?: return ""
            if (primitive.isString) return primitive.content.trim()
            val raw = primitive.contentOrNull ?: return ""
            val epoch = raw.toLongOrNull() ?: return raw
            val millis = if (epoch > 10_000_000_000L) epoch else epoch * 1000L
            return runCatching {
                SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(millis))
            }.getOrDefault(raw)
        }
    }
}
