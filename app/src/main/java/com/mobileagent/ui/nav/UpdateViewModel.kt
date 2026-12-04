package com.mobileagent.ui.nav

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.agent.RunRegistry
import com.mobileagent.data.remote.ReleaseUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 应用内更新（启动/回前台检查 → 空闲时弹窗 → 下载 → 拉起系统安装器）。
 *
 * 行为约定（2026-11-04 用户拍板）：
 * - **所有页面**都能提示更新，但**有任务正在跑时绝不弹**（交给 [UpdatePromptPolicy] 判定）；
 * - 非强制更新：用户"稍后"后同一版本本次进程不再打扰；强制更新：弹窗不可关闭；
 * - 回前台会按 [UpdatePromptPolicy.AUTO_RECHECK_INTERVAL_MS] 重新检查（后台久了也能及时看到新版本）；
 * - 检查失败（断网等）静默，绝不打扰。
 */
@HiltViewModel
class UpdateViewModel @Inject constructor(
    private val updater: ReleaseUpdater,
    /** 多会话运行状态：有任务在跑时，更新弹窗要推迟。 */
    private val runRegistry: RunRegistry,
) : ViewModel() {

    data class UiState(
        /** 待展示的更新；null = 无弹窗。 */
        val update: ReleaseUpdater.UpdateInfo? = null,
        val downloading: Boolean = false,
        /** 0~100；-1 = 总长度未知（不确定进度）。 */
        val progress: Int = 0,
        val message: String? = null,
        /** 设置页「检查更新」正在请求（手动检查才有，自动检查不显示）。 */
        val checking: Boolean = false,
        /** 手动检查的结果提示（已是最新 / 检查失败等）；发现更新时为 null。 */
        val checkedMessage: String? = null,
        /**
         * 强制更新兜底（2026-11-08 发布前验收修复）：
         * 强更弹窗必须留下「退出应用」逃生口；连续失败 2 次后再允许「先进入使用（本次）」，
         * 避免服务端配错/安装包 404 时把所有用户锁死在弹窗里。
         */
        val failedAttempts: Int = 0,
        val forceSkipAllowed: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    /** 是否有任务正在运行（供弹窗时机判定）。 */
    val anyRunActive: StateFlow<Boolean> = runRegistry.running
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private var checkedOnce = false
    private var lastAutoCheckAt = 0L
    /** 用户点过"稍后"的版本号：同一版本本次进程不再自动弹（强制更新不受影响）。 */
    private var dismissedVersionCode = 0

    /** 进主界面调用（幂等）：整个进程生命周期只自动检查一次。 */
    fun checkOnce() {
        if (checkedOnce) return
        checkedOnce = true
        viewModelScope.launch { autoCheck() }
    }

    /**
     * 回前台/重进软件时补检查：距上次自动检查超过 [UpdatePromptPolicy.AUTO_RECHECK_INTERVAL_MS]
     * 才真正请求，避免频繁打扰服务端。
     */
    fun checkIfStale(nowMs: Long = System.currentTimeMillis()) {
        if (nowMs - lastAutoCheckAt < UpdatePromptPolicy.AUTO_RECHECK_INTERVAL_MS) return
        viewModelScope.launch { autoCheck() }
    }

    private suspend fun autoCheck() {
        lastAutoCheckAt = System.currentTimeMillis()
        val info = runCatching { updater.check() }.getOrNull() ?: return
        // 用户已经点过"稍后"的同一非强制版本：本次进程不再自动弹
        if (!info.force && info.versionCode <= dismissedVersionCode) return
        _state.update { it.copy(update = info) }
    }

    /**
     * 设置页手动检查（「关于 → 检查更新」用）。
     *
     * 与自动检查的区别：允许重复点、有可见结果（已是最新 / 检查失败 / 发现新版本），
     * 发现的更新由设置页自己的界面展示（AppNav 的弹窗仍只服务启动时那一次自动检查）。
     */
    fun checkManually() {
        if (_state.value.checking || _state.value.downloading) return
        viewModelScope.launch {
            _state.update { it.copy(checking = true, checkedMessage = null, message = null) }
            val info = runCatching { updater.check() }.getOrNull()
            _state.update {
                it.copy(
                    checking = false,
                    update = info ?: it.update,
                    checkedMessage = when {
                        info != null -> null
                        updater.lastCheckFailed -> "检查失败：请确认网络后重试"
                        else -> "已是最新版本"
                    },
                )
            }
        }
    }

    /** 用户点"稍后"：强制更新时仅在连续失败 2 次后允许本进程先进入使用；同版本本次进程不再自动弹。 */
    fun dismiss() {
        val info = _state.value.update
        if (info?.force == true && !_state.value.forceSkipAllowed) return
        if (info != null) dismissedVersionCode = maxOf(dismissedVersionCode, info.versionCode)
        _state.update { it.copy(update = null, message = null, failedAttempts = 0, forceSkipAllowed = false) }
    }

    /** 记录一次失败：连续两次后给强制更新弹窗开放「先进入使用（本次）」。 */
    private fun recordFailure(text: String) {
        _state.update {
            val attempts = it.failedAttempts + 1
            it.copy(
                downloading = false,
                message = text,
                failedAttempts = attempts,
                forceSkipAllowed = attempts >= 2,
            )
        }
    }

    /** 下载并拉起安装器。 */
    fun startUpdate() {
        val info = _state.value.update ?: return
        if (info.apkUrl.isBlank()) {
            recordFailure("这个版本还没有上传安装包，请稍后再试")
            return
        }
        if (_state.value.downloading) return
        viewModelScope.launch {
            _state.update { it.copy(downloading = true, progress = 0, message = null) }
            val apk = updater.download(info) { pct ->
                _state.update { it.copy(progress = pct.coerceAtLeast(0)) }
            }
            if (apk == null) {
                recordFailure("下载失败：请检查网络后重试")
                return@launch
            }
            when (updater.install(apk)) {
                ReleaseUpdater.InstallResult.LAUNCHED ->
                    _state.update { it.copy(downloading = false) }

                ReleaseUpdater.InstallResult.NEED_UNKNOWN_SOURCES_PERMISSION ->
                    _state.update {
                        it.copy(
                            downloading = false,
                            message = "已跳到设置页：请允许「KAI 安装未知应用」，然后回来点「立即更新」",
                        )
                    }

                ReleaseUpdater.InstallResult.FAILED ->
                    recordFailure("无法拉起安装器，请稍后重试")
            }
        }
    }

    /** 消费一次性提示（弹窗内展示后清掉）。 */
    fun consumeMessage() = _state.update { it.copy(message = null) }
}
