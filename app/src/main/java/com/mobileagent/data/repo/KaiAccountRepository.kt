package com.mobileagent.data.repo

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.mobileagent.BuildConfig
import com.mobileagent.data.legal.AgreementVersions
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.security.KeystoreStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * KAI 账号仓库：登录态的本地事实源（登录/注册/退出）+ 账号心跳 + 设备上报。
 *
 * 存储设计：
 * - token 用 AndroidKeyStore 加密后落 SharedPreferences（与 API Key 同一套加密设施）；
 * - email 明文存（不是秘密，设置页要显示）；
 * - **同步可读**（hasToken/email 不挂起）——启动分流要在第一帧前拿到答案。
 *
 * 退出登录只清本机登录态：对话、模型配置、技能这些本机数据**一律不动**。
 */
@Singleton
class KaiAccountRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: KaiAccountClient,
    private val keystore: KeystoreStore,
    /** 设备标识（与网络层的 X-KAI-Device 同一个来源，避免两处算法漂移）。 */
    private val deviceIdentity: com.mobileagent.data.remote.DeviceIdentity,
    /** 协议版本来自云端（legal_docs）；未部署/断网时回退到内置短版。 */
    private val legal: com.mobileagent.data.legal.LegalRepository,
    /**
     * 云端下发内容（提示词/预设/文案）。退出登录时必须一起清掉 ——
     * 否则"登录一次、断网终身可用"，封禁与退款都收不回内容授权（安全整改 P0-S4）。
     */
    private val contentSync: ContentSyncRepository,
) {

    companion object {
        /** 旧服务端硬编码的协议版本：新服务端已改为接受任意非空版本，这里只作兼容回退。 */
        const val AGREEMENT_VERSION = com.mobileagent.data.legal.LegalVersionFallback.LEGACY

        private const val PREFS_NAME = "kai_account"
        private const val KEY_TOKEN = "token"
        private const val KEY_EMAIL = "email"
        private const val KEY_USER_ID = "user_id"
        private const val KEY_SEEN_ANN = "seen_announcements"
        private const val KEY_AGREED_VERSION = "agreed_version"
        private const val TOKEN_AAD = "kai_account_token"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 当前账号邮箱的可观察事实源（2026-11-10 真机 bug：切换账号后「我的」仍显示旧邮箱）。
     *
     * 旧实现只在设置页 ViewModel 初始化时读一次 `email()`，账号切换后没有任何通知渠道，
     * 于是头像（走资料流）换了、邮箱（走一次性快照）没换，下拉刷新也不刷新它。
     * 这里把邮箱做成 StateFlow，登录/退出都更新，界面订阅即可。
     */
    private val _accountEmail = MutableStateFlow(prefs.getString(KEY_EMAIL, "").orEmpty())
    val accountEmail: StateFlow<String> = _accountEmail.asStateFlow()

    /** 并发续期去重：心跳/云同步/内容同步同时撞 401 时只换一次 token。 */
    private val refreshMutex = Mutex()

    /** 设备上报等"登录后顺手做"的事走应用级作用域：登录页退出后也把它跑完。 */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 本地是否有登录态（不做联网校验——校验交给下一次真实请求）。 */
    fun hasToken(): Boolean = !prefs.getString(KEY_TOKEN, null).isNullOrBlank()

    /**
     * 当前生效的 token（解密后），无则 null。
     * 用途：心跳发现 token 失效时，回调方要**比对"失效的 token 是否仍是当前 token"**——
     * 否则旧会话的失效信号可能把刚重新登录的新会话误踢下线（真机踩过）。
     */
    fun currentTokenOrNull(): String? {
        val blob = prefs.getString(KEY_TOKEN, null) ?: return null
        return keystore.decrypt(blob, TOKEN_AAD)
    }

    /** 当前账号邮箱（未登录为空串）。 */
    fun email(): String = prefs.getString(KEY_EMAIL, "").orEmpty()

    /** 当前账号在服务端的 users 记录 id（旧登录态可能为空，首次资料同步时会从 /me 补上）。 */
    fun userId(): String = prefs.getString(KEY_USER_ID, "").orEmpty()

    fun setUserId(id: String) {
        if (id.isNotBlank()) prefs.edit().putString(KEY_USER_ID, id).apply()
    }

    /** 供资料/媒体等模块取当前 token（解密失败/未登录返回 null）。 */
    fun authTokenOrNull(): String? = currentTokenOrNull()

    /** 云端协议的当前版本；拉不到就用内置短版版本（保证登录不被卡住）。 */
    private suspend fun cloudAgreementVersion(forceRefresh: Boolean = false): String = runCatching {
        legal.load(com.mobileagent.data.legal.LegalKind.USER_AGREEMENT, forceRefresh = forceRefresh).version
    }.getOrDefault(AGREEMENT_VERSION)

    /**
     * 登录（带协议同意）。
     *
     * 服务端可能记录两种版本写法（`v1-2026-10-17` / `2026-10-17`），精确比较会把用户
     * 锁在登录页外（用户截图报的 bug）。这里用 [AgreementVersions] 生成等价候选逐个重试，
     * 命中哪个就用哪个记录到本地。
     */
    suspend fun login(email: String, password: String, acceptedAgreement: Boolean = false): Result<Unit> {
        val (result, usedVersion) = loginWithConsent(email.trim(), password, acceptedAgreement)
        return result.map {
            saveSession(it)
            if (acceptedAgreement && usedVersion.isNotBlank()) {
                prefs.edit().putString(KEY_AGREED_VERSION, usedVersion).apply()
            }
        }
    }

    /** 依次尝试协议版本候选；返回 (登录结果, 最终使用的版本)。 */
    private suspend fun loginWithConsent(
        email: String,
        password: String,
        acceptedAgreement: Boolean,
    ): Pair<Result<KaiAccountClient.Session>, String> {
        if (!acceptedAgreement) return client.login(email, password, null) to ""
        val base = cloudAgreementVersion(forceRefresh = true)
        var last: Result<KaiAccountClient.Session>? = null
        for (version in AgreementVersions.variants(base)) {
            val r = client.login(email, password, version)
            if (r.isSuccess) return r to version
            last = r
            // 非协议类错误（密码错/网络）不重试，避免无效请求
            if (!com.mobileagent.data.legal.LegalVersionFallback.shouldRetryLegacy(r.exceptionOrNull())) break
        }
        return (last ?: client.login(email, password, base)) to base
    }

    /**
     * 注册（服务端要求协议同意）→ 成功后自动登录（用户不用再输一遍密码）。
     * @param turnstileToken Turnstile 令牌（服务端开关未开时可为 null）
     */
    suspend fun register(
        email: String,
        password: String,
        turnstileToken: String? = null,
    ): Result<Unit> {
        val clean = email.trim()
        val cloudVersion = cloudAgreementVersion()
        var usedVersion = cloudVersion
        var result = client.register(clean, password, cloudVersion, turnstileToken)
        if (result.isFailure &&
            com.mobileagent.data.legal.LegalVersionFallback.shouldRetryLegacy(result.exceptionOrNull())
        ) {
            usedVersion = AGREEMENT_VERSION
            result = client.register(clean, password, AGREEMENT_VERSION, turnstileToken)
        }
        result.getOrElse { return Result.failure(it) }
        // 注册成功后自动登录也必须显式带协议同意：服务端登录钩子会校验版本，
        // 不带版本会被 403 agreement_required（"注册完又说要阅读协议"的根因之一）。
        val (loginResult, loginVersion) = loginWithConsent(clean, password, acceptedAgreement = true)
        val finalVersion = loginVersion.ifBlank { usedVersion }
        return loginResult.map {
            saveSession(it)
            prefs.edit().putString(KEY_AGREED_VERSION, finalVersion).apply()
        }
    }

    /** 退出登录：清掉本地登录态 + 云端下发内容（本机对话/技能等用户数据不动）。 */
    fun logout() {
        prefs.edit().clear().apply()
        _accountEmail.value = ""
        // 安全整改 P0-S4：提示词/预设属于"授权内容"，账号没了就该失效
        runCatching { contentSync.clearCloudContent() }
    }

    /** 登录成功后上报设备（管理面板能看到"谁在用"、device_limit 才生效）；失败静默。 */
    fun registerDeviceInBackground() {
        val id = deviceId()
        if (id.isBlank()) return
        // 带上 token：服务端会把它绑定到当前账号（不带 token 只是匿名上报，管理台看不到归属）。
        val authToken = token()
        background.launch {
            runCatching {
                client.registerDevice(
                    deviceId = id,
                    model = Build.MODEL.orEmpty(),
                    vendor = Build.MANUFACTURER.orEmpty(),
                    osVersion = "Android ${Build.VERSION.RELEASE}",
                    appVersion = BuildConfig.VERSION_NAME,
                    token = authToken,
                )
            }
        }
    }

    /**
     * App 冷启动上报一次（管理台"在线状态 / 启动次数"）。
     * 未登录 / 失败都静默——统计不能影响正常使用。
     */
    fun reportLaunchInBackground() {
        val authToken = token() ?: return
        background.launch {
            runCatching { client.reportActivity(authToken, launch = true) }
        }
    }

    /**
     * 上报一条 native 崩溃（P0 原生崩溃专项，2026-10-30）。
     *
     * @return true = 服务端已收下（调用方据此标记"已上报"）；未登录/网络失败/服务端
     *         尚未部署 `crash_reports` 集合 → false，调用方保留本地文件下次再试。
     * 语义刻意做成"布尔"而不是 Result：崩溃上报不该把异常/差异文案带到 UI 层。
     */
    suspend fun reportNativeCrash(payloadJson: String): Boolean {
        val live = token() ?: return false
        if (payloadJson.isBlank()) return false
        return client.createCrashReport(live, payloadJson).isSuccess
    }

    /**
     * 续期 token（并发去重）。只在"服务端明确 401"后调用——不要每轮心跳都续，
     * 那会让每个用户每分钟多一次写请求。
     * @return 新 token；失败（网络/账号被删/被封禁）返回 null，调用方按失效处理。
     */
    suspend fun refreshSession(): String? = refreshMutex.withLock {
        val stale = token() ?: return@withLock null
        val refreshed = client.refreshSession(stale)
        val fresh = refreshed.getOrNull()
        if (fresh == null) {
            // 封禁不是"登录过期"：把 Banned 往上抛，让账号守护弹封禁提示而不是静默登出。
            (refreshed.exceptionOrNull() as? KaiAccountClient.Banned)?.let { throw it }
            return@withLock null
        }
        saveSession(
            KaiAccountClient.Session(
                fresh.token,
                fresh.email.ifBlank { email() },
                fresh.userId.ifBlank { userId() },
            ),
        )
        fresh.token
    }

    /** 修改密码（成功返回；服务端会使旧密码失效，登录态是否保留由调用方决定）。 */
    suspend fun changePassword(oldPassword: String, newPassword: String): Result<Unit> {
        val live = token() ?: return Result.failure(KaiAccountClient.Unauthorized())
        return client.changePassword(live, oldPassword, newPassword)
    }

    /**
     * 退出所有设备（P0-3）：服务端轮换 tokenKey → 所有已登录设备的 token 全部失效；
     * 成功后本机也清登录态（旧 token 已经没有用了）。
     */
    suspend fun logoutAllDevices(): Result<Unit> {
        val live = token() ?: return Result.failure(KaiAccountClient.Unauthorized())
        val result = client.logoutAll(live)
        if (result.isSuccess) logout()
        return result
    }

    // ---------- 账号心跳（封禁状态 / 公告 / 内容版本） ----------

    /**
     * 拉一次账号状态。返回 null 表示**网络/服务不可用**（调用方应忽略、保持现状）；
     * `Unauthorized` 异常表示 token 失效（调用方应回登录页）。
     */
    suspend fun fetchMe(): KaiAccountClient.MeInfo? {
        val token = token() ?: throw KaiAccountClient.Unauthorized()
        val first = client.me(token)
        first.getOrNull()?.let { return it }
        val error = first.exceptionOrNull()
        // 设备未绑定（服务端严格模式）：本机 token 不是这台设备的 → 回登录页重新绑定。
        // 登录流程会调用 devices/register 把当前设备挂到账号下，用户不需要理解"绑定"概念。
        if (error is KaiAccountClient.DeviceNotBound) {
            throw KaiAccountClient.Unauthorized()
        }
        // 被封禁：直接上抛 Banned，让账号守护弹"账户已被封禁"，不要走登出逻辑。
        if (error is KaiAccountClient.Banned) {
            throw error
        }
        if (error is KaiAccountClient.Unauthorized) {
            // token 到期：先续一次再重试；续期也失败才算真失效（被删号/被封禁）
            val fresh = refreshSession() ?: throw error
            return client.me(fresh).getOrElse { t ->
                if (t is KaiAccountClient.Unauthorized || t is KaiAccountClient.Banned ||
                    t is KaiAccountClient.DeviceNotRegistered ||
                    t is KaiAccountClient.DeviceNotAttested ||
                    t is KaiAccountClient.DeviceRestricted
                ) {
                    throw t
                }
                null // 网络类失败：静默（心跳失败不该打扰用户）
            }
        }
        // 2026-11-03：设备注册/attestation 类错误必须上抛，启动门禁才能给出
        // “未通过官方校验 / 设备注册中”的可操作提示，而不是误报网络失败。
        if (error is KaiAccountClient.DeviceNotRegistered ||
            error is KaiAccountClient.DeviceNotAttested ||
            error is KaiAccountClient.DeviceRestricted
        ) {
            throw error
        }
        return null
    }

    /** 是否已经看过这条公告（避免重复弹）。 */
    fun hasSeenAnnouncement(id: String): Boolean =
        prefs.getStringSet(KEY_SEEN_ANN, emptySet()).orEmpty().contains(id)

    /** 标记公告已看（最多保留 100 条 id，防无限增长）。 */
    fun markAnnouncementSeen(id: String) {
        val cur = prefs.getStringSet(KEY_SEEN_ANN, emptySet()).orEmpty().toMutableSet()
        cur.add(id)
        val trimmed = if (cur.size > 100) cur.toList().takeLast(100).toSet() else cur
        prefs.edit().putStringSet(KEY_SEEN_ANN, trimmed).apply()
    }

    // ---------- 内部 ----------

    /** 取出生效 token（解密；解密失败返回 null，视同未登录）。 */
    private fun token(): String? {
        val blob = prefs.getString(KEY_TOKEN, null) ?: return null
        return keystore.decrypt(blob, TOKEN_AAD)
    }

    private fun saveSession(session: KaiAccountClient.Session) {
        val editor = prefs.edit()
            .putString(KEY_TOKEN, keystore.encrypt(session.token, TOKEN_AAD))
            .putString(KEY_EMAIL, session.email)
        if (session.userId.isNotBlank()) editor.putString(KEY_USER_ID, session.userId)
        editor.apply()
        _accountEmail.value = session.email
    }

    private fun deviceId(): String = deviceIdentity.id
}


