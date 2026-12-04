package com.mobileagent.security

/**
 * P0-2（2026-11-05）：请求签名/身份校验的 canonical payload（纯函数，JVM 可测）。
 *
 * 服务端 `lib/sec.js` 必须用完全相同的拼法：
 *   method\npath\nts\nnonce\napk_sha256\ncert_sha256\nversionCode
 * 缺少任意一项都视为旧协议（服务端只在兼容期接受）。
 */
object DeviceSignaturePayload {

    fun canonical(
        method: String,
        path: String,
        ts: String,
        nonce: String,
        apkSha256: String,
        certSha256: String,
        versionCode: Int,
    ): String = buildString {
        append(method.uppercase()).append('\n')
        append(path).append('\n')
        append(ts).append('\n')
        append(nonce).append('\n')
        append(apkSha256.lowercase()).append('\n')
        append(certSha256.lowercase()).append('\n')
        append(versionCode)
    }

    /** 旧协议（0.1.147 及更早）：仅 method/path/ts/nonce。 */
    fun legacy(method: String, path: String, ts: String, nonce: String): String =
        method.uppercase() + "\n" + path + "\n" + ts + "\n" + nonce
}
