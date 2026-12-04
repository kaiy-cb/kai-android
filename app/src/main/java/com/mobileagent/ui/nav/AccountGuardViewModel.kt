package com.mobileagent.ui.nav

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.repo.KaiAccountRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 账号守护（进主界面后常驻）：心跳拉封禁状态与公告。
 *
 * - **封禁**：后台封禁 → 最迟一个心跳周期（60 秒）内弹全屏提示"账户已被封禁，禁止使用"，
 *   只剩"退出登录"按钮；业务接口在服务端也全部 403，双保险。
 * - **公告**：没看过的最新一条弹一次（本地记 id）；点"知道了"消失。
 * - token 失效（401，如账号被删）→ 发"被动登出"信号，AppNav 收下后清登录态回登录页。
 *
 * 心跳失败（断网/服务器不可达）静默忽略——绝不因网络问题打扰用户。
 *
 * 生命周期注记（真机踩坑）：本 ViewModel 挂在 Activity 作用域，退出登录**不会**销毁它，
 * 心跳循环会跨越"登出期/重新登录期"继续跑。因此：
 * 1. 没有 token 时直接跳过（不把"登出期"浪费成一次假 401 告警）；
 * 2. 被动登出信号**携带失效的那个 token**，消费方比对"是否仍是当前 token"——
 *    旧信号对刚登录的新会话自动作废（否则新登录会被旧信号立刻踢回登录页）；
 * 3. start() 幂等：同一账号下 Activity/Compose 重建不清状态（否则封禁弹窗会闪没、强制同步重跑）；
 *    只有「首次进入」或「换了账号」才清残留状态——防跨账号弹错窗。
 */
