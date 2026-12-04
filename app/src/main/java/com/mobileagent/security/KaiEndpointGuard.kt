package com.mobileagent.security

import com.mobileagent.data.remote.KaiServerConfig
import okhttp3.CertificatePinner
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * 自建后端请求的地址与 TLS 校验层。
 *
 * 开源版默认**不连接任何私有服务**（[KaiServerConfig.isConfigured] == false）：
 * 此时任何 `/api/kai/` 请求都会被拦截并立即失败，不会产生外部流量。
 *
 * 配置了 `-PkaiServerBase=...` 之后：
 * 1. 官方接口请求必须是 https（本机调试地址除外），host 必须与配置的 host 一致，不允许 userinfo；
 * 2. 如需要证书固定（SPKI pinning），把证书 pin 填进 [PIN_SPECS]，按 [KaiServerConfig.host] 生效；
 * 3. 关键校验在 native 层再问一次（KaiNative.validateKaiEndpoint）。
 *
 * 注意：**BYOK 的模型供应商地址不在这里限制**——用户填自己的 https/http 地址是产品能力；
 * 这里只认"路径像 KAI 后端接口"的请求（/api/kai/、/api/collections/users、/api/files/token）。
 */
object KaiEndpointGuard {

    /** 配置的后端 host；空 = 未配置。 */
    val OFFICIAL_HOST: String get() = KaiServerConfig.host

    /**
     * 允许的端口：默认只放行 443；自建后端用非 443 时在构建期把端口加进来即可。
     * 本机调试地址（127.0.0.1 / 10.0.2.2）不限制端口，方便本地 PocketBase 联调。
     */
    val ALLOWED_PORTS: Set<Int> = setOf(443)

    /**
     * SPKI pin 列表（`sha256/<base64>`）。
     * 开源版默认空 = 不做证书固定（自建后端证书未知，硬编码 pin 会把用户锁死）。
     * 固定自己证书：把证书 SPKI 的 sha256/base64 填进来。
     */
    val PIN_SPECS: List<String> = emptyList()

    fun pinner(): CertificatePinner {
        val host = OFFICIAL_HOST
        if (host.isBlank() || PIN_SPECS.isEmpty()) {
            return CertificatePinner.Builder().build()
        }
        return CertificatePinner.Builder()
            .apply { PIN_SPECS.forEach { add(host, it) } }
            .build()
    }

    /** 这条 URL 是否在"KAI 后端接口"范围内（用于把 BYOK 请求排除在外）。 */
    fun isKaiRequest(url: HttpUrl): Boolean =
        KaiEndpointRules.isKaiRequest(OFFICIAL_HOST, url)

    /**
     * 地址规则：配置了后端时要求 https（本机调试允许 http）+ host 一致 + 无 userinfo。
     * 未配置时一律 false（请求本来就不该发生）。
     */
    fun isValidKaiUrl(url: HttpUrl): Boolean = KaiEndpointRules.isValidKaiUrl(
        isConfigured = KaiServerConfig.isConfigured,
        configuredHost = OFFICIAL_HOST,
        url = url,
        allowedPorts = ALLOWED_PORTS,
    )

    /**
     * Java + native 双校验：native 不可用时退回 Java 规则（ROM/ABI 降级不闪退），
     * native 明确返回 false 时拒绝（fail-closed）。
     */
    fun validateWithNative(url: HttpUrl): Boolean {
        if (!isValidKaiUrl(url)) return false
        // 本机调试地址允许 http，native 只认真实 https 后端
        if (KaiEndpointRules.isLoopbackHost(url.host)) return true
        val native = KaiNative.validateKaiEndpoint(url.scheme, url.host, url.port)
        return native ?: true
    }

    /** 全局拦截器：只拦 KAI 后端接口，BYOK/网页等其他 host 原样放行。 */
    val interceptor: Interceptor = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        if (isKaiRequest(url) && !validateWithNative(url)) {
            throw IOException("服务端地址校验失败（未配置或不是 https），已拒绝连接")
        }
        chain.proceed(request)
    }
}

/**
 * 地址规则纯函数（可单测；把 BuildConfig 依赖留在 [KaiEndpointGuard] 外壳里）。
 */
internal object KaiEndpointRules {

    fun isKaiRequest(configuredHost: String, url: HttpUrl): Boolean {
        val path = url.encodedPath
        return (url.host == configuredHost && configuredHost.isNotBlank()) ||
            path.startsWith("/api/kai/") ||
            path.startsWith("/api/collections/users") ||
            path.startsWith("/api/files/token")
    }

    fun isValidKaiUrl(
        isConfigured: Boolean,
        configuredHost: String,
        url: HttpUrl,
        allowedPorts: Set<Int>,
    ): Boolean {
        if (!isConfigured) return false
        if (configuredHost.isBlank() || url.host != configuredHost) return false
        if (!url.username.isNullOrBlank() || !url.password.isNullOrBlank()) return false
        if (isLoopbackHost(configuredHost)) return true
        if (url.scheme != "https") return false
        if (url.port !in allowedPorts) return false
        return true
    }

    fun isLoopbackHost(host: String): Boolean =
        host == "127.0.0.1" || host == "localhost" || host == "10.0.2.2"
}
