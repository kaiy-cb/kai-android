package com.mobileagent.ui.nav

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.repo.ContentSyncRepository
import com.mobileagent.data.repo.KaiAccountRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 云端数据加载门禁：登录后客户端会自动同步服务端的系统提示词等内容。
 * 数据还没准备好时给用户看「正在加载数据…」即可——不解释内部机制。
 *
 * 失败处理（用户反馈：注册登录后直接出现"加载失败"，点重试才正常）：
 * 首次进入时后台心跳也在同步同一批云端内容，两边会抢同一把同步锁；
 * 旧实现在抢不到锁时立刻当成失败。现在门禁会**排队等在途同步**、并对网络类
 * 失败自动退避重试，只有连续几次都失败才提示错误。
 */
@HiltViewModel
class CloudPromptGateViewModel @Inject constructor(
    private val account: KaiAccountRepository,
    private val contentSync: ContentSyncRepository,
) : ViewModel() {

    val ready: StateFlow<Boolean> = contentSync.promptReady

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message

    /**
     * 用户已经把提示收起了（仍会在后台自动重试）。
     * 2026-11-15 审计 P0：云端内容没就绪时不能把整个 App 锁死——收起后设置/会话照常可用。
     */
    private val _dismissed = MutableStateFlow(false)
    val dismissed: StateFlow<Boolean> = _dismissed

    private var loadJob: Job? = null
    private var autoStarted = false

    fun dismiss() {
        _dismissed.value = true
    }

    fun ensureLoaded() {
        if (ready.value || loadJob?.isActive == true || autoStarted) return
        autoStarted = true
        startLoad()
    }

    fun refresh() {
        if (loadJob?.isActive == true) return
        startLoad()
    }

    private fun startLoad() {
        loadJob = viewModelScope.launch {
            _busy.value = true
            _message.value = ""
            var lastError: String? = null
            try {
                var failedAttempts = 0
                while (true) {
                    if (contentSync.promptReady.value) return@launch
                    val token = account.currentTokenOrNull()
                    if (token.isNullOrBlank()) {
                        _message.value = "登录已失效，请重新登录"
                        return@launch
                    }
                    val info = try {
                        withTimeoutOrNull(12_000) { account.fetchMe() }
                    } catch (u: KaiAccountClient.Unauthorized) {
                        _message.value = "登录已失效，请重新登录"
                        return@launch
                    } catch (t: KaiAccountClient.DeviceNotBound) {
                        _message.value = "这台设备未绑定账号，请退出后重新登录"
                        return@launch
                    } catch (t: KaiAccountClient.DeviceNotAttested) {
                        // 2026-11-03：本地测试包 / 未同步白名单的新版本会命中这里。
                        // 以前被当成“网络连接失败”反复重试，体验很差 → 直接给可操作提示。
                        _message.value = "当前版本无法通过官方验证，请安装官方渠道最新版本后重试"
                        return@launch
                    } catch (t: KaiAccountClient.DeviceRestricted) {
                        // 内部原因（apk_sha256_mismatch 等）只写日志；用户只看到可执行提示。
                        android.util.Log.w("KAI_DEVICE", "device restricted: " + t.detail)
                        _message.value = "当前版本无法通过官方验证，请安装官方渠道最新版本后重试"
                        return@launch
                    } catch (t: KaiAccountClient.DeviceNotRegistered) {
                        // 刚登录的短窗口：设备注册/attestation 正在进行，继续重试等它完成。
                        lastError = "设备正在注册，请稍候…"
                        null
                    } catch (t: Throwable) {
                        null
                    }
                    if (info == null) {
                        lastError = "网络连接失败或响应超时，请检查网络后重试"
                    } else {
                        try {
                            // joinInFlight：心跳可能正在下载同一批内容 —— 排队等它跑完，
                            // 而不是立刻失败（这正是"点重试才正常"的来源）。
                            // 超时兜底：别让一次卡住的同步把全屏门禁挂到天荒地老。
                            val synced = withTimeoutOrNull(30_000) {
                                contentSync.syncIfNeeded(token, info.content, joinInFlight = true)
                            }
                            if (synced == null) lastError = "数据同步超时，请重试"
                        } catch (u: KaiAccountClient.Unauthorized) {
                            // 同步途中 token 失效：续一次再决定是否退出
                            val fresh = account.refreshSession()
                            if (fresh.isNullOrBlank()) {
                                _message.value = "登录已失效，请重新登录"
                                return@launch
                            }
                            lastError = "加载失败，请稍后重试"
                        } catch (t: Throwable) {
                            lastError = "加载失败，请稍后重试"
                        }
                    }
                    if (contentSync.promptReady.value) return@launch
                    val delayMs = PromptGateRetry.delayAfterFailedAttempts(failedAttempts) ?: break
                    failedAttempts++
                    _message.value = "网络较慢，正在重试（$failedAttempts/${PromptGateRetry.totalAttempts}）…"
                    delay(delayMs)
                }
                _message.value = lastError ?: "加载失败，请稍后重试"
            } finally {
                _busy.value = false
            }
        }
    }
}

