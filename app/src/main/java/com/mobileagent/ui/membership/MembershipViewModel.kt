package com.mobileagent.ui.membership

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.repo.EntitlementRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 会员状态 ViewModel（契约 §3，客户端 UI 侧）。
 *
 * 职责只有三件事：
 * 1. 观察核心层 [EntitlementRepository.membership]，映射成页面用的 [MembershipView]（不暴露 data 类型）；
 * 2. 进入会员页/点刷新时 `refreshMembership()`；
 * 3. 兑换码提交 `redeem(code)` + 把失败原因翻成用户能懂的话。
 *
 * 刻意**不做**权益判定：页面上的 🔒 与"回落标准档"只按服务端会员状态（isMember）判断，
 * 不掺本地权益快照（快照新鲜度由核心层管，冷启动时用它会把真会员误判成不可用）；
 * 真正的门禁在服务端与 AgentLoop。
 */
@HiltViewModel
class MembershipViewModel @Inject constructor(
    private val entitlements: EntitlementRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(MembershipUiState())
    val state: StateFlow<MembershipUiState> = _state.asStateFlow()
    private val refreshMutex = Mutex()

    init {
        // 核心层是 Singleton：会员状态一变（兑换/续费/过期标脏）所有页面立刻同步。
        viewModelScope.launch {
            entitlements.membership.collect { raw ->
                _state.update { current ->
                    current.copy(
                        info = raw?.let { m ->
                            MembershipView(
                                plan = m.plan,
                                planExpires = m.planExpires,
                                isMember = m.isMember,
                                daysLeft = m.daysLeft,
                                cardUrl = m.cardUrl,
                                priceNote = m.priceNote,
                                benefits = m.benefits,
                                redeemEnabled = m.redeemEnabled,
                                contact = m.contact,
                                freeMode = m.freeMode,
                                freeModeLabel = m.freeModeLabel,
                                freeModeMode = m.freeModeMode,
                                freeModeNote = m.freeModeNote,
                            )
                        },
                        // 拿到服务器状态后，之前的"需要联网"提示作废；
                        // 本次刷新若仍失败，refresh() 会重新写回错误。
                        loadError = if (raw != null) null else current.loadError,
                    )
                }
            }
        }
        // 冷启动/从未打开过会员页的补拉由页面在进入时调 [refreshIfUnknown]，
        // 不放在 init：避免同一页面反复重建 VM 时各打一次接口。
    }

    /** 页面进入时用：还没拿到会员状态（或冷启动用了缓存）才补拉一次。 */
    fun refreshIfUnknown() {
        val needs = _state.value.info == null || entitlements.cachedStateNeedsRefresh()
        if (needs && !_state.value.loading) refresh()
    }

    /**
     * 转化漏斗埋点：fire-and-forget。
     *
     * 埋点失败（旧服务端没有接口/断网/未登录）绝不能影响会员页与购买流程，
     * 所以这里吞掉所有异常，只让仓库层做一次静默上报。
     */
    fun track(event: String, source: String, meta: Map<String, String> = emptyMap()) {
        if (event.isBlank()) return
        viewModelScope.launch {
            runCatching { entitlements.trackMembershipEvent(event, source, meta) }
        }
    }

    /**
     * 拉取会员状态。失败保留旧值，只把可读错误交给页面（断网时提示需要联网）。
     *
     * 用 Mutex 串行化：从卡网返回时可能刚好撞上一次进行中的刷新，
     * 购买后的刷新必须排在那次之后真正再拉一遍，不能因为 loading 直接跳过。
     */
    fun refresh() {
        viewModelScope.launch {
            refreshMutex.withLock { refreshLocked() }
        }
    }

    /**
     * 支付返回后的刷新：等当前刷新结束后再拉一次，并把最终会员状态交给页面。
     *
     * 回调在 ViewModel 主线程作用域执行；页面据此提示“已开通/还没更新”。
     */
    fun refreshAfterPurchase(onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                refreshMutex.withLock { refreshLocked() }
            } finally {
                onResult(_state.value.isMember)
            }
        }
    }

    private suspend fun refreshLocked() {
        _state.update { it.copy(loading = true) }
        try {
            // 冷启动缓存场景：顺手把权益快照也刷新（失败静默，不影响会员状态展示）
            runCatching { entitlements.refresh() }
            val result = entitlements.refreshMembership()
            result.fold(
                onSuccess = {
                    _state.update { it.copy(loadError = null) }
                },
                onFailure = { t ->
                    _state.update { it.copy(loadError = MembershipFormat.loadErrorMessage(t.message)) }
                },
            )
        } finally {
            // 即使刷新失败也保留旧状态：一次网络抖动不能让已开通会员在页面上"变成非会员"。
            _state.update { it.copy(loading = false) }
        }
    }

    /** 提交兑换码。成功后核心层会刷新快照与会员状态，这里只负责把结果翻成人话。 */
    fun redeem(rawCode: String, source: String = "my") {
        val code = MembershipFormat.normalizeRedeemCode(rawCode)
        if (code.isBlank() || _state.value.redeeming) return
        viewModelScope.launch {
            _state.update { it.copy(redeeming = true, redeemFeedback = null) }
            entitlements.redeem(code).fold(
                onSuccess = { result ->
                    val expiry = MembershipFormat.expiryLabel(result.planExpires)
                    val duration = result.durationLabel.trim()
                    _state.update {
                        it.copy(
                            redeeming = false,
                            redeemSucceeded = true,
                            redeemFeedback = "兑换成功：会员有效期至 $expiry" +
                                if (duration.isNotEmpty()) "（新增 $duration）" else "",
                        )
                    }
                    // 核心层 redeem 内部已强制刷新会员状态；membership StateFlow 变化会驱动
                    // 状态卡/🔒 徽标自动更新，不需要在页面手动重拉。
                    track("redeem_success", source)
                },
                onFailure = { t ->
                    _state.update {
                        it.copy(
                            redeeming = false,
                            redeemSucceeded = false,
                            redeemFeedback = MembershipFormat.redeemErrorMessage(t.message),
                        )
                    }
                    track("redeem_fail", source, mapOf("result" to "fail"))
                },
            )
        }
    }

    /** 用户重新输入兑换码时清掉上一次结果，避免旧提示误导。 */
    fun clearRedeemFeedback() {
        if (_state.value.redeemFeedback != null) {
            _state.update { it.copy(redeemFeedback = null, redeemSucceeded = false) }
        }
    }
}