@HiltViewModel
class AccountGuardViewModel @Inject constructor(
    private val account: KaiAccountRepository,
    private val contentSync: com.mobileagent.data.repo.ContentSyncRepository,
    private val cloudSync: com.mobileagent.data.repo.CloudSyncRepository,
    private val bannedSignal: com.mobileagent.data.remote.BannedSignal,
    /** 商业化权益：快照只有 5 分钟 TTL，跟着心跳续期，避免用户点功能时才现拉。 */
    private val entitlements: com.mobileagent.data.repo.EntitlementRepository,
    /** 设备签名：登录后登记一次，之后受保护请求必须带签名。 */
    private val requestSigner: com.mobileagent.security.RequestSigner,
    private val deviceIdentity: com.mobileagent.data.remote.DeviceIdentity,
    private val kaiClient: com.mobileagent.data.remote.KaiAccountClient,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
) : ViewModel() {

    init {
        // 任意云端请求撞到 403 banned → 立刻弹窗，不再等下一次心跳。
        viewModelScope.launch {
            bannedSignal.events.collect { _state.update { it.copy(banned = true) } }
        }
    }

    data class UiState(
        val banned: Boolean = false,
        /** 待展示的公告（未看过的第一条）。 */
        val announcement: KaiAccountClient.Announcement? = null,
        /** 被动登出信号：携带失效的那个 token（消费方比对当前 token 后再处理）。 */
        val forceLogoutToken: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    /** 待展示队列（多条未读公告依次弹，而不是挤在一起）。 */
    private var pending: List<KaiAccountClient.Announcement> = emptyList()

    /** 心跳循环是否已启动（`@Volatile`：start() 会被 Compose/Activity 重建反复调用）。 */
    @Volatile
    private var started = false

    /**
     * 上一次 start() 时的账号身份（邮箱）。
     *
     * ViewModel 挂在 Activity 作用域，退出登录不会销毁它：换账号后必须清残留状态，
     * 否则新账号会看到上一个账号的封禁弹窗/公告。同一账号重建则要保留状态。
     */
    @Volatile
    private var startedForAccount: String? = null

    /**
     * 本次是否已经触发过"启动强制同步"：首次进入/换账号时重置 → 重新登录（换账号）会再拉一轮；
     * 同一账号的 Activity/Compose 重建不再重置（否则每次重建都强制全量同步一遍）。
     */
    private var launchSyncRequested = false

    /**
     * 进入主界面时调用（幂等）：清残留 → 首跳立即执行；后续每 60 秒一跳。
     *
     * 幂等的原因：`AppNav` 用 `LaunchedEffect(Unit)` 调它，Activity/Compose 重建会重跑。
     * 以前每次都 `_state.value = UiState()`，表现是「封禁弹窗先闪没 + 强制同步重跑一遍」。
     * 现在同一账号重建只补一次心跳（仍会重新检查封禁/公告，但不清 UI 状态）；
     * 首次进入或换了账号才清残留信号。
     */
    fun start() {
        val accountKey = account.email()
        if (started && accountKey == startedForAccount) {
            // Activity/Compose 重建：不清状态、不重置强制同步记录，只补一次立即心跳
            viewModelScope.launch { tick() }
            return
        }
        // 首次进入 / 换账号：清掉上一次会话的残留信号（封禁弹窗/公告/被动登出）——绝不能跨账号重放
        _state.value = UiState()
        pending = emptyList()
        launchSyncRequested = false
        startedForAccount = accountKey
        if (started) {
            // 循环还在跑（Activity 作用域存活）：换账号后补一次立即心跳，
            // 让新登录的账号马上拿到公告/封禁状态，而不是等下一个 60 秒周期
            viewModelScope.launch { tick() }
            return
        }
        started = true
        viewModelScope.launch {
            while (isActive) {
                tick()
                delay(HEARTBEAT_MS)
            }
        }
    }

    /** 消费"被动登出"信号（一次性；处理完即复位，防重放）。 */
    fun consumeForceLogout() = _state.update { it.copy(forceLogoutToken = null) }

    /**
     * 立即做一次心跳（App 回到前台时调用）：封禁状态不必再等满 60 秒。
     * 与定时循环可能并发，但 tick() 只是拉 /me + 更新状态，重复一次无副作用。
     */
    fun pollNow() {
        viewModelScope.launch { tick() }
    }

    /** 公告弹窗点"知道了"：标记已读并展示下一条（若有）。 */
    fun dismissAnnouncement() {
        val cur = _state.value.announcement ?: return
        account.markAnnouncementSeen(cur.id)
        pending = pending.drop(1)
        _state.update { it.copy(announcement = pending.firstOrNull()) }
    }

    /** 上一次心跳使用的 token：换账号/登出时据此清空权益缓存（见 [tick]）。 */
    @Volatile
    private var lastEntitlementToken: String? = null

    /** H8：完整性自检每进程只上报一次（失败/成功都上报，避免反复扫 /proc 影响性能）。 */
    @Volatile
    private var integrityReported: Boolean = false

    /** P0-2：硬件公钥每进程只注册一次（服务端已有相同公钥会幂等成功）。 */
    @Volatile
    private var hardwareKeyRegistered: Boolean = false

    /** P0-1：设备注册防并发（心跳/页面重建可能同时发现“未注册”）。 */
    @Volatile
    private var deviceRegistering: Boolean = false

    private suspend fun tick() {
        // 没有 token（未登录/已登出）：不发请求、不产生任何信号。
        // 2026-10-28 会员体系：登出时顺手清空权益/会员缓存，避免本进程内下一个登录的
        // 免费账号"继承"上一个会员的专家档解锁（EntitlementRepository.clear）。
        val token = account.currentTokenOrNull()
        if (token == null) {
            if (lastEntitlementToken != null) {
                entitlements.clear()
                com.mobileagent.security.EntitlementTokenStore.clear()
                lastEntitlementToken = null
            }
            return
        }
        // 换账号/重新登录（token 变了）：先清本进程内的旧权益与会员状态，再按新账号拉取。
        // 不清的话旧快照还有 5 分钟新鲜期，新账号会短暂看到上一个账号的会员/专家档状态。
        if (lastEntitlementToken != null && lastEntitlementToken != token) {
            entitlements.clear()
        }
        lastEntitlementToken = token

        // 2026-11-01 修：设备凭据是“按账号绑定”的。同一个 App 换账号登录时，
        // 不能继续用上一个账号的 device_id/secret（服务端会 403 device_not_registered），
        // 必须先清空再按当前账号重新注册/attestation。
        val currentAccountId = account.userId().ifBlank { account.email() }
        val boundAccount = requestSigner.boundAccountId()
        if (requestSigner.isRegistered() && currentAccountId.isNotBlank() &&
            boundAccount.isNotBlank() && boundAccount != currentAccountId
        ) {
            requestSigner.clearCredentials()
            com.mobileagent.security.EntitlementTokenStore.clear()
        }

        // 设备签名密钥登记（2026-10-27）：只做一次。
        // 登记后服务端会要求这台设备的所有 /content /sync /ent 请求带 HMAC 签名；
        // 失败不阻塞心跳，下次再试（服务端对未登记设备仍走 token 鉴权）。
        if (!requestSigner.isRegistered() && !deviceRegistering) {
            deviceRegistering = true
            runCatching {
                kaiClient.registerDevice(token)
                    .onSuccess {
                        requestSigner.installServerCredentials(it.deviceId, it.deviceSecret, currentAccountId)
                    }
            }
            deviceRegistering = false
        }

        // P0-1（第三版）：设备注册后、任何 content/ent 请求前，先做服务端可验证 attestation。
        // native 读真实 base.apk 算 SHA-256 并签名；服务端校验 APK 白名单后才置 attested。
        // 失败不闪退；强制模式下业务接口会 403 device_not_attested（这是安全行为）。
        if (requestSigner.isRegistered() && !requestSigner.isAttested()) {
            runCatching {
                val challenge = kaiClient.fetchAttestChallenge(token).getOrNull()
                val secret = requestSigner.secretOrNull()
                val proof = if (!challenge.isNullOrBlank() && !secret.isNullOrBlank()) {
                    com.mobileagent.security.KaiNative.attest(appContext, secret, challenge)
                } else {
                    null
                }
                if (!challenge.isNullOrBlank() && !proof.isNullOrBlank()) {
                    kaiClient.verifyAttestation(token, challenge, proof)
                        .onSuccess { requestSigner.markAttested() }
                }
            }
        }

        // P0-2：attestation 通过后把 Android Keystore 硬件公钥注册到服务端。
        // 之后登录/续期/敏感接口都要求硬件私钥签名；重签包拿不到原私钥 → 过不去。
        if (requestSigner.isRegistered() && requestSigner.isAttested() && !hardwareKeyRegistered) {
            val pubkey = runCatching { requestSigner.hardwarePublicKeyHex() }.getOrNull()
            if (!pubkey.isNullOrBlank()) {
                runCatching {
                    kaiClient.registerHardwareKey(token, pubkey).onSuccess { ok ->
                        if (ok) hardwareKeyRegistered = true
                    }
                }
            }
        }

        // H10（2026-11-01）：刷新短期权益 token（服务端签发，10 分钟）。
        // P1-1：会员端点现在要求该 token，所以必须排在任何 content/ent 请求之前。
        if (com.mobileagent.security.EntitlementTokenStore.needsRefresh()) {
            runCatching {
                kaiClient.fetchEntToken(token).onSuccess {
                    com.mobileagent.security.EntitlementTokenStore.update(it.token, it.expEpochSec)
                }
            }
        }

        // 云端资产：Frida 脚本模板（从 APK 迁出的高价值知识）。只在还没拿到时拉。
        if (com.mobileagent.frida.FridaTemplates.scriptCount() == 0) {
            runCatching {
                kaiClient.fetchFridaTemplates(token)
                    .onSuccess { map ->
                        com.mobileagent.frida.FridaTemplates.installScripts(map)
                        android.util.Log.i("KAI_ENT", "frida templates loaded=" + map.size)
                    }
                    .onFailure { t ->
                        android.util.Log.w("KAI_ENT", "frida templates failed: " + (t.message ?: t.javaClass.simpleName))
                    }
            }
        }

        // 权益快照续期（2026-10-27）：TTL 5 分钟，心跳 60 秒，快过期就刷。
        // 失败不打断心跳 —— 快照会自然过期，付费功能随之拒绝（这是产品要求的"不降级"）。
        // 2026-10-28 会员体系：会员状态与快照一起续期，且**必须排在 contentSync 之前**——
        // ContentSync 依据会员状态决定要不要拉 pro 内容包；晚一拍的话会员首登/续费后
        // 专家档 UI 已解锁、pro 内容却要再等 60 秒。
        runCatching {
            val snap = entitlements.snapshot.value
            if (snap == null || !snap.isFresh()) entitlements.refresh()
            if (!entitlements.isMembershipFresh()) entitlements.refreshMembership()
        }

        // H8（2026-11-01）：启动后做一次多源完整性自检并上报服务端（只上报布尔/哈希）。
        // 不闪退、不阻止使用：服务端记录后可用于风控降级（避免误伤 root/开发用户）。
        if (!integrityReported) {
            integrityReported = true
            runCatching {
                val result = com.mobileagent.security.IntegrityGuard.check(appContext)
                kaiClient.reportIntegrity(token, result, com.mobileagent.BuildConfig.VERSION_NAME)
            }
        }

        val info = try {
            account.fetchMe()
        } catch (t: KaiAccountClient.Banned) {
            // 封禁：弹全屏「账户已被封禁」，不要当成登录过期踢回登录页。
            _state.update { it.copy(banned = true) }
            return
        } catch (t: KaiAccountClient.DeviceNotRegistered) {
            // 设备注册还没完成（刚登录的短窗口）：等下一次心跳，不把用户踢回登录页。
            return
        } catch (t: KaiAccountClient.DeviceNotAttested) {
            // 当前安装包未通过官方校验：给云端门禁展示可操作提示，心跳静默。
            return
        } catch (t: KaiAccountClient.DeviceRestricted) {
            return
        } catch (t: KaiAccountClient.Unauthorized) {
            // 信号带上失效的 token：若用户此后重新登录（token 已换新），
            // 消费方比对不上就会忽略这个旧信号
            _state.update { it.copy(forceLogoutToken = token) }
            return
        } ?: return // 网络失败：静默忽略

        _state.update { it.copy(banned = info.banned) }
        if (info.banned) return // 封禁态不下发公告

        // 云端内容（技能包 / 提示词 / MCP 预设）：版本变了才真的下载；
        // 失败静默（本地现有内容照常用），下个心跳自动重试。
        // token 可能刚被心跳续期过 → 重新取当前值；再撞 401 就续期重试一次。
        val liveToken = account.currentTokenOrNull() ?: return
        runCatching {
            try {
                contentSync.syncIfNeeded(liveToken, info.content)
            } catch (u: KaiAccountClient.Unauthorized) {
                val fresh = account.refreshSession() ?: throw u
                contentSync.syncIfNeeded(fresh, info.content)
            }
        }

        // 用户数据云同步（三期）：
        // - 本次进入主界面/刚登录 → 强制拉一轮（换机/重装后马上恢复云端数据）；
        // - 之后的心跳 → 15 分钟防抖。
        // 放到独立协程，不让大文件同步拖慢心跳（封禁/公告的感知速度优先）。
        if (!launchSyncRequested) {
            launchSyncRequested = true
            viewModelScope.launch { runCatching { cloudSync.syncOnLaunch() } }
        } else {
            viewModelScope.launch { runCatching { cloudSync.autoSyncIfDue() } }
        }

        // 只在下一条还没开始展示时，拉一次"没看过的最新公告"（服务端已按时间倒序）
        if (_state.value.announcement == null) {
            val fresh = info.announcements.filter {
                !account.hasSeenAnnouncement(it.id) &&
                    !AnnouncementPolicy.isStaleVersionNotice(
                        it.title,
                        it.body,
                        com.mobileagent.BuildConfig.VERSION_NAME,
                    )
            }
            if (fresh.isNotEmpty()) {
                pending = fresh
                _state.update { it.copy(announcement = fresh.first()) }
            }
        }
    }

    companion object {
        /**
         * 心跳周期：60 秒。
         *
         * 曾经降到 20s 追求封禁感知，但线上 PocketBase JSVM 单线程被心跳占满（CPU 98%），
         * 反而拖慢登录/封禁。封禁感知不依赖这个周期：
         * - 任意云端请求 403 banned → BannedSignal 立即弹窗；
         * - App 回前台立即 pollNow()；
         * - 心跳 60s 只是兜底。
         * 后续如有轻量 /me?light=1（只查 banned），可再降到 20s。
         */
        const val HEARTBEAT_MS = 60_000L
    }
}