/** 门禁自动重试节奏（纯逻辑，单测覆盖）：首次失败后 1s / 2s / 4s 再试，共 4 次尝试。 */
internal object PromptGateRetry {
    // 2026-11-03：刚登录时设备注册 + attestation 需要几秒；把重试窗口从 ~7s 放宽到 ~21s，
    // 避免官方包在慢网/首次绑定场景被误判失败（用户要求：服务器正常时不能登不进去）。
    private val delaysMs = longArrayOf(1_000L, 2_000L, 4_000L, 6_000L, 8_000L)

    /** 已经失败过 [failedAttempts] 次后，下一次重试前等多久；null = 不再重试。 */
    fun delayAfterFailedAttempts(failedAttempts: Int): Long? = delaysMs.getOrNull(failedAttempts)

    /** 总尝试次数（含首次）。 */
    val totalAttempts: Int = delaysMs.size + 1
}

/**
 * 云端内容没就绪时的**轻提示条**（只挂在聊天页顶部，不遮挡其他页面）。
 *
 * 2026-11-15 审计 P0-2.3：旧实现是全屏遮罩（含底部 tab），加载失败后只剩「重试/退出登录」，
 * 服务器异常时 App 直接被锁死，违反 R3「云端故障不能把 App 变砖」。
 * 现在：加载/失败只给一行提示 + 重试，用户可「收起」继续用设置、历史会话；
 * 真正需要云端内容的动作（发送任务）由 ChatViewModel 在发送时单独拦一次并说明原因。
 */
@Composable
fun CloudPromptGateBanner(
    viewModel: CloudPromptGateViewModel,
    modifier: Modifier = Modifier,
) {
    val ready by viewModel.ready.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val dismissed by viewModel.dismissed.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { viewModel.ensureLoaded() }

    if (!showPromptGateBanner(ready = ready, dismissed = dismissed)) return

    val loading = busy || message.isBlank()
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
            }
            if (loading) Spacer(Modifier.width(10.dp))
            Text(
                text = if (loading) "正在准备云端内容…" else message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!loading) {
                TextButton(onClick = viewModel::refresh) { Text("重试") }
            }
            if (!loading) {
                TextButton(onClick = viewModel::dismiss) { Text("收起") }
            }
        }
    }
}

/**
 * 提示条是否显示（纯逻辑，单测覆盖）：内容已就绪或用户已收起都不显示。
 * 2026-11-15 审计 P0-2.3：不能再有"只要没就绪就全屏遮住"，否则服务器异常 = App 变砖。
 */
internal fun showPromptGateBanner(ready: Boolean, dismissed: Boolean): Boolean = !ready && !dismissed
