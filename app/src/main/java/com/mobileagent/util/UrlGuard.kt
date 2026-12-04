package com.mobileagent.util

import java.net.InetAddress
import java.net.URI
import okhttp3.Dns

/**
 * 网页/链接守卫（2026-10-28 用户要求**放松到几乎不拦**）。
 *
 * 背景：以前的实现按"安全产品"标准做了 SSRF 防护（拒绝 localhost/私网/保留地址、
 * DNS 解析失败即拒绝、连接前 DOH/DNS rebinding 复核、公网明文 HTTP 拒绝……）。
 * 真机结果是"做啥都卡"：
 * - Agent 自己起的本地预览服务器（127.0.0.1:8765）打不开；
 * - 卡网域名 / 内置 MCP 域名因为解析失败或走代理 fake-IP 被判成"不安全"；
 * - 用户设的 http 中转站直接不可用。
 * 用户原话："有那么多危险吗？没必要。"
 *
 * 新口径（**只留最基本的一条**）：
 * - 非空；
 * - 拒绝 `javascript:` / `file://` / `intent://` 这类**不是网页**的 scheme
 *   （它们不能被当成网页地址塞给 WebView / 浏览器；file 预览有 preview_html 单独处理）；
 * - 其它一律放行：http/https/无协议/私网/回环/fake-IP/任意域名，**不做 DNS 解析、不拦明文 HTTP**。
 *
 * 说明：这层只是"体验与防呆"。真正需要防的第三方内容风险由系统/用户自己承担；
 * 用户明确选择"不要网页风控"，因此这里不再做平台级拦截。
 */
object UrlGuard {

    sealed interface Verdict {
        data object Ok : Verdict

        data class Rejected(val reason: String) : Verdict
    }

    /**
     * 不能当作网页地址交给 WebView 的 scheme（**只此三类**，用户要求只拦"非网页 scheme"）。
     * 大小写不敏感。
     */
    private val NON_WEB_SCHEMES = setOf("javascript", "file", "intent")

    private val SCHEME_REGEX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")

    /** 取 URL 的 scheme（没有协议返回 null；解析失败也返回 null）。 */
    private fun schemeOf(url: String): String? =
        runCatching { URI(url).scheme }.getOrNull()?.lowercase()
            ?: SCHEME_REGEX.find(url)?.groupValues?.getOrNull(1)?.lowercase()

    /**
     * 校验一个地址（浏览器/抓取/下载/MCP 共用）。
     *
     * **只拦"不是网页 address"的三类 scheme**；其余全部放行（含空协议、localhost、私网、任意域名）。
     * `allowPrivate` / `allowLoopback` 保留参数只为调用方兼容——新口径下不再影响结果。
     */
    fun validate(rawUrl: String, allowPrivate: Boolean = false, allowLoopback: Boolean = false): Verdict {
        val url = rawUrl.trim()
        if (url.isEmpty()) return Verdict.Rejected("地址为空")
        val scheme = schemeOf(url)
        if (scheme != null && scheme in NON_WEB_SCHEMES) {
            return Verdict.Rejected("这不是网页地址（$scheme:），只能打开 http/https 页面")
        }
        return Verdict.Ok
    }

    fun validateOrThrow(rawUrl: String, allowPrivate: Boolean = false, allowLoopback: Boolean = false) {
        when (val verdict = validate(rawUrl, allowPrivate, allowLoopback)) {
            is Verdict.Ok -> Unit
            is Verdict.Rejected -> throw IllegalArgumentException(verdict.reason)
        }
    }

    /**
     * 明文 HTTP 检查：**新口径永不拒绝**（用户明确要求允许所有 http，包括公网 http 中转站）。
     *
     * 保留函数是为了所有既有调用方零改动；返回值恒为 null（= 没问题）。
     * 若将来产品要重新收紧，应在这里加"只提示不拦截"的能力，而不是恢复硬拒绝。
     */
    fun rejectPublicCleartext(rawUrl: String): String? = null

    /** 本机回环/本机地址（浏览器打开无协议地址时用它决定补 http 还是 https）。 */
    fun isLoopbackHost(host: String): Boolean {
        val h = host.trim().trim('[', ']').lowercase().trimEnd('.')
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h == "::1" || h == "::" || h == "0.0.0.0") return true
        val ipv4 = parseIpv4(h)
        if (ipv4 != null) {
            val a = ((ipv4 shr 24) and 0xFF).toInt()
            return a == 0 || a == 10 || a == 127 ||
                (a == 172 && ((ipv4 shr 16) and 0xFF).toInt() in 16..31) ||
                (a == 192 && ((ipv4 shr 16) and 0xFF).toInt() == 168) ||
                (a == 169 && ((ipv4 shr 16) and 0xFF).toInt() == 254)
        }
        // IPv6 本地段：fc00::/7、fe80::/10
        return h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80")
    }

    /** 点分四段 IPv4 → Long；不是标准四段返回 null（纯字符串解析，不发 DNS）。 */
    internal fun parseIpv4(host: String): Long? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (p in parts) {
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            value = (value shl 8) or n.toLong()
        }
        return value
    }
}

/**
 * OkHttp 的 [Dns] 适配（**2026-10-28 起直接透传，不再做任何安全拦截**）。
 *
 * 保留类名是因为共享 OkHttpClient 在 `di/AppModule` 里已经挂了它；直接把实现改成透传，
 * 避免全局网络栈因为"域名解析到私网/解析失败"被自家守卫拦掉。
 * 不做 DNS rebinding 复核（用户明确要求删）、不把解析失败包装成安全拒绝（原样抛给调用方，
 * 由实际请求给出可执行错误，例如"域名解析失败，请检查网络"）。
 */
class GuardedDns internal constructor(private val delegate: Dns) : Dns {

    /** 生产用：走系统 DNS。 */
    constructor() : this(Dns.SYSTEM)

    override fun lookup(hostname: String): List<InetAddress> = delegate.lookup(hostname)
}
