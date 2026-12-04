
package com.mobileagent.data.repo

import android.content.Context
import com.mobileagent.data.remote.KaiAccountClient
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 一条交流入口：QQ 群 / 频道 / 客服微信等（服务端可远程改）。 */
data class CommunityItem(
    val id: String,
    val label: String,
    val value: String,
    /** 点「复制」写入剪贴板的内容（默认同 value）。 */
    val copy: String,
    /** 点「跳转」尝试打开的 scheme/URL；空 = 只支持复制。 */
    val jump: String,
    /** 指定目标包名（可选）：有多个 App 抢同一个 scheme 时直接进这个，避免系统选择器。 */
    val pkg: String = "",
    /** 跳转失败时的兜底 URL（可选，通常用 https 网页版）。 */
    val fallback: String = "",
)

/** 欢迎页底部的交流入口配置；服务端不可用时用内置默认，保证入口永远在。 */
data class CommunityConfig(
    val enabled: Boolean,
    val title: String,
    val footer: String,
    val notice: String,
    val items: List<CommunityItem>,
) {
    companion object {
        /**
         * 开源版默认关闭交流入口：仓库不带任何官方群/频道。
         * 自建后端可以在 config 里下发自己的入口（enabled + items），下发生效后才会显示。
         */
        val DEFAULTS = CommunityConfig(
            enabled = false,
            title = "交流与反馈",
            footer = "",
            notice = "",
            items = emptyList(),
        )
    }
}

/**
 * 「交流与反馈」配置：服务端 config_packs(community) → 公开接口 /api/kai/config/community。
 * 拉取失败/字段缺失时保留上次缓存或内置默认，欢迎页入口不会因为断网消失。
 */
@Singleton
class CommunityRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: KaiAccountClient,
) {
    private val prefs = context.getSharedPreferences("community", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun refresh(): CommunityConfig = withContext(Dispatchers.IO) {
        // 开源版没有后端：直接用内置默认（交流入口关闭），不发请求。
        if (!com.mobileagent.data.remote.KaiServerConfig.isConfigured) {
            return@withContext CommunityConfig.DEFAULTS
        }
        val payload = runCatching { client.fetchCommunityPayload() }.getOrNull()
        if (payload == null) return@withContext cached()
        val parsed = parse(payload)
        if (parsed == null) return@withContext cached()
        prefs.edit().putString(KEY_CONFIG, payload.toString()).apply()
        parsed
    }

    fun cached(): CommunityConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return CommunityConfig.DEFAULTS
        return runCatching {
            val root = json.parseToJsonElement(raw) as? JsonObject ?: return@runCatching CommunityConfig.DEFAULTS
            parse(root) ?: CommunityConfig.DEFAULTS
        }.getOrDefault(CommunityConfig.DEFAULTS)
    }

    private fun parse(payload: JsonObject): CommunityConfig? {
        val enabled = (payload["enabled"] as? JsonPrimitive)?.content != "false"
        val title = str(payload["title"]).ifBlank { "交流与反馈" }
        val footer = str(payload["footer"])
        val notice = str(payload["notice"])
        val itemsArr = payload["items"] as? JsonArray ?: return CommunityConfig.DEFAULTS.copy(enabled = false, items = emptyList())
        val items = itemsArr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val label = str(o["label"]).ifBlank { return@mapNotNull null }
            val value = str(o["value"]).ifBlank { return@mapNotNull null }
            val copy = str(o["copy"]).ifBlank { value }
            CommunityItem(
                id = str(o["id"]).ifBlank { label },
                label = label,
                value = value,
                copy = copy,
                jump = str(o["jump"]),
                pkg = str(o["pkg"]),
                fallback = str(o["fallback"]),
            )
        }
        if (items.isEmpty()) return CommunityConfig.DEFAULTS.copy(enabled = false, items = emptyList())
        return CommunityConfig(enabled = enabled, title = title, footer = footer, notice = notice, items = items)
    }

    private fun str(el: kotlinx.serialization.json.JsonElement?): String =
        (el as? JsonPrimitive)?.content.orEmpty().trim()

    private companion object {
        const val KEY_CONFIG = "community_config_v1"
    }
}
