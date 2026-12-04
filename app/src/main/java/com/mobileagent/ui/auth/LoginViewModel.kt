package com.mobileagent.ui.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.legal.LegalKind
import com.mobileagent.data.legal.LegalRepository
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.repo.KaiAccountRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 登录 / 注册页的逻辑：调账号仓库、维护表单状态（含协议同意）。
 * 登录成功后的去向由启动分流（SetupGateViewModel）决定，本页不掺和。
 */
@HiltViewModel
class LoginViewModel @Inject constructor(
    private val account: KaiAccountRepository,
    private val client: KaiAccountClient,
    private val legal: LegalRepository,
) : ViewModel() {

    data class UiState(
        val email: String = "",
        val password: String = "",
        val confirm: String = "",
        val registerMode: Boolean = false,
        val agreed: Boolean = false,
        val busy: Boolean = false,
        val error: String? = null,
        val done: Boolean = false,
        /** 当前要展示的协议全文（null = 不展示）；[showingPrivacy] 决定标题。 */
        val legalText: String? = null,
        /** 正在从云端加载协议（登录前点《用户协议》/《隐私政策》）。 */
        val legalLoading: Boolean = false,
        val showingPrivacy: Boolean = false,
        /** 服务端开关：注册开放 + Turnstile 要求（拉到公开开关前都按默认显示）。 */
        val registrationEnabled: Boolean = true,
        val turnstileRequired: Boolean = false,
        /** Turnstile 令牌（注册时随请求带上；服务端不要求时可为空）。 */
        val turnstileToken: String = "",
    ) {
        val submitEnabled: Boolean
            get() = AuthForm.submitEnabled(
                email = email,
                password = password,
                confirm = confirm,
                registerMode = registerMode,
                busy = busy,
                agreed = agreed,
            )
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    init {
        // 拉一次公开开关：决定"注册入口是否可用 + 是否要人机校验"
        viewModelScope.launch {
            client.fetchPublicFlags()?.let { flags ->
                _state.update {
                    it.copy(
                        registrationEnabled = flags.registrationEnabled,
                        turnstileRequired = flags.turnstileEnabled,
                    )
                }
            }
        }
    }

    fun updateEmail(v: String) = _state.update { it.copy(email = v, error = null) }
    fun updatePassword(v: String) = _state.update { it.copy(password = v, error = null) }
    fun updateConfirm(v: String) = _state.update { it.copy(confirm = v, error = null) }
    fun setAgreed(v: Boolean) = _state.update { it.copy(agreed = v, error = null) }
    fun updateTurnstileToken(v: String) = _state.update { it.copy(turnstileToken = v) }
    fun toggleMode() = _state.update { it.copy(registerMode = !it.registerMode, error = null) }

    /** 打开协议全文（由界面传入已加载好的文本，避免 ViewModel 持有 Context）。 */
    /** 从云端加载协议（失败自动回退缓存/内置短版），再弹全文。 */
    fun requestLegal(kind: LegalKind) {
        if (_state.value.legalLoading) return
        viewModelScope.launch {
            _state.update { it.copy(legalLoading = true) }
            val doc = legal.load(kind)
            _state.update {
                it.copy(
                    legalLoading = false,
                    legalText = doc.content,
                    showingPrivacy = kind == LegalKind.PRIVACY,
                )
            }
        }
    }

    /** 登录页启动时预拉协议内容（失败静默，用户点开时再用缓存/兜底）。 */
    fun prefetchLegal() {
        viewModelScope.launch { legal.prefetch() }
    }

    fun showLegal(text: String, privacy: Boolean) =
        _state.update { it.copy(legalText = text, showingPrivacy = privacy) }

    fun dismissLegal() = _state.update { it.copy(legalText = null) }

    /**
     * 消费"已完成"信号（一次性事件语义）。
     *
     * 为什么必须复位：本 ViewModel 挂在 Activity 作用域上，登录成功后**不会随页面卸载销毁**。
     * 若不复位，退出登录再回到登录页时，done 仍是上次的 true——页面一进就又被当成
     * "刚登录成功"弹走（真机实测：退出后被弹回主界面）。
     */
    fun consumeDone() = _state.update { it.copy(done = false) }

    fun submit() {
        val s = _state.value
        if (!s.submitEnabled) return
        // 注册前的本地闸门（服务端另有权威校验）：注册关闭 / 需要人机校验但没拿到令牌
        if (s.registerMode && !s.registrationEnabled) {
            _state.update { it.copy(error = "当前未开放注册，请稍后再试") }
            return
        }
        if (s.registerMode && s.turnstileRequired && s.turnstileToken.isBlank()) {
            _state.update { it.copy(error = "请先完成上方的人机校验") }
            return
        }
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            suspend fun attempt(): Result<Unit> = if (s.registerMode) {
                account.register(s.email, s.password, s.turnstileToken.takeIf { it.isNotBlank() })
                    .map { }
            } else {
                account.login(s.email, s.password, acceptedAgreement = s.agreed).map { }
            }

            var result = attempt()
            // 跨境链路偶尔丢响应：服务端其实已成功，客户端却判超时。自动再试一次；
            // 注册若第一次实际已建号（重试报"已注册"），直接改登录，不让用户卡死。
            if (result.isFailure && isRetryableNetwork(result.exceptionOrNull())) {
                _state.update { it.copy(error = "服务器响应慢，正在自动重试…") }
                delay(800)
                result = attempt()
                if (result.isFailure && s.registerMode && isAlreadyRegistered(result.exceptionOrNull())) {
                    result = account.login(s.email, s.password, acceptedAgreement = s.agreed).map { }
                }
            }
            result.fold(
                onSuccess = {
                    // 协议同意已在登录/注册请求中显式提交；这里只后台登记设备。
                    account.registerDeviceInBackground()
                    _state.update { it.copy(busy = false, done = true, password = "", confirm = "") }
                },
                onFailure = { t ->
                    _state.update { it.copy(busy = false, error = t.message ?: "操作失败，请重试") }
                },
            )
        }
    }

    /** 网络类失败（超时/连接失败；业务错误不重试）。 */
    private fun isRetryableNetwork(t: Throwable?): Boolean =
        t is java.io.InterruptedIOException ||
            t?.message?.contains("超时") == true ||
            t?.message?.contains("网络连接失败") == true

    /** 注册重试时发现账号其实已建好（第一次请求成功但响应丢了）。 */
    private fun isAlreadyRegistered(t: Throwable?): Boolean {
        val m = t?.message ?: return false
        return m.contains("已注册") || m.contains("已被注册") || m.contains("email_taken")
    }
}
