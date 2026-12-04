package com.mobileagent.tools.web

import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * 网页字符集识别。
 *
 * 真 bug：抓网页时原来是 `bytes.toString(Charsets.UTF_8)` —— 遇到 GBK/GB2312 的中文站点
 * 会**整页乱码**（国内老站点、部分政府/学校/企业站大量使用）。抓到一坨问号，模型也没法用。
 *
 * 三层判定（按可靠性从高到低）：
 * 1. HTTP 响应头 `Content-Type: text/html; charset=gbk` —— 最权威；
 * 2. HTML 里的 `<meta charset>` / `<meta http-equiv="Content-Type" content="...charset=...">`；
 * 3. 都没有（或声明了 utf-8 但内容其实是别的编码）时：**按字节合法性判断** ——
 *    UTF-8 是自校验编码，非法序列基本可以断定不是 UTF-8，那就退到 GB18030
 *    （GBK/GB2312 的超集，中文站兜底几乎总对）。
 *
 * 纯逻辑，不碰 Android，可单测。
 */
object HtmlCharset {

    /** 只在 HTML 头部找 meta：charset 声明按规范必须出现在前 1024 字节内。 */
    private const val HEAD_SCAN_BYTES = 2048

    /** 从 Content-Type 头里取 charset（这一层最权威）。 */
    fun fromContentType(contentType: String?): Charset? {
        val ct = contentType ?: return null
        val m = Regex("""charset\s*=\s*["']?([\w-]+)""", RegexOption.IGNORE_CASE).find(ct) ?: return null
        return of(m.groupValues[1])
    }

    /** 从 HTML 头部字节里找 meta 声明。用 ISO-8859-1 解字节（不会因编码丢字节），再正则找 ASCII 关键字。 */
    fun fromMeta(bytes: ByteArray): Charset? {
        val head = String(bytes, 0, minOf(bytes.size, HEAD_SCAN_BYTES), StandardCharsets.ISO_8859_1)
        // 两种写法：<meta charset="gbk"> 与 <meta http-equiv=... content="text/html; charset=gbk">
        val m1 = Regex("""<meta[^>]+charset\s*=\s*["']?([\w-]+)""", RegexOption.IGNORE_CASE).find(head)
        return of(m1?.groupValues?.get(1))
    }

    /** 名字 → Charset；不认识的（或空）返回 null。 */
    fun of(name: String?): Charset? {
        val n = name?.trim()?.trim('"', '\'')?.lowercase() ?: return null
        if (n.isEmpty()) return null
        // 常见别名归一（部分站点的写法不规范）
        val normalized = when (n) {
            "gb2312", "gbk", "gb18030", "x-gbk" -> "gb18030" // GB18030 是超集，用它更安全
            "utf8" -> "utf-8"
            "big5", "big-5" -> "big5"
            else -> n
        }
        return runCatching { Charset.forName(normalized) }.getOrNull()
    }

    /** 字节是不是合法的 UTF-8（严格模式：不允许非法序列、不允许截断）。 */
    fun isValidUtf8(bytes: ByteArray): Boolean = runCatching {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes))
        true
    }.getOrDefault(false)

    /**
     * 最终决定用哪个字符集解码：
     * 响应头 > meta 声明 > 字节合法性（合法 UTF-8 就用它，否则退 GB18030）。
     */
    fun decode(bytes: ByteArray, contentType: String?): String {
        val declared = fromContentType(contentType) ?: fromMeta(bytes)
        if (declared != null) return String(bytes, declared)
        return if (isValidUtf8(bytes)) {
            String(bytes, StandardCharsets.UTF_8)
        } else {
            // 声明缺失且不是合法 UTF-8：中文站绝大多数是 GB18030 家族
            runCatching { String(bytes, Charset.forName("gb18030")) }
                .getOrElse { String(bytes, StandardCharsets.UTF_8) }
        }
    }
}
