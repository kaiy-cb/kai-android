package com.mobileagent.ui.nav

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.agent.RunCompletion
import com.mobileagent.agent.RunCoordinator
import com.mobileagent.agent.RunRegistry
import com.mobileagent.agent.ViewingState
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.util.AgentNotifications
import com.mobileagent.util.AppForeground
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 任务完成提醒的宿主（应用级，挂在导航空间上，任何页面都能收到）：
 * - 用户就在那个会话里看着 → 不打扰（提示音已由运行层播放）；
 * - App 在前台但人在别处 → 弹应用内横幅「对话「XXX」的任务已完成，点击前往查看」；
 * - App 在后台/失焦 → 推系统通知，点通知直达该会话。
 *
 * 会话列表的蓝点（完成未读）由 RunRegistry 统一维护，进入会话即清除。
 */
@HiltViewModel
class RunNoticeViewModel @Inject constructor(
    private val coordinator: RunCoordinator,
    private val settings: SettingsRepository,
    private val runRegistry: RunRegistry,
    private val viewing: ViewingState,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val _banner = MutableStateFlow<RunCompletion?>(null)
    val banner: StateFlow<RunCompletion?> = _banner

    init {
        viewModelScope.launch {
            coordinator.completions.collect { done ->
                val fg = AppForeground.isForeground
                // 2026-11-08 发布前验收：后台完成没有通知（真机两次复现）。release 会去掉
                // Log.d/v，这里用 warn 级留下"走了哪条分支"的证据，便于真机与线上排查。
                android.util.Log.w(
                    "KAI_NOTICE",
                    "completion conv=${done.conversationId} viewed=${done.viewed} fg=$fg",
                )
                when {
                    done.viewed -> {
                        runRegistry.clearUnseen(done.conversationId)
                    }

                    fg -> {
                        _banner.value = done
                    }

                    else -> {
                        AgentNotifications.notifyDone(
                            context = context,
                            conversationId = done.conversationId,
                            conversationTitle = done.title,
                            preview = done.preview,
                        )
                        android.util.Log.w("KAI_NOTICE", "system notification requested conv=${done.conversationId}")
                    }
                }
            }
        }
    }

    init {
        // 回到前台时，用户正开着的那个会话就算"已查看"（蓝点消失）；
        // F2-4：同时清掉这个会话的「任务完成」通知（用户已经看到了，不该在通知栏留旧提醒）。
        viewModelScope.launch {
            AppForeground.foreground.collect { fg ->
                if (fg) {
                    viewing.conversationId?.let {
                        runRegistry.clearUnseen(it)
                        AgentNotifications.cancelDone(context, it)
                    }
                }
            }
        }
    }

    fun dismiss() {
        _banner.value = null
    }

    /** 点击横幅 → 切到该会话并清掉蓝点。 */
    fun open(done: RunCompletion) {
        _banner.value = null
        viewModelScope.launch {
            settings.setActiveConversation(done.conversationId)
            runRegistry.clearUnseen(done.conversationId)
        }
    }
}
