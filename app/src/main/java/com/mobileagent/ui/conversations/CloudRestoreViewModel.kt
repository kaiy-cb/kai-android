package com.mobileagent.ui.conversations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.repo.CloudSyncRepository
import com.mobileagent.data.repo.KaiAccountRepository
import com.mobileagent.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 重装/换机后的一次性"要恢复云端数据吗"提示。
 *
 * 背景（用户反馈）：云同步开关存在本机、默认关，重装后本地设置清空，
 * 即使账号云端有数据也不会自动拉——用户之前开过开关，重装后却像新号一样。
 *
 * 隐私红线：不会默认替用户打开上传开关；只问一次，点"恢复并开启"才打开 4 个开关并拉数据。
 */
@HiltViewModel
class CloudRestoreViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val account: KaiAccountRepository,
    private val cloudSync: CloudSyncRepository,
    /** 2026-10-28 会员体系：云同步改为会员功能，非会员不弹恢复、也不能借它打开上传开关。 */
    private val entitlements: com.mobileagent.data.repo.EntitlementRepository,
) : ViewModel() {

    private val _show = MutableStateFlow(false)
    val show: StateFlow<Boolean> = _show

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    /** 会员才允许云同步：快照放行 或 /ent/membership 是会员（服务端仍硬拦）。 */
    private fun cloudSyncEntitled(): Boolean =
        runCatching { entitlements.check("cloud_sync").ok }.getOrDefault(false) ||
            (entitlements.membership.value?.isMember == true)

    init {
        viewModelScope.launch {
            val email = account.email().trim().lowercase()
            if (email.isBlank() || !account.hasToken()) return@launch
            // 非会员：不弹"恢复云端数据"（否则点了会绕过设置页的会员锁把开关打开）
            if (!cloudSyncEntitled()) return@launch
            val s = settings.settings.first()
            if (s.cloudRestorePromptedFor == email) return@launch
            // 已经开着任意一类同步 = 用户本机已配置过，不再打扰
            if (s.cloudSyncSkills || s.cloudSyncMcp || s.cloudSyncMemory || s.cloudSyncConversations) {
                settings.setCloudRestorePromptedFor(email)
                return@launch
            }
            _show.value = true
        }
    }

    /** 恢复：打开 4 类云同步并立刻拉一轮。 */
    fun restore() {
        if (_busy.value) return
        val email = account.email().trim().lowercase()
        viewModelScope.launch {
            _busy.value = true
            try {
                // 二次校验：非会员（例如弹窗期间到期/降级）不允许借此打开上传开关。
                if (!cloudSyncEntitled()) {
                    settings.setCloudRestorePromptedFor(email)
                    return@launch
                }
                settings.setCloudSyncSkills(true)
                settings.setCloudSyncMcp(true)
                settings.setCloudSyncMemory(true)
                settings.setCloudSyncConversations(true)
                settings.setCloudRestorePromptedFor(email)
                cloudSync.syncNow()
            } finally {
                _busy.value = false
                _show.value = false
            }
        }
    }

    /** 暂不恢复：只记"问过了"，不打开任何开关。 */
    fun dismiss() {
        val email = account.email().trim().lowercase()
        viewModelScope.launch {
            settings.setCloudRestorePromptedFor(email)
            _show.value = false
        }
    }
}
