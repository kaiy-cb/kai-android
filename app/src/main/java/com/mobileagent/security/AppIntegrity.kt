package com.mobileagent.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * 应用完整性（签名自校验）。
 *
 * 商业化的现实：客户端挡不住决心坚定的逆向，但**必须能发现自己"不是官方包"**——
 * 被二次打包/改签名的包，签名指纹一定变。用途：
 * - 线上排障时区分"官方包的问题"和"被人改过的包"；
 * - 后续可把指纹随心跳上报，服务端对异常包降级/拒绝（服务端记录，需配套接口）；
 * - 设置页「关于」里对用户透明展示，不假装是防破解。
 *
 * 注意：debug 包正常用 debug 证书签名，这里比对的是**正式证书**；
 * 本项目自测用"release 证书重签 debug 包"的流水线，所以自测时也应当匹配。
 */
object AppIntegrity {

    /**
     * 正式签名证书 SHA-256（小写十六进制）。
     *
     * 开源版默认空 = **不判定"官方证书"**（仓库不带作者签名指纹）。
     * 自行分发时填入自己的证书指纹即可启用"官方包"自检。
     */
    const val EXPECTED_RELEASE_CERT_SHA256 = ""

    /** 当前安装包的签名证书 SHA-256（小写十六进制）；取不到返回 null。 */
    fun signatureSha256(context: Context): String? = runCatching {
        val pm = context.packageManager
        val pkg = context.packageName
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            val signing = info.signingInfo ?: return@runCatching null
            val signers = if (signing.hasMultipleSigners()) {
                signing.apkContentsSigners
            } else {
                signing.signingCertificateHistory
            }
            signers.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return@runCatching null
        hex(digest.digest(bytes))
    }.getOrNull()

    /** 是否是官方正式证书签的包；开源版未配置期望指纹时恒为 false。 */
    fun isOfficialSignature(context: Context): Boolean {
        if (EXPECTED_RELEASE_CERT_SHA256.isBlank()) return false
        val actual = signatureSha256(context) ?: return false
        return actual.equals(EXPECTED_RELEASE_CERT_SHA256, ignoreCase = true)
    }

    fun statusLine(context: Context): String {
        val actual = signatureSha256(context) ?: return "签名：读取失败"
        val official = EXPECTED_RELEASE_CERT_SHA256.isNotBlank() &&
            actual.equals(EXPECTED_RELEASE_CERT_SHA256, ignoreCase = true)
        return "签名：" + actual.take(16) + "… " + if (official) "（官方证书 ✓）" else "（非官方证书 ⚠）"
    }

    /** 纯函数：字节 → 小写十六进制（便于单测）。 */
    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        bytes.forEach { b ->
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"
}
