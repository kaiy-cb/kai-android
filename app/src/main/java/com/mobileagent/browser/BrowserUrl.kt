package com.mobileagent.browser

/**
 * 内置浏览器的 URL 规整（**纯逻辑**，JVM 可单测）。
 *
 * 2026-10-28 真机反馈：Agent 起本地预览服务（`127.0.0.1:8765`）后，`browser_open` 一律补
 * `https://`，本地 HTTP 服务直接打不开；而且外部链接也常被旧的安全守卫拦。
 * 现在按"host 是不是本机/内网"决定补 `http` 还是 `https`：
 * - localhost / 127.x / ::1 / 10.x / 172.16-31.x / 192.168.x / 169.254.x / 198.18-19.x /
 *   `*.local` / `*.lan` / `*.internal` / 0.0.0.0 → `http://`（本地服务几乎都是 http）；
 * - 其它域名 → `https://`。
 *
 * 已有 http/https 的原样返回；`javascript:` / `file://` / `intent://` 等非网页 scheme 返回 null
 * （调用方给"不是网页地址"的可执行提示）。
 */
object BrowserUrl {

    private val NON_WEB_SCHEMES = setOf("javascript", "intent")

    /**
     * 补全并校验地址；返回可直接 loadUrl 的地址，null = 不是可打开的网页地址。
     *
     * 例：`localhost:3000` → `http://localhost:3000`；
     *     `127.0.0.1:8080/game` → `http://127.0.0.1:8080/game`；
     *     `example.com` → `https://example.com`；
     *     `https://x.com/a` → 原样。
     */
    fun complete(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        // scheme 判定要区分 "localhost:3000"（host:端口）与 "javascript:alert(1)"（真 scheme）：
        // 只有 "://" 才算"带协议"；只有 javascript/file/intent 才按非网页 scheme 拒绝；
        // 其余 "xxx:digits" 按"host:port"处理，不能把 localhost 误判成协议。
        val colon = s.indexOf(':')
        if (colon > 0) {
            val prefix = s.substring(0, colon)
            val looksLikeScheme = prefix.first().isLetter() &&
                prefix.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
            if (looksLikeScheme) {
                val after = s.substring(colon + 1)
                val scheme = prefix.lowercase()
                if (after.startsWith("//")) {
                    // 真正的 scheme://：内置浏览器允许 http/https 与 file://（本地 HTML 预览/截图），
                    // 其它（js/intent 等）返回 null。
                    return if (scheme == "http" || scheme == "https" || scheme == "file") s else null
                }
                if (scheme in NON_WEB_SCHEMES) return null
                val portLike = after.isNotEmpty() &&
                    after.substringBefore('/').substringBefore('?').all { it.isDigit() }
                if (!portLike) return null // mailto:/tel: 等非网页 scheme
            }
        }
        // 去掉误输入的前导 "//"；仍然没有协议
        val body = s.removePrefix("//")
        if (body.isEmpty()) return null
        val host = hostOf(body)
        val prefix = if (isLocalHost(host)) "http://" else "https://"
        return prefix + body
    }

    /** 从 `host[:port]/path?query#frag` 里取出 host（不含端口；IPv6 方括号形式会去括号）。 */
    internal fun hostOf(authorityAndPath: String): String {
        val authority = authorityAndPath.substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        // 去掉 userinfo
        val afterUser = authority.substringAfterLast('@')
        if (afterUser.startsWith("[")) {
            // IPv6：[::1]:8080
            return afterUser.substringAfter('[').substringBefore(']')
        }
        return afterUser.substringBefore(':')
    }

    /** 是否本机/内网地址（纯字符串规则，不做 DNS 解析 —— 主线程调用也安全）。 */
    internal fun isLocalHost(host: String): Boolean {
        val h = host.trim().trim('[', ']').lowercase().trimEnd('.')
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".internal")) return true
        if (h == "::1" || h == "::" || h == "0.0.0.0") return true
        if (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80")) return true
        val parts = h.split('.')
        if (parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }) {
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            return when {
                a == 0 -> true                       // 0.0.0.0/8
                a == 10 -> true                      // 10/8
                a == 127 -> true                     // 环回
                a == 169 && b == 254 -> true         // link-local
                a == 172 && b in 16..31 -> true      // 172.16/12
                a == 192 && b == 168 -> true         // 192.168/16
                a == 198 && b in 18..19 -> true      // 代理 fake-IP（Clash/Surge）
                else -> false
            }
        }
        return false
    }
}
