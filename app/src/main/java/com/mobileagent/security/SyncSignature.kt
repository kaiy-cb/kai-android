package com.mobileagent.security

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 云同步响应验签（2026-11-08 反代理 P0-1；2026-11-19 增加 V2 摘要签名）。
 *
 * 服务端对 `/api/kai/sync/...` 响应签名，通过响应头下发；客户端用内置公钥在 native 层验签。
 *
 * - **V1（旧）**：`X-KAI-Sync-Sig` = Ed25519(响应体本身)。服务端用纯 JS 的 TweetNaCl 签名，
 *   速度约 10KB/s：5MB 的换机恢复要签 1~2 分钟（真机实测首字节 99s，客户端 25s 超时必失败）。
 *   新服务端只对 ≤256KB 的响应计算 V1（老客户端兼容），大包不再计算。
 * - **V2（新）**：`X-KAI-Sync-Sig2` = Ed25519(HMAC-SHA256(响应体, [V2_HMAC_KEY]) 的 64 位十六进制文本)。
 *   服务端用 Go 侧 `$security.hs256` 算摘要（毫秒级），只对固定长度摘要签名——速度与响应体大小无关。
 *   客户端在这里用同样的 HMAC-SHA256 算摘要再验签。HMAC 的 key 是公开常量（仅作强哈希与域分隔），
 *   安全性仍由 Ed25519 私钥保证：没有私钥无法对任意摘要生成合法签名。
 *
 * 判定原则：**验签失败/缺失 → 不是官方云端**，调用方必须拒绝把数据当官方云（可提示重试）。
 */
object SyncSignature {

    /** V1：对响应体本身的 Ed25519 签名（base64）。 */
    const val HEADER = "X-KAI-Sync-Sig"

    /** V2：对 HMAC 摘要文本的 Ed25519 签名（base64）。 */
    const val HEADER_V2 = "X-KAI-Sync-Sig2"

    /** 响应头：签名方案版本（"2" = Sig2 有效）。 */
    const val HEADER_VERSION = "X-KAI-Sync-Sig-V"

    /** 请求头：声明本客户端支持 V2（服务端据此跳过昂贵的 V1 体签名）。 */
    const val REQUEST_HEADER = "X-KAI-Sync-Sig-V"

    const val VERSION_V2 = "2"

    /** V2 摘要用的公开常量，必须与服务端 `lib/sync_sign.js` 的 V2_HMAC_KEY 完全一致。 */
    const val V2_HMAC_KEY = "kai-sync-v2-hmac-2026"

    /** 构建期注入（debug 默认测试钥；release 必须用 -PkaiSyncPubKey 注入生产公钥）。 */
    val PUBLIC_KEY_B64: String = com.mobileagent.BuildConfig.KAI_SYNC_PUBKEY

    /**
     * @param body 原始响应体 UTF-8 字符串（必须与签名时完全一致）
     * @param sigB64 响应头 X-KAI-Sync-Sig（V1，可能为空）
     * @param sig2B64 响应头 X-KAI-Sync-Sig2（V2，可能为空）
     * @param verifyFn 可注入的验签实现（测试用）；默认 native
     */
    fun isOfficial(
        body: String,
        sigB64: String?,
        sig2B64: String? = null,
        verifyFn: (message: String, signatureB64: String) -> Boolean? = ::nativeVerify,
    ): Boolean {
        if (body.isEmpty()) return false
        // 优先 V2：签名对象是固定 64 字符的摘要文本，验签开销与响应体大小无关。
        if (!sig2B64.isNullOrBlank()) {
            val digest = hmacSha256Hex(body, V2_HMAC_KEY)
            return verifyFn(digest, sig2B64.trim()) == true
        }
        if (sigB64.isNullOrBlank()) return false
        return verifyFn(body, sigB64.trim()) == true
    }

    /** HMAC-SHA256 → 64 位小写十六进制（与服务端 `$security.hs256` 输出一致）。 */
    fun hmacSha256Hex(body: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val bytes = mac.doFinal(body.toByteArray(Charsets.UTF_8))
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xff
            hex[i * 2] = digits[b ushr 4]
            hex[i * 2 + 1] = digits[b and 0x0f]
        }
        return String(hex)
    }

    private fun nativeVerify(message: String, signatureB64: String): Boolean? =
        KaiNative.verifyEd25519(PUBLIC_KEY_B64, message, signatureB64)
}
