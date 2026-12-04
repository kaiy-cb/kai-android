package com.mobileagent.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * P0-2（2026-11-05）：Android Keystore 硬件私钥签名。
 *
 * - 私钥生成在 TEE/StrongBox，**不可导出**；重签包（不同签名证书）无法使用原私钥
 *   （Android Keystore 按 包名 + 签名证书 绑定密钥访问权限）。
 * - 服务端保存公钥（首次注册），之后每个敏感请求验 ECDSA 签名；
 *   复制 device_secret / 复制 App 数据都不够，必须能调用原硬件私钥。
 * - 这不能防“root + Frida 在官方 App 进程里当签名机”这种国家级攻击，
 *   但普通改包/重签/复制凭据到此为止。
 *
 * 密钥在 App 更新后保留；卸载/清数据后会重新生成（服务端允许首次注册，已注册后不可静默替换）。
 */
class HardwareSigner(context: Context) {

    private val appContext = context.applicationContext
    private val alias = "kai_hw_sig_v1"

    @Volatile private var signer: Signature? = null
    @Volatile private var pubHex: String? = null
    @Volatile private var attempted = false

    /** 公钥（04||X||Y，hex）；不可用返回 null。 */
    fun publicKeyHex(): String? {
        ensureKey()
        return pubHex
    }

    /** 对 payload 做 SHA256withECDSA，返回 DER 签名的 hex；不可用返回 null。 */
    fun sign(payload: String): String? {
        ensureKey()
        val sig = synchronized(this) {
            val cached = signer
            if (cached != null) cached else createSigner()
        } ?: return null
        return runCatching {
            synchronized(this) {
                sig.initSign(keyStorePrivateKey() ?: return null)
                sig.update(payload.toByteArray(Charsets.UTF_8))
                val der = sig.sign()
                der.joinToString("") { b -> "%02x".format(b) }
            }
        }.getOrNull()
    }

    private fun ensureKey() {
        if (attempted) return
        synchronized(this) {
            if (attempted) return
            attempted = true
            runCatching {
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                needGenerate = !ks.containsAlias(alias)
            }
            if (needGenerate) runCatching { generateKey() }
            runCatching {
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val cert = ks.getCertificate(alias) ?: return@runCatching
                val pub = cert.publicKey as? java.security.interfaces.ECPublicKey ?: return@runCatching
                pubHex = "04" + pub.w.affineX.toString(16).padStart(64, '0') +
                    pub.w.affineY.toString(16).padStart(64, '0')
            }
        }
    }

    private var needGenerate = false

    private fun generateKey() {
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
            .build()
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        gen.initialize(spec)
        gen.generateKeyPair()
    }

    private fun createSigner(): Signature? = runCatching {
        Signature.getInstance("SHA256withECDSA").also { signer = it }
    }.getOrNull()

    private fun keyStorePrivateKey(): java.security.PrivateKey? =
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(alias, null) as? java.security.PrivateKey)
        }.getOrNull()

    companion object {
        /** 兼容占位：服务端公钥以 hex 传输；这里只处理公钥，不处理 Base64。 */
        fun hexToBase64(hex: String): String = Base64.encodeToString(hexToBytes(hex), Base64.NO_WRAP)

        private fun hexToBytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i ->
                ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
            }
    }
}
