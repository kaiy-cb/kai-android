package com.mobileagent.security

import android.content.Context
import android.os.Build
import com.mobileagent.util.AppSignature

/**
 * H9/P0-1（2026-11-01 会员防护改造）：native 核心校验入口。
 *
 * 目前承载：
 *  - HMAC-SHA256（请求签名/H10 token 相关计算的 native 实现，Java 侧只做 fallback）；
 *  - 完整性信号（TracerPid、/proc/self/maps 的 Frida/LSPosed/Substrate 痕迹、
 *    native 直读 APK 的 SHA-256）；
 *  - attestation：native 直读真实 base.apk 的 SHA-256，与证书/包名/versionCode 一起签名。
 *
 * 设计原则：native 是首选实现，但不是单点故障——加载失败时 Java 实现兜底，
 * 避免不同 ROM/ABI 直接崩溃（安全降级由服务端 attestation 决定）。
 */
object KaiNative {

    private val loaded: Boolean = runCatching {
        System.loadLibrary("kai_guard")
        true
    }.getOrElse { false }

    fun isAvailable(): Boolean = loaded

    /**
     * native HMAC 自检（RFC 4231 风格测试向量：HMAC-SHA256("key","")）。
     * 只有自检通过才让 RequestSigner 走 native；否则 Java 兜底（同时上报 native_hmac_ok=false）。
     */
    private val hmacTrusted: Boolean by lazy {
        if (!loaded) false
        else runCatching {
            hmacSha256("key", "") == "5d5d139563c95b5967b9bd9a8c9b233a9dedb45072794cd232dc1b74832607d0"
        }.getOrDefault(false)
    }

    fun isHmacTrusted(): Boolean = loaded && hmacTrusted

    /** native HMAC-SHA256(hex)；不可用时返回 null（调用方回退 Java）。 */
    fun hmacSha256(secret: String, payload: String): String? {
        if (!loaded) return null
        return runCatching { nativeHmacSha256(secret, payload) }.getOrNull()
    }

    /**
     * 自建后端地址在 native 侧再校验一次（https + host 非空 + 端口合法）。
     * native 不可用返回 null（Java 规则兜底）；native 可用时返回其判定。
     */
    fun validateKaiEndpoint(scheme: String, host: String, port: Int): Boolean? {
        if (!loaded) return null
        return runCatching { nativeValidateKaiEndpoint(scheme, host, port) == 1 }.getOrNull()
    }

    /**
     * P0-1（2026-11-08）：native Ed25519 验签（服务端云同步响应签名）。
     * 失败/未加载返回 null；调用方必须 fail-closed（不得把未验签数据当官方云端）。
     */
    fun verifyEd25519(publicKeyB64: String, message: String, signatureB64: String): Boolean? {
        if (!loaded) return null
        return runCatching { nativeVerifyEd25519(publicKeyB64, message, signatureB64) == 1 }.getOrNull()
    }

    /** native 完整性信号："k=v;k=v;"；不可用时返回 null。 */
    fun integritySignals(apkPath: String): Map<String, String>? {
        if (!loaded) return null
        val raw = runCatching { nativeIntegritySignals(apkPath) }.getOrNull() ?: return null
        if (raw.isBlank()) return null
        val out = LinkedHashMap<String, String>()
        raw.split(";").forEach { part ->
            val i = part.indexOf('=')
            if (i > 0) out[part.substring(0, i)] = part.substring(i + 1)
        }
        return out
    }

    /**
     * P0-1：native attestation，绑定 APK 哈希 + 证书 + 包名 + versionCode。
     * 返回 JSON（apk_sha256/cert_sha256/package/version_code/sig），不可用返回 null。
     */
    fun attest(context: Context, secret: String, challenge: String): String? {
        if (!loaded || !isHmacTrusted()) return null
        val cert = AppSignature.sha256(context)?.lowercase()
        if (cert.isNullOrBlank()) return null
        val pkg = context.packageName
        val versionCode = runCatching {
            val info = context.packageManager.getPackageInfo(pkg, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
        }.getOrDefault(0L).toInt()
        if (versionCode <= 0) return null
        return runCatching {
            nativeAttest(secret, challenge, pkg, cert, versionCode)
        }.getOrNull()?.takeIf { it.contains("sig") && it.contains("apk_sha256") }
    }

    private external fun nativeValidateKaiEndpoint(scheme: String, host: String, port: Int): Int
    private external fun nativeVerifyEd25519(publicKeyB64: String, message: String, signatureB64: String): Int
    private external fun nativeHmacSha256(secret: String, payload: String): String
    private external fun nativeIntegritySignals(apkPath: String): String
    private external fun nativeAttest(
        secret: String,
        challenge: String,
        packageName: String,
        certSha256: String,
        versionCode: Int,
    ): String
}
