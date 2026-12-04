package com.mobileagent.security

import android.content.Context
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 请求签名（P0-1 信任链版，2026-11-01 第三轮加固）。
 *
 * ## 与上一版的区别（重要）
 *
 * 上一版设备 secret 由**客户端自己生成**，再凭静态 App 签名头匿名注册 → 攻击者可自己
 * 生成任意 device_id/secret、离线伪造全部请求（03_HARDENED_RETEST H-A）。
 *
 * 现在：
 *  1) 登录后向服务端领一次性 challenge；
 *  2) 服务端生成 device_id + device_secret，绑定当前账号，仅返回一次；
 *  3) 客户端只负责把服务端下发的密钥存进 Android Keystore 加密的 SharedPreferences；
 *  4) 每请求 HMAC，服务端校验：设备属于当前 Bearer token 账号 + 时间窗 + nonce。
 *
 * `device_id` 也由服务端下发，客户端不再自选。
 */
@Singleton
class RequestSigner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keystore: KeystoreStore,
) {

    private companion object {
        const val PREFS = "kai_dev_sign"
        const val KEY_SECRET = "secret_enc"
        const val KEY_DEVICE_ID = "device_id_enc"
        const val KEY_REGISTERED = "registered"
        const val KEY_ATTESTED = "attested"
        const val KEY_ATTEST_VERSION = "attest_version"
        const val KEY_ATTEST_VERSION_CODE = "attest_version_code"
        const val KEY_ATTEST_APK_SHA = "attest_apk_sha"
        const val KEY_BOUND_ACCOUNT = "bound_account"
        const val KEY_CRED_SCHEMA = "cred_schema"
        const val CRED_SCHEMA = 2
        const val AAD = "kai_dev_secret_v2"

        /** 与服务端严格模式保护路径一致（登录不再要求设备签名）。 */
        val SIGNED_PREFIXES = listOf(
            "/api/kai/content/",
            "/api/kai/sync/",
            "/api/kai/ent/",
            "/api/kai/me",
            "/api/kai/activity",
            "/api/kai/attest/",
            // P0-2：服务端 run/* 同样在严格保护路径里；漏签会 403 signature_required
            "/api/kai/run/",
            // P0-2：硬件公钥注册也必须签名（/dev/challenge、/dev/register 由服务端豁免）
            "/api/kai/dev/",
        )
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val hardwareSigner = HardwareSigner(context)

    /**
     * 是否已持有服务端签发的设备凭据（旧版客户端自选密钥没有 device_id，一律视为未注册）。
     * v2 凭据额外记录绑定账号；旧版本凭据首次升级会清空一次，强制按当前账号重新注册，
     * 避免“258 账号的设备凭据被其他账号复用”导致 403。
     */
    fun isRegistered(): Boolean {
        if (prefs.getInt(KEY_CRED_SCHEMA, 0) < CRED_SCHEMA) {
            clearCredentials()
            return false
        }
        return prefs.getBoolean(KEY_REGISTERED, false) &&
            !deviceId().isNullOrBlank() && !secretOrNull().isNullOrBlank()
    }

    /** 这组设备凭据绑定的是哪个账号（userId 或 email；空=旧凭据）。 */
    fun boundAccountId(): String = prefs.getString(KEY_BOUND_ACCOUNT, "").orEmpty()

    /** 服务端签发的设备 ID（未注册返回 null）。 */
    fun deviceId(): String? {
        val enc = prefs.getString(KEY_DEVICE_ID, null) ?: return null
        return runCatching { keystore.decrypt(enc, AAD) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * P0-2（2026-11-05）：请求签名要覆盖的“客户端身份”三件套。
     *
     * 服务端拿它和 attestation 时记录的 apk/cert/versionCode 比对：
     * 重签包/复制来的设备凭据，真实 APK 哈希与证书对不上 → 拒绝。
     * APK 哈希优先走 native 直读真实 base.apk，native 不可用时用 Java 流式 SHA-256 兜底。
     */
    data class ClientClaim(
        val apkSha256: String,
        val certSha256: String,
        val versionCode: Int,
    )

    private val claimLazy: ClientClaim? by lazy { buildClaim() }

    /** 当前安装包身份（受签名保护）；取不到返回 null（走旧协议，服务端按策略决定是否放行）。 */
    fun clientClaim(): ClientClaim? = claimLazy

    private fun buildClaim(): ClientClaim? {
        val apk = apkSha256() ?: return null
        val cert = runCatching { com.mobileagent.util.AppSignature.sha256(context) }
            .getOrNull()?.lowercase()?.takeIf { it.length == 64 } ?: return null
        val versionCode = com.mobileagent.BuildConfig.VERSION_CODE
        if (versionCode <= 0) return null
        return ClientClaim(apk, cert, versionCode)
    }

    private fun apkSha256(): String? {
        val path = context.applicationInfo?.sourceDir ?: return null
        // 1) native 直读真实 base.apk（与 attestation 同源，改 Java 层无法伪造）
        runCatching {
            KaiNative.integritySignals(path)?.get("apk_sha256")
                ?.lowercase()
                ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
        }.getOrNull()?.let { return it }
        // 2) Java 流式 SHA-256 兜底（native 未加载的 ROM）
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            File(path).inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            AppIntegrity.hex(digest.digest())
        }.getOrNull()
    }

    /** 设备 secret（仅用于 HMAC；未注册返回 null）。 */
    fun secretOrNull(): String? {
        val enc = prefs.getString(KEY_SECRET, null) ?: return null
        return runCatching { keystore.decrypt(enc, AAD) }.getOrNull()?.takeIf { it.length >= 32 }
    }

    /** P0-1：服务端可验证 attestation 是否已完成（v2 绑定 APK/证书/包名/versionCode）。 */
    fun isAttested(): Boolean {
        if (!prefs.getBoolean(KEY_ATTESTED, false)) return false
        if (prefs.getInt(KEY_ATTEST_VERSION, 0) < 2) return false
        // 升级/换包后必须重新 attestation：proof 绑定的是当时那个 APK 的 versionCode + SHA。
        if (prefs.getInt(KEY_ATTEST_VERSION_CODE, 0) != com.mobileagent.BuildConfig.VERSION_CODE) return false
        // 同 versionCode 的重新构建（测试包/热修）也要重测：比较当前安装包 SHA。
        val attestedApk = prefs.getString(KEY_ATTEST_APK_SHA, "").orEmpty()
        val currentApk = clientClaim()?.apkSha256.orEmpty()
        return attestedApk.isNotBlank() && currentApk.isNotBlank() &&
            attestedApk.equals(currentApk, ignoreCase = true)
    }

    fun markAttested() {
        prefs.edit()
            .putBoolean(KEY_ATTESTED, true)
            .putInt(KEY_ATTEST_VERSION, 2)
            .putInt(KEY_ATTEST_VERSION_CODE, com.mobileagent.BuildConfig.VERSION_CODE)
            .putString(KEY_ATTEST_APK_SHA, clientClaim()?.apkSha256.orEmpty())
            .apply()
    }

    /** 保存服务端下发的设备凭据（只此一次；覆盖旧的客户端自选密钥），并记录绑定账号。 */
    fun installServerCredentials(deviceId: String, deviceSecret: String, accountId: String = "") {
        if (deviceId.isBlank() || deviceSecret.length < 32) return
        prefs.edit()
            .putString(KEY_DEVICE_ID, keystore.encrypt(deviceId, AAD))
            .putString(KEY_SECRET, keystore.encrypt(deviceSecret, AAD))
            .putBoolean(KEY_REGISTERED, true)
            .putString(KEY_BOUND_ACCOUNT, accountId)
            .putInt(KEY_CRED_SCHEMA, CRED_SCHEMA)
            .apply()
    }

    /** 退出登录不清密钥——同一台设备、同一账号复用同一把；换账号由 AccountGuard 比对后清空。 */
    fun clearRegistrationFlag() {
        prefs.edit().putBoolean(KEY_REGISTERED, false).apply()
    }

    /** 清空设备凭据（换账号/换设备/服务端吊销后调用）。 */
    fun clearCredentials() {
        prefs.edit()
            .remove(KEY_DEVICE_ID)
            .remove(KEY_SECRET)
            .remove(KEY_BOUND_ACCOUNT)
            .putBoolean(KEY_REGISTERED, false)
            .putBoolean(KEY_ATTESTED, false)
            .putInt(KEY_ATTEST_VERSION, 0)
            .putInt(KEY_ATTEST_VERSION_CODE, 0)
            .remove(KEY_ATTEST_APK_SHA)
            .putInt(KEY_CRED_SCHEMA, CRED_SCHEMA)
            .apply()
    }

    fun needsSignature(path: String): Boolean {
        if (!isRegistered()) return false
        // 设备注册引导端点本身不要求签名（此时设备凭据还没拿到/正在换）。
        if (path == "/api/kai/dev/challenge" || path == "/api/kai/dev/register") return false
        return SIGNED_PREFIXES.any { path.startsWith(it) }
    }

    /**
     * 计算签名（hex 小写，与服务端 `$security.hs256` 对齐）；无凭据返回空串。
     *
     * P0-2：payload 追加 apk_sha256/cert_sha256/versionCode 三行；服务端会与 attestation
     * 记录比对。旧 4 行协议只在服务端兼容期被接受。
     */
    fun sign(method: String, path: String, ts: String, nonce: String): String {
        val secret = secretOrNull() ?: return ""
        val claim = clientClaim()
        val payload = if (claim != null) {
            DeviceSignaturePayload.canonical(
                method, path, ts, nonce,
                claim.apkSha256, claim.certSha256, claim.versionCode,
            )
        } else {
            DeviceSignaturePayload.legacy(method, path, ts, nonce)
        }
        // H9：优先走 native；自检失败时回退 Java。
        if (KaiNative.isHmacTrusted()) {
            KaiNative.hmacSha256(secret, payload)?.takeIf { it.length == 64 }?.let { return it }
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }

    /**
     * 与签名同源的客户端身份请求头（服务端用于绑定 attestation 记录）。
     *
     * 2026-11-19：debug 构建是调试签名，永远不在官方证书/发布列表内——发声明头只会被
     * apk_claim.js 以 cert_mismatch 拒绝（云同步/内容/权益全部 403）。改为 debug 不发声明头，
     * 服务端按旧客户端通道放行（该检查本就是声明级、可省头，非安全硬边界）；release 构建
     * 照常声明并接受官方校验。签名 payload（sign/hardwareHeaders）仍带真实身份，与
     * attestation 记录自洽，不受影响。
     */
    fun claimHeaders(): Map<String, String> {
        if (com.mobileagent.BuildConfig.DEBUG) return emptyMap()
        val claim = clientClaim() ?: return emptyMap()
        return mapOf(
            "X-KAI-Apk-Sha" to claim.apkSha256,
            "X-KAI-Cert-Sha" to claim.certSha256,
            "X-KAI-Ver" to claim.versionCode.toString(),
        )
    }

    /** Android Keystore 硬件公钥（04||X||Y hex）；不可用返回 null。 */
    fun hardwarePublicKeyHex(): String? = hardwareSigner.publicKeyHex()

    /**
     * P0-2：硬件签名头（X-KAI-Hw-Ts/Nonce/Sig）。签名覆盖与 HMAC 相同的 canonical payload，
     * 服务端在登录/续期/敏感接口上用已注册公钥验签。取不到硬件密钥返回空 map。
     */
    fun hardwareHeaders(method: String, path: String): Map<String, String> {
        val claim = clientClaim() ?: return emptyMap()
        val ts = System.currentTimeMillis().toString()
        val nonce = newNonce()
        val payload = DeviceSignaturePayload.canonical(
            method, path, ts, nonce,
            claim.apkSha256, claim.certSha256, claim.versionCode,
        )
        val sig = hardwareSigner.sign(payload) ?: return emptyMap()
        return mapOf(
            "X-KAI-Hw-Ts" to ts,
            "X-KAI-Hw-Nonce" to nonce,
            "X-KAI-Hw-Sig" to sig,
        )
    }

    fun newNonce(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
            .replace("=", "").replace("+", "").replace("/", "")
    }
}

