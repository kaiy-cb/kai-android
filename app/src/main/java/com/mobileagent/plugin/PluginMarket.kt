package com.mobileagent.plugin

import com.mobileagent.data.remote.KaiAccountClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 插件市场（2026-11-18）：服务端下发的精选目录 + 一键安装。
 *
 * 为什么目录放服务端（R3 防拆包）：内置插件随 APK 分发，拆包即得；精选目录和后续
 * 官方维护的插件正文放服务端，App 里只有安装器——市场内容可随时增删，不依赖发版。
 *
 * 安全边界：市场只下发「安装地址清单」，不执行任何代码；安装动作复用现有的
 * 数据插件（manifest 校验/版本/冲突检查）与代码插件（风险确认+沙箱）链路，
 * 市场本身不新增执行面。目录拉取失败 → 精选区块整体隐藏，不影响本地插件功能。
 */
object PluginMarket {

    /**
     * 精选目录地址（由自建后端下发）。
     * 未配置后端时为空串：调用方据此直接标记 [State.Unavailable]，不发任何请求。
     */
    val CATALOG_URL: String
        get() = if (com.mobileagent.data.remote.KaiServerConfig.isConfigured) {
            KaiAccountClient.BASE_URL + "/plugin-market.json"
        } else {
            ""
        }

    /** 目录条目数封顶：防目录被篡改后刷屏/占内存。 */
    const val MAX_ENTRIES = 60

    /** 单条描述封顶（展示用；不校验会撑爆列表）。 */
    private const val MAX_DESC_CHARS = 300

    @Serializable
    data class Entry(
        // 字段全给空默认：服务端目录缺字段时该条目解析为空值、被校验丢弃，
        // 而不是 kotlinx 直接抛异常拖垮整个目录（测试：未知字段忽略 脏条目丢弃）。
        val id: String = "",
        val name: String = "",
        val description: String = "",
        /** data = 数据插件 JSON 直链；code = 代码插件（GitHub 仓库或 zip 直链）。 */
        val type: String = "data",
        val url: String = "",
        val author: String = "",
    )

    @Serializable
    data class Catalog(
        val version: Int = 1,
        val plugins: List<Entry> = emptyList(),
    )

    sealed interface State {
        data object Loading : State
        data class Ready(val entries: List<Entry>) : State

        /** 拉不到目录（离线/服务端异常）：精选区块整体隐藏，不打扰用户。 */
        data object Unavailable : State
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** 解析并校验目录；任何一条不合法就丢弃该条（不因个别脏数据拒绝整个目录）。 */
    fun decode(text: String): Catalog? {
        val catalog = runCatching { json.decodeFromString<Catalog>(text) }.getOrNull() ?: return null
        val valid = catalog.plugins
            .filter { it.id.isNotBlank() && it.name.isNotBlank() }
            .filter { it.url.startsWith("https://") && it.url.length <= 500 }
            .filter { it.type == "data" || it.type == "code" }
            .filter { it.description.length <= MAX_DESC_CHARS }
            .distinctBy { it.id }
            .take(MAX_ENTRIES)
        return Catalog(version = catalog.version, plugins = valid)
    }
}
