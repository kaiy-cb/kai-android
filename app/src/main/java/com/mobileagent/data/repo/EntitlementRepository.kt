package com.mobileagent.data.repo

import com.mobileagent.data.remote.KaiAccountClient
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 商业化权益（客户端侧）。
 *
 * ## 一句话立场
 *
 * **这个类不负责"允许/拒绝"，它只负责"提前告诉你结果"。**
 * 真正的授权判定永远在服务端（`/api/kai/ent/…` + 每个付费接口内部再判一次）。
 * 这里做的所有缓存，目的都是别让用户点了按钮才看到"需要升级"。
 * 就算有人把它改成永远 `ok=true`，服务端也不会多给一个字节。
 *
 * ## 为什么强依赖云端、不做降级（产品明确要求）
 *
 * - 快照带 TTL（服务端下发，默认 300 秒）。**过期即视为不可用**，不拿旧数据续命；
 * - 拉取失败（断网/服务端 5xx/未登录）→ 所有受管功能一律 `offline`，即拒绝；
 * - 这是"付费授权"的必然取舍：能离线续用的授权等于没有授权。
 *
 * ## 失败原因要保持可执行
 *
 * `plan_required` → 引导升级；`quota_exceeded` → 提示明天再来/升级；
 * `disabled` → "该功能维护中"；`revoked` → "此功能已被停用"；
 * `offline` → "需要联网校验授权"。
 */
