package com.mobileagent.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * 当前安装包签名证书的 SHA-256（配合服务端 app_signature 校验）。
 *
 * 重打包 APK **必然换签名证书**，所以这个值变了就说明不是官方包。
 * 服务端 enforce=true 时，不带/带错这个头的请求会被拒绝（登录、内容、技能、MCP、云同步全部 403）。
 */
object AppSignature {

    @Volatile private var cached: String? = null
    @Volatile private var loaded = false

    fun sha256(context: Context): String? {
        if (loaded) return cached
        synchronized(this) {
            if (loaded) return cached
            cached = runCatching { readFromPackage(context) }.getOrNull()
            loaded = true
            return cached
        }
    }

    /** 只给自己的后端加头，绝不能把安装包指纹发给第三方模型服务商。 */
    fun shouldAttach(host: String): Boolean =
        shouldAttachTo(host, com.mobileagent.data.remote.KaiServerConfig.host)

    /** 纯规则（可单测）：host 等于配置的后端域或其子域才附加。未配置时一律不附加。 */
    fun shouldAttachTo(host: String, officialHost: String): Boolean =
        officialHost.isNotBlank() && (host == officialHost || host.endsWith(".$officialHost"))

    /** DER 证书字节 → 大写十六进制（无冒号），失败返回 null。 */
    fun fingerprint(certBytes: ByteArray?): String? {
        if (certBytes == null || certBytes.isEmpty()) return null
        return runCatching {
            toHex(MessageDigest.getInstance("SHA-256").digest(certBytes))
        }.getOrNull()
    }

    /** 字节 → 大写十六进制（无冒号）。 */
    fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private fun readFromPackage(context: Context): String? {
        val pm = context.packageManager
        val packageName = context.packageName
        val certBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            info.signatures?.firstOrNull()?.toByteArray()
        }
        return fingerprint(certBytes)
    }
}
