package com.mobileagent.data.remote

import com.mobileagent.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 服务端接入点（开源版默认关闭）。
 *
 * 本仓库是 KAI 的开源 Android 客户端，**默认不连接任何私有服务**：
 * 账号、会员、云同步、云端环境、插件市场、在线更新在未配置时全部不可用，
 * App 本身以 BYOK（用户自填模型 Key）单机模式完整可用。
 *
 * 想接自己的后端：
 * ```
 * ./gradlew assembleDebug -PkaiServerBase=https://your.host
 * ```
 * 或用环境变量 `KAI_SERVER_BASE`（构建期注入 BuildConfig.KAI_SERVER_BASE）。
 *
 * 设计说明：
 * - [configuredBaseUrl] 是真正注入的地址，空表示未配置；
 * - [effectiveBaseUrl] 是给网络层用的地址：未配置时指向本机 discard 端口（127.0.0.1:9），
 *   URL 能正常构造、连接立即失败，不会产生任何外部流量，也避免空地址导致 OkHttp 抛
 *   IllegalArgumentException 把调用方崩掉；
 * - [isConfigured] 供 UI / 启动门禁判断"是否显示需要服务端的功能"。
 */
object KaiServerConfig {

    /** 构建期注入的后端根地址（已去掉末尾斜杠）。空 = 未配置。 */
    val configuredBaseUrl: String = BuildConfig.KAI_SERVER_BASE.trim().trimEnd('/')

    /** 是否配置了自建后端。所有服务端功能在展示/调用前都要先看这个。 */
    val isConfigured: Boolean get() = configuredBaseUrl.isNotBlank()

    /**
     * 网络层实际使用的地址。
     * 未配置时用 `http://127.0.0.1:9`：本地 discard 端口，连接立即被拒，
     * 现有 IOException 错误处理链路可以照常工作，且不会访问任何外部主机。
     */
    val effectiveBaseUrl: String
        get() = configuredBaseUrl.ifBlank { "http://127.0.0.1:9" }

    /** 后端主机名（用于同源校验）。空 = 未配置。 */
    val host: String = runCatching {
        configuredBaseUrl.toHttpUrlOrNull()?.host.orEmpty()
    }.getOrDefault("")

    /** 配置的地址是否 https（本机调试地址允许 http）。 */
    val isHttps: Boolean get() = configuredBaseUrl.startsWith("https://")
}