@Singleton
class EntitlementRepository @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
    private val client: com.mobileagent.data.remote.KaiAccountClient,
    private val account: KaiAccountRepository,
) {

    private val cachePrefs = context.getSharedPreferences("kai_ent_cache", android.content.Context.MODE_PRIVATE)
    /** 冷启动时先用了本地缓存的会员/快照：需要后台补一次网络刷新（见 MembershipViewModel.refreshIfUnknown）。 */
    @Volatile
    private var cachedMembershipPending = false
    @Volatile
    private var cachedSnapshotPending = false

    init {
        // 2026-11-04 用户反馈：打开软件后快速新建话题，会偶发"专家/自动档上锁、子代理不可用"，
        // 过一会才恢复——根因是会员/权益只在内存里，冷启动要等网络。这里先摆上次缓存，
        // 保证第一帧就有解锁状态；随后台刷新覆盖（真伪仍由服务端判定）。
        val now = System.currentTimeMillis()
        runCatching {
            MembershipCacheCodec.decode(cachePrefs.getString(KEY_MEMBERSHIP, null), now)?.let { (info, _) ->
                _membership.value = info
                membershipFetchedAt = now
                cachedMembershipPending = true
            }
            EntitlementSnapshotCodec.decode(cachePrefs.getString(KEY_SNAPSHOT, null), now)?.let { snapshot ->
                _snapshot.value = snapshot
                cachedSnapshotPending = true
            }
        }
    }

    /** 冷启动用了缓存 → 调用方应尽快补一次刷新（成功或失败后都不再重复自动触发）。 */
    fun cachedStateNeedsRefresh(): Boolean = cachedMembershipPending || cachedSnapshotPending

    /**
     * 是否"已知"会员/权益状态（内存或冷启动缓存）。
     *
     * 2026-11-04：完全未知时（首次启动且网络未回）运行时不要静默把自动/专家降成标准——
     * 那会让模型回答"当前标准档、开不了子代理"。真伪仍由服务端付费接口把关。
     */
    fun hasKnownState(): Boolean = _membership.value != null || _snapshot.value != null

    /** 单个功能的判定结果。 */
    data class Verdict(
        val ok: Boolean,
        val reason: String,
        val quotaLeft: Int = -1,
        val quotaLimit: Int = 0,
    ) {
        /** 给用户看的一句话（不暴露内部代号）。 */
        fun userMessage(featureLabel: String? = null): String {
            val who = featureLabel ?: "这个功能"
            return when (reason) {
                "plan_required" -> "$who 需要升级套餐后使用。"
                "quota_exceeded" -> "$who 今天的次数已用完，明天恢复；升级套餐可解除限制。"
                "disabled" -> "$who 正在维护，暂时不可用。"
                "revoked" -> "$who 已被停用，如有疑问请联系客服。"
                "expired" -> "$who 的授权已到期。"
                "offline" -> "需要联网校验授权后才能使用 $who。"
                "unauthenticated" -> "请先登录后再使用 $who。"
                "stale" -> "授权信息已过期，正在重新校验…"
                else -> "$who 当前不可用。"
            }
        }
    }

    /** 快照（UI 观察用）。 */
    data class Snapshot(
        val plan: String,
        val planExpires: String,
        val features: Map<String, com.mobileagent.data.remote.KaiAccountClient.EntFeature>,
        val fetchedAtMs: Long,
        val ttlMs: Long,
    ) {
        fun isFresh(now: Long = System.currentTimeMillis()): Boolean =
            now - fetchedAtMs < ttlMs && ttlMs > 0
    }

    private val _snapshot = MutableStateFlow<Snapshot?>(null)
    val snapshot: StateFlow<Snapshot?> = _snapshot.asStateFlow()

    // ---------- 会员状态（2026-10-28 会员体系） ----------

    /**
     * 会员状态（plan/到期/卡网/权益列表）。
     *
     * 与 [snapshot] 同口径：失败保留旧值，但**按新鲜期判定**（旧的会自然过期失效）。
     * 独立于 snapshot 拉取：会员页需要卡网配置，而权益快照只有功能点。
     */
    private val _membership = MutableStateFlow<KaiAccountClient.MembershipInfo?>(null)
    val membership: StateFlow<KaiAccountClient.MembershipInfo?> = _membership.asStateFlow()

    /** 会员状态的上次成功拉取时间（新鲜期判定用）；0 = 从没拉到过。 */
    @Volatile
    private var membershipFetchedAt: Long = 0L

    @Volatile
    private var membershipRefreshing = false

    /** 最近一次拉取失败的原因（UI 可提示"网络异常，授权待校验"）。 */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile
    private var refreshing = false

    /** 拉取快照。失败时保留旧快照（它会自然过期），并把错误暴露给 UI。 */
    suspend fun refresh(): Result<Unit> {
        if (refreshing) return Result.success(Unit)
        refreshing = true
        try {
            val token = account.currentTokenOrNull().orEmpty()
            if (token.isBlank()) {
                _lastError.value = "unauthenticated"
                return Result.failure(IllegalStateException("not logged in"))
            }
            val result = client.fetchEntitlementSnapshot(token)
            return result.fold(
                onSuccess = { s ->
                    _snapshot.value = Snapshot(
                        plan = s.plan,
                        planExpires = s.planExpires,
                        features = s.features,
                        fetchedAtMs = System.currentTimeMillis(),
                        // 服务端要求 5 分钟；本地再留一点余量，避免"刚好过期"的边界抖动。
                        // 2026-10-31 审计：旧式 (- 30_000L) 在服务端 ttl≤30s 时会把 ttlMs 算成 0
                        // → isFresh 永远 false → 专家档/子代理永久被锁（付费用户直接变砖）。
                        // 余量按 ttl 的 1/6 取，且至少保留 5 秒新鲜期。
                        ttlMs = MembershipRules.effectiveSnapshotTtlMs(s.ttlSeconds),
                    )
                    cachedSnapshotPending = false
                    runCatching {
                        cachePrefs.edit().putString(
                            KEY_SNAPSHOT,
                            EntitlementSnapshotCodec.encode(_snapshot.value!!),
                        ).apply()
                    }
                    _lastError.value = null
                    android.util.Log.i(
                        "KAI_ENT",
                        "snapshot ok plan=" + s.plan + " features=" + s.features.size +
                            " okCount=" + s.features.count { it.value.ok },
                    )
                    Result.success(Unit)
                },
                onFailure = { t ->
                    _lastError.value = t.message ?: "network"
                    android.util.Log.w("KAI_ENT", "snapshot failed: " + (t.message ?: t.javaClass.simpleName))
                    Result.failure(t)
                },
            )
        } finally {
            refreshing = false
        }
    }

    /**
     * 判定一个功能。
     *
     * **不挂起、不做网络请求**：只用当前快照。快照不存在/已过期 → 直接拒绝（`offline`/`stale`），
     * 因为"拿旧授权继续用"正是破解者最想要的行为。
     *
     * 需要"服务端此刻真的放行吗"的地方（真正执行付费动作前），用 [verifyRemote]。
     */
    fun check(feature: String): Verdict {
        if (account.currentTokenOrNull().isNullOrBlank()) return Verdict(false, "unauthenticated")
        val s = _snapshot.value ?: return Verdict(false, "offline")
        if (!s.isFresh()) return Verdict(false, "stale")
        val f = s.features[feature] ?: return Verdict(false, "offline")
        return Verdict(f.ok, f.reason, f.quotaLeft, f.quotaLimit)
    }

    /**
     * 服务端权威校验（会走一次网络）。用于"真正要扣配额/开始执行"的临界点。
     * 网络失败 → 拒绝（不降级）。
     */
    suspend fun verifyRemote(feature: String): Verdict {
        val token = account.currentTokenOrNull().orEmpty()
        if (token.isBlank()) return Verdict(false, "unauthenticated")
        val r = client.checkFeature(token, feature)
        return r.fold(
            onSuccess = { f -> Verdict(f.ok, f.reason, f.quotaLeft, f.quotaLimit) },
            onFailure = { Verdict(false, "offline") },
        )
    }

    // ---------- 会员状态：拉取 / 判定（契约 §2.2） ----------

    /** 会员快照是否在新鲜期内（心跳/UI 用来决定要不要重拉）。 */
    fun isMembershipFresh(now: Long = System.currentTimeMillis()): Boolean =
        MembershipRules.isFresh(membershipFetchedAt, now)

    /**
     * 拉取会员状态（`GET /ent/membership`）。
     *
     * 失败保留旧值（它会按到期时间/TTL 自然失效），错误只写日志与 [lastError]——
     * 会员判定失败必须"拒绝"，不能降级放行。
     */
    suspend fun refreshMembership(): Result<Unit> {
        if (membershipRefreshing) return Result.success(Unit)
        membershipRefreshing = true
        try {
            val token = account.currentTokenOrNull().orEmpty()
            if (token.isBlank()) {
                _lastError.value = "unauthenticated"
                return Result.failure(IllegalStateException("not logged in"))
            }
            return client.fetchMembership(token).fold(
                onSuccess = { info ->
                    _membership.value = info
                    membershipFetchedAt = System.currentTimeMillis()
                    cachedMembershipPending = false
                    runCatching {
                        cachePrefs.edit().putString(
                            KEY_MEMBERSHIP,
                            MembershipCacheCodec.encode(info, membershipFetchedAt),
                        ).apply()
                    }
                    android.util.Log.i(
                        "KAI_MEMBER",
                        "membership ok plan=" + info.plan + " member=" + info.isMember + " freeMode=" + info.freeMode + " freeLabel=" + info.freeModeLabel +
                            " days=" + info.daysLeft,
                    )
                    Result.success(Unit)
                },
                onFailure = { t ->
                    _lastError.value = t.message ?: "network"
                    android.util.Log.w(
                        "KAI_MEMBER",
                        "membership refresh failed: " + (t.message ?: t.javaClass.simpleName),
                    )
                    Result.failure(t)
                },
            )
        } finally {
            membershipRefreshing = false
        }
    }

    /**
     * 核销兑换码：**成功后强制刷新权益快照 + 会员状态**。
     *
     * 为什么要强制刷：兑换改的是服务端 `ent_plan/ent_plan_expires`，本地快照还是旧的；
     * 不刷的话用户兑换成功却还看到专家档上锁（体验事故）。
     */
    suspend fun redeem(code: String): Result<KaiAccountClient.RedeemResult> {
        val cleaned = code.trim()
        if (cleaned.isEmpty()) {
            return Result.failure(IllegalArgumentException("请输入兑换码"))
        }
        val token = account.currentTokenOrNull().orEmpty()
        if (token.isBlank()) {
            return Result.failure(IllegalStateException("请先登录后再兑换"))
        }
        val result = client.redeemMembershipCode(token, cleaned)
        result.onSuccess { r ->
            android.util.Log.i(
                "KAI_MEMBER",
                "redeem ok plan=" + r.plan + " days=" + r.daysLeft + " label=" + r.durationLabel,
            )
            // 强制刷新（不要等下一次心跳）：兑换后 UI 必须立刻变成"会员可用"
            runCatching { refresh() }
            runCatching { refreshMembership() }
        }
        return result
    }

    /**
     * 会员转化漏斗埋点（2026-11-14）。
     *
     * 只上报"页面/按钮事件"，不碰权益判定；未登录直接跳过。失败必须静默：
     * 旧版服务端没有这个接口，不能因为埋点 404 让会员页报错。
     */
    suspend fun trackMembershipEvent(
        event: String,
        source: String,
        meta: Map<String, String> = emptyMap(),
    ) {
        if (event.isBlank()) return
        val token = account.currentTokenOrNull().orEmpty()
        if (token.isBlank()) return
        runCatching {
            client.reportMembershipEvent(
                token = token,
                event = event,
                source = source,
                appVersion = com.mobileagent.BuildConfig.VERSION_NAME,
                platform = "android",
                meta = meta,
            )
        }
    }

    /**
     * 会员此刻是否真的可用（本地体验判定）：
     * 有登录态 + 会员快照新鲜 + 服务端说 is_member + 到期时间在未来。
     *
     * 注意：**这不是授权凭证**，只用于 UI/档位提前置灰；真正卡死靠服务端 pro 内容与权益接口。
     */
    fun isMemberUsable(now: Long = System.currentTimeMillis()): Boolean =
        MembershipRules.isUsable(
            info = _membership.value,
            hasToken = !account.currentTokenOrNull().isNullOrBlank(),
            fetchedAtMs = membershipFetchedAt,
            now = now,
        )

    /**
     * 专家模式/自动模式是否可用：功能点放行 **且** 会员有效。
     *
     * 两个条件缺一不可：
     * - `expert_mode` 权益（服务端 `ent_features`，min_plan=pro）决定"这个功能要不要付费"；
     * - `isMemberUsable()` 防止本地快照被离线旧数据"续命"。
     */
    fun canUseExpertModes(): Boolean =
        // 2026-11-07 用户拍板：除云同步外全部免费 —— 「专家/自动」不再是付费能力，恒可用。
        // 保留函数是为了不扩大改动面；真正的云同步收费判定在 CloudSync/`isCloudSyncEntitled`。
        true

    /**
     * 子代理/并行工具是否可用（契约 §2.5：`multi_agent` 权益 + 专家模式权益）。
     *
     * 向后兼容：`multi_agent` 是独立功能点（min_plan=pro），但老服务端快照里可能还没有这个键——
     * 此时不额外加锁，以 `expert_mode`+会员为准（避免"会员反而被误锁"这种更糟的体验）。
     */
    fun canUseSubagentTools(): Boolean =
        // 2026-11-07 用户拍板：子代理/团队/并行全部免费（只保留「档位」这一能力边界，不是收费）。
        true

    /** 本地预估扣减（让 UI 立刻反映剩余次数；服务端记账才是真相）。 */
    fun noteConsumedLocal(feature: String) {
        val s = _snapshot.value ?: return
        val f = s.features[feature] ?: return
        if (f.quotaLimit <= 0 || f.quotaLeft <= 0) return
        val updated = f.copy(quotaLeft = (f.quotaLeft - 1).coerceAtLeast(0))
        _snapshot.value = s.copy(features = s.features + (feature to updated))
    }


    /** 退出登录/切换账号时必须清空，避免上一个账号的权益被下一个账号"继承"。 */
    fun clear() {
        _snapshot.value = null
        // 会员状态同样是账号资产：不清会让新登录的免费账号"继承"上一个会员的专家档解锁
        _membership.value = null
        membershipFetchedAt = 0L
        _lastError.value = null
        cachedMembershipPending = false
        cachedSnapshotPending = false
        runCatching { cachePrefs.edit().clear().apply() }
    }

    private companion object {
        const val KEY_MEMBERSHIP = "membership"
        const val KEY_SNAPSHOT = "snapshot"
    }
}

