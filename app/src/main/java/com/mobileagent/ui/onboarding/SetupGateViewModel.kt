package com.mobileagent.ui.onboarding

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.BuildConfig
import com.mobileagent.agent.SetupHandoff
import com.mobileagent.data.repo.KaiAccountRepository
import com.mobileagent.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 启动分流：读一次设置，决定"先登录 / 进开箱向导 / 直接进主界面"（规则见 [EntryRoute]）。
 *
 * 登录步骤插在向导之前（用户定的流程）：**先登录，再看是不是第一次**——
 * 第一次（没走完过向导）去配置模型/权限；老用户直接进会话列表。
 *
 * 是否"需要开箱"刻意只在启动时判定一次并定格（不跟随设置变化）：
 * 否则用户在向导里刚配好模型、判定条件一变就会把向导抽走，流程中途消失。
 * 登录态相反——登录/退出要即时反映（onLoggedIn / onLoggedOut 显式驱动）。
 */
@HiltViewModel
class SetupGateViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val handoff: SetupHandoff,
    private val account: KaiAccountRepository,
) : ViewModel() {

    enum class Gate { LOADING, LOGIN, SETUP, MAIN }

    private val _gate = MutableStateFlow(Gate.LOADING)
    val gate: StateFlow<Gate> = _gate

    /** 启动时定格的"是否需要开箱"（登录后据此决定去向；向导走完会置回 false）。 */
    private var needsSetupAtStart = false

    private val forceFile: File get() = File(context.filesDir, SetupFlow.FORCE_FILE)

    init {
        viewModelScope.launch {
            val s = settings.settings.first()
            val forced = BuildConfig.DEBUG && forceFile.exists()
            needsSetupAtStart = SetupFlow.needsSetup(s.onboardingDone, s.configured, forced)
            _gate.value = when (
                EntryRoute.decide(
                    hasToken = account.hasToken(),
                    needsSetup = needsSetupAtStart,
                    serverConfigured = com.mobileagent.data.remote.KaiServerConfig.isConfigured,
                )
            ) {
                EntryRoute.Stage.LOGIN -> Gate.LOGIN
                EntryRoute.Stage.SETUP -> Gate.SETUP
                EntryRoute.Stage.MAIN -> Gate.MAIN
            }
        }
    }

    /** 登录页完成（登录/注册成功）：第一次去向导，老用户直接进主界面。 */
    fun onLoggedIn() {
        _gate.value = when (EntryRoute.afterLogin(needsSetupAtStart)) {
            EntryRoute.Stage.SETUP -> Gate.SETUP
            else -> Gate.MAIN
        }
    }

    /** 设置里退出登录：回到登录页；未配置后端时没有账号服务，直接回主界面。 */
    fun onLoggedOut() {
        _gate.value = if (com.mobileagent.data.remote.KaiServerConfig.isConfigured) Gate.LOGIN else Gate.MAIN
    }

    /** 封禁弹窗点"退出登录"：清本地登录态再回登录页。 */
    fun forceLogout() {
        account.logout()
        _gate.value = Gate.LOGIN
    }

    /**
     * 心跳发现 token 失效（401）时的被动登出。
     *
     * [invalidatedToken] 是**失效的那个 token**：只有它仍是当前 token 才处理。
     * 为什么（真机踩过）：本方法类与账号守护都挂在 Activity 作用域，退出登录后不销毁；
     * "旧会话"留下的失效信号若在新账号登录进主界面的那一刻被重放，会把**刚登录成功
     * 的新会话立刻踢回登录页**。带 token 比对后，旧信号对换过 token 的新会话自动作废。
     */
    fun onSessionInvalid(invalidatedToken: String) {
        if (account.currentTokenOrNull() != invalidatedToken) return // 旧信号，忽略
        account.logout()
        _gate.value = Gate.LOGIN
    }

    /** 走完（或明确跳过）：记一笔不再出现；点了示例任务就把文本交接给聊天输入框。 */
    fun finishSetup(prefill: String? = null) {
        viewModelScope.launch {
            // debug 强制位用完即清，避免每次冷启动都弹向导
            runCatching { forceFile.delete() }
            runCatching { settings.setOnboardingDone(true) }
            needsSetupAtStart = false
            if (!prefill.isNullOrBlank()) handoff.offer(prefill)
            _gate.value = Gate.MAIN
        }
    }
}
