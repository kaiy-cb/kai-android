package com.mobileagent.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.repo.EntitlementRepository
import com.mobileagent.data.settings.ProviderProfile
import com.mobileagent.data.settings.ProviderProfiles
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.llm.ModelCache
import com.mobileagent.llm.ModelHeuristics
import com.mobileagent.llm.ModelInfo
import com.mobileagent.llm.ModelListClient
import com.mobileagent.llm.ProviderRegistry
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settings: SettingsRepository,
    /** 订阅套餐额度查询（2026-11-04 P1）：OpenCode Go 等有官方用量接口的供应商。 */
    private val subscriptionUsage: com.mobileagent.data.remote.SubscriptionUsageClient,
    /** Claude Code 订阅账号（2026-11-04 P2）：OAuth 登录/刷新/额度。 */
    private val claudeAccount: com.mobileagent.data.remote.ClaudeAccountRepository,
    /** ChatGPT/Codex 订阅账号（2026-11-04 P2）：设备码登录/刷新/额度。 */
    private val chatGptAccount: com.mobileagent.data.remote.ChatGptAccountRepository,
    /** GitHub Copilot 订阅账号（2026-11-04 P2）：设备码登录/刷新/额度。 */
    private val copilotAccount: com.mobileagent.data.remote.GitHubCopilotAccountRepository,
    /** Gemini CLI 订阅账号（2026-11-04 P2）：Google OAuth 登录/刷新/额度。 */
    private val geminiAccount: com.mobileagent.data.remote.GeminiAccountRepository,
    private val conversations: ConversationRepository,
    /** 测试连接走真实模型请求，必须按协议分发（OpenAI/Responses/Anthropic/Gemini/Code Assist）。 */
    private val dispatcher: com.mobileagent.llm.LlmDispatcher,
    private val modelListClient: ModelListClient,
    /** 用出来的记忆：界面要让用户看得见、能清空（不然"它记住了什么"就是黑盒）。 */
    private val experience: com.mobileagent.experience.ExperienceStore,
    /** KAI 账号：设置页显示当前邮箱、提供退出登录。 */
    private val account: com.mobileagent.data.repo.KaiAccountRepository,
    /** 云同步（三期）：用户数据的 pull/push（默认关，打开才动）。 */
    private val cloudSync: com.mobileagent.data.repo.CloudSyncRepository,
    /** 商业化权益（2026-10-28）：云同步是会员专属，设置页据此显示锁提示/禁用开关。 */
    private val entitlements: EntitlementRepository,
    /** 记忆自动整理（2026-11-02）：规则合并 + 到量蒸馏；这里用于手动「立即整理」与显示上次时间。 */
    private val memoryConsolidator: com.mobileagent.memory.MemoryConsolidator,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
) : ViewModel() {

    /** 记忆面板的状态。 */
    data class MemoryState(
        val folder: String = "",
        val preferences: List<String> = emptyList(),
        val corrections: List<String> = emptyList(),
        /** 长期记忆（MEMORY.md）原文 + 条目数 + 条目列表 + 路径 */
        val longTermRaw: String = "",
        val longTermEntries: Int = 0,
        val longTermItems: List<String> = emptyList(),
        val longTermPath: String = "",
        /** 上次自动/手动整理记忆的时间（毫秒；0=从没整理过）。 */
        val lastConsolidatedAt: Long = 0L,
        /** 2026-11-12 记忆中心：三处记忆合并去重后的统一列表（含来源标签）。 */
        val entries: List<com.mobileagent.memory.MemoryHub.Entry> = emptyList(),
    ) {
        val total: Int get() = preferences.size + corrections.size

        /** 合并后的总条数（含长期记忆；界面「已记住」用这个口径）。 */
        val totalAll: Int get() = entries.size
    }

    private val _memory = MutableStateFlow(MemoryState())
    val memory: StateFlow<MemoryState> = _memory

    /**
     * 2026-10-30 修「我的」页记忆状态永远显示"已关闭"：
     * AppNav 构造 MyScreenState 时没传 memory 字段（写死默认值）。这里提供可观察的开关状态，
     * null = 还没从 DataStore 读到（UI 显示"读取中"，避免"先关后开"的跳变）。
     */
    private val _memoryEnabled = MutableStateFlow<Boolean?>(null)
    val memoryEnabled: StateFlow<Boolean?> = _memoryEnabled

    // ---------- KAI 账号（登录态展示 / 退出登录） ----------

    private val _accountEmail = MutableStateFlow("")
    val accountEmail: StateFlow<String> = _accountEmail

    // ---------- 全局默认推理强度（与聊天页的强度切换共用同一份设置） ----------

    /** 当前默认推理强度：新对话、以及聊天页强度 chip 的初始档位。 */
    val defaultEffort: StateFlow<com.mobileagent.llm.ReasoningEffort> = settings.settings
        .map { it.reasoningEffort }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            com.mobileagent.llm.ReasoningEffort.DEFAULT,
        )

    fun setDefaultEffort(effort: com.mobileagent.llm.ReasoningEffort) {
        viewModelScope.launch { settings.setReasoningEffort(effort) }
    }

    // ---------- 子代理（专家模式）设置 ----------

    /** 一次最多派几个子代理任务（1~12）。 */
    val subagentMaxTasks: StateFlow<Int> = settings.settings
        .map { it.subagentMaxTasks }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 6)

    /** 单个子代理的上下文预算（tokens；0 = 不限）。 */
    val subagentContextTokens: StateFlow<Int> = settings.settings
        .map { it.subagentContextTokens }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 32_000)

    fun setSubagentMaxTasks(n: Int) {
        viewModelScope.launch { settings.setSubagentMaxTasks(n) }
    }

    fun setSubagentContextTokens(tokens: Int) {
        viewModelScope.launch { settings.setSubagentContextTokens(tokens) }
    }

    /**
     * 「我的」页顶部状态：当前供应商展示名 + 默认模型展示名。
     *
     * 修复：以前 AppNav 构造 MyScreenState 时没传这两个字段，页面永远显示「未配置」，
     * 即使用户已经配好 DeepSeek。这里统一从设置/档案计算。
     */
    val providerStatus: StateFlow<Pair<String, String>> = settings.settings
        .map { s ->
            val presetLabel = ProviderRegistry.byId(s.providerId).label
            val profiles = runCatching { settings.allProfiles() }.getOrDefault(emptyMap())
            val label = ProviderProfiles.labelFor(
                profiles[s.providerId] ?: ProviderProfile(s.providerId),
                presetLabel,
            )
            val modelLabel = runCatching { settings.displayName(s.providerId, s.model) }
                .getOrDefault(s.model)
            if (s.model.isBlank()) "" to "" else label to modelLabel
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "" to "")

    /** 退出登录：只清本机登录态，对话与模型配置一律不动；去向由启动分流接住。 */
    fun logout() {
        account.logout()
    }

    /**
     * 退出所有设备（P0-3）：服务端轮换 tokenKey 让所有已登录设备掉线；
     * 成功后本机也清登录态，由 onDone 跳回登录页。失败只提示、不清本地态。
     */
    fun logoutAllDevices(onDone: () -> Unit, onError: ((String) -> Unit)? = null) {
        viewModelScope.launch {
            val result = account.logoutAllDevices()
            result.onSuccess {
                _message.tryEmit("已退出所有设备，需要重新登录")
                onDone()
            }.onFailure { t ->
                val msg = t.message ?: "退出所有设备失败，请检查网络后重试"
                _message.tryEmit(msg)
                // 2026-10-31：SharedFlow 是尽力投递（无 replay）；关键失败必须回调直给，
                // 否则页面没有稳定订阅时用户什么都看不到。
                onError?.invoke(msg)
            }
        }
    }

    /** 修改密码进行中（对话框按钮显示"提交中…"并防重复提交）。 */
    private val _changingPassword = MutableStateFlow(false)
    val changingPassword: StateFlow<Boolean> = _changingPassword

    /**
     * 修改密码：服务端校验旧密码，成功后旧密码立刻失效。
     * 成功后统一清登录态让用户用新密码重登——避免"这台还登着、别的设备旧密码进不来"的混乱。
     */
    fun changePassword(
        oldPassword: String,
        newPassword: String,
        onSuccess: () -> Unit,
        onError: ((String) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            _changingPassword.value = true
            val result = account.changePassword(oldPassword, newPassword)
            _changingPassword.value = false
            result.onSuccess {
                account.logout()
                _message.tryEmit("密码已修改，请用新密码重新登录")
                onSuccess()
            }.onFailure { t ->
                val msg = t.message?.takeIf { it.isNotBlank() } ?: "修改密码失败，请重试"
                _message.tryEmit(msg)
                // 关键失败直接回调，不依赖 SharedFlow 是否有人订阅（真机上曾出现"零提示"）。
                onError?.invoke(msg)
            }
        }
    }

    // ---------- 外观 ----------

    fun setThemeId(id: String) {
        viewModelScope.launch {
            settings.setThemeId(id)
            _form.update { it.copy(themeId = id) }
        }
    }

    fun setAmoled(enabled: Boolean) {
        viewModelScope.launch {
            settings.setAmoled(enabled)
            _form.update { it.copy(amoled = enabled) }
        }
    }

    /** 明暗模式：system / light / dark（2026-11-03 新增；即改即生效）。 */
    fun setThemeMode(mode: String) {
        val safe = mode.takeIf { it in setOf("system", "light", "dark") } ?: "system"
        viewModelScope.launch {
            settings.setThemeMode(safe)
            _form.update { it.copy(themeMode = safe) }
        }
    }

    /** 输入框语音输入开关：关闭时不显示麦克风、不初始化语音（默认关闭）。 */
    fun setVoiceInputEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settings.setVoiceInputEnabled(enabled)
            _form.update { it.copy(voiceInputEnabled = enabled) }
        }
    }

    /** 回答朗读开关（2026-11-11）：关掉后聊天里不再显示朗读按钮，也不自动播报。 */
    fun setTtsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settings.setTtsEnabled(enabled)
            _form.update { it.copy(ttsEnabled = enabled) }
        }
    }

    /** 回答完成后自动朗读最后一条。 */
    fun setTtsAutoSpeak(enabled: Boolean) {
        viewModelScope.launch {
            settings.setTtsAutoSpeak(enabled)
            _form.update { it.copy(ttsAutoSpeak = enabled) }
        }
    }

    fun setTtsSpeechRate(rate: Float) {
        viewModelScope.launch {
            settings.setTtsSpeechRate(rate)
            _form.update { it.copy(ttsSpeechRate = rate.coerceIn(0.5f, 2.0f)) }
        }
    }

    /** 连续语音：说完自动发送，回答播完自动重新聆听。 */
    fun setContinuousVoice(enabled: Boolean) {
        viewModelScope.launch {
            settings.setContinuousVoice(enabled)
            _form.update { it.copy(continuousVoice = enabled) }
        }
    }

    /** 云端环境开关：非会员只能关不能开（会员功能，免费用户 0 额度）。 */
    fun setCloudBuildEnabled(enabled: Boolean) {
        if (!CloudEnvMembershipUi.canToggle(_form.value.cloudBuildEntitled, enabled)) {
            _message.tryEmit(CloudEnvMembershipUi.LOCK_HINT)
            return
        }
        viewModelScope.launch {
            settings.setCloudBuildEnabled(enabled)
            _form.update { it.copy(cloudBuildEnabled = enabled) }
        }
    }

    /** 开关记忆：关了就不注入、不记；开着才读盘显示内容。 */
    fun setMemoryEnabled(enabled: Boolean) {        viewModelScope.launch {
            settings.setMemoryEnabled(enabled)
            _memoryEnabled.value = enabled
            _form.update { it.copy(memoryEnabled = enabled) }
            refreshMemory()
        }
        _message.tryEmit(
            if (enabled) "记忆已开启：它会记住你的纠正与偏好，下次任务自动带上（随时可关、可清空）"
            else "记忆已关闭：不再记录，也不会带进任务",
        )
    }

    fun refreshMemory() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val recalled = experience.recall()
            val longTerm = com.mobileagent.memory.LongTermMemory.read(context)
            _memory.value = MemoryState(
                folder = experience.folderPath(),
                preferences = recalled.preferences,
                corrections = recalled.corrections,
                entries = com.mobileagent.memory.MemoryHub.read(context, experience),
                longTermRaw = longTerm,
                longTermEntries = com.mobileagent.memory.MemoryFormat.countEntries(longTerm),
                longTermItems = com.mobileagent.memory.MemoryFormat.entries(longTerm),
                longTermPath = com.mobileagent.memory.LongTermMemory.pathForModel(context),
                lastConsolidatedAt = memoryConsolidator.lastRunAt(),
            )
        }
    }

    /** 保存长期记忆（MEMORY.md）：用户直接编辑；关着开关也允许改（只是不注入）。 */
    fun saveLongTermMemory(text: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.mobileagent.memory.LongTermMemory.write(context, text)
            refreshMemory()
        }
        _message.tryEmit("长期记忆已保存")
    }

    /** 清空长期记忆（只删 MEMORY.md，不动偏好/纠正）。 */
    fun clearLongTermMemory() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.mobileagent.memory.LongTermMemory.clear(context)
            refreshMemory()
        }
        _message.tryEmit("长期记忆已清空")
    }

    /** 忘掉所有记忆（用户要求：得能删，不然不放心）。 */
    fun forgetMemory() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            experience.clear()
            refreshMemory()
        }
        _message.tryEmit("已清空记忆：它不会再记得你的偏好与纠正")
    }

    /** 记忆中心：按来源删掉合并列表里的一条（偏好/纠正/长期记忆各自走对应的文件）。 */
    fun forgetMemoryEntry(entry: com.mobileagent.memory.MemoryHub.Entry) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            when (entry.source) {
                com.mobileagent.memory.MemoryHub.SOURCE_CORRECTION -> experience.removeCorrection(entry.text)
                com.mobileagent.memory.MemoryHub.SOURCE_PREFERENCE -> experience.removePreference(entry.text)
                else -> {
                    val next = com.mobileagent.memory.MemoryFormat.removeEntry(
                        com.mobileagent.memory.LongTermMemory.read(context), entry.text,
                    )
                    com.mobileagent.memory.LongTermMemory.write(context, next)
                }
            }
            refreshMemory()
            _message.tryEmit("已删掉这一条")
        }
    }

    /** 删掉一条偏好或纠正（用户在面板里逐条删）。 */
    fun forgetOne(text: String, isCorrection: Boolean) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (isCorrection) experience.removeCorrection(text) else experience.removePreference(text)
            refreshMemory()
        }
        _message.tryEmit("已删掉这一条")
    }

    /** 只忘掉偏好（纠正记录保留）：直接删偏好文件，纠正记录不受影响。 */
    fun forgetPreferences() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            java.io.File(experience.folderPath(), "preferences.md").delete()
            refreshMemory()
        }
        _message.tryEmit("已清空偏好（纠正记录保留）")
    }

    /**
     * 手动记一条（2026-11-02 记忆中心新增）：不依赖 Agent 自己判断——用户想让它记住什么，当场就能记。
     * @param isCorrection true=纠正记录，false=偏好
     */
    fun addMemoryItem(text: String, isCorrection: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val added = if (isCorrection) experience.addCorrection(clean) else experience.addPreference(clean)
            refreshMemory()
            _message.tryEmit(if (added) "已记住：$clean" else "这条已经记过了（或与已有记忆重复）")
        }
    }

    /** 删掉长期记忆（MEMORY.md）里的一条；文件里其它条目保留。 */
    fun forgetLongTermEntry(entry: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val current = com.mobileagent.memory.LongTermMemory.read(context)
            val next = com.mobileagent.memory.MemoryFormat.removeEntry(current, entry)
            com.mobileagent.memory.LongTermMemory.write(context, next)
            refreshMemory()
            _message.tryEmit("已从长期记忆删掉这一条")
        }
    }

    /**
     * 立即整理记忆（2026-11-02）：规则合并 + 到量蒸馏 + 长期记忆去重。
     * 自动整理每天最多一次，手动不受限制。
     */
    fun consolidateMemoryNow() {
        viewModelScope.launch {
            // 手动「整理」：强制走一次模型（条目少也能合并矛盾/同类），每日自动整理仍按阈值
            val result = memoryConsolidator.consolidate(forceDistill = true)
            refreshMemory()
            _message.tryEmit(result.message)
        }
    }

    data class FormState(
        val providerId: String = "deepseek",
        val baseUrl: String = "",
        val model: String = "",
        val protocol: com.mobileagent.llm.ProviderProtocol = com.mobileagent.llm.ProviderProtocol.OPENAI,
        val apiKeyInput: String = "",
        val hasSavedKey: Boolean = false,
        /** 备用 Key（只放脱敏后的展示串；主 Key 之后第 2、3…把） */
        val backupKeyMasks: List<String> = emptyList(),
        /** 多渠道自动切换：开关 + 按用户顺序排列的渠道（含停用状态） */
        val autoFailover: Boolean = true,
        val channels: List<com.mobileagent.llm.ChannelInfo> = emptyList(),
        /** 单渠道测试：正在测哪条 + 结果（按 providerId） */
        val channelTestingId: String? = null,
        val channelTestResults: Map<String, String> = emptyMap(),
        val contextWindow: Int = 0,
        val autoCompact: Boolean = true,
        val soundEnabled: Boolean = true,
        val approvalMode: com.mobileagent.tools.ApprovalMode = com.mobileagent.tools.ApprovalMode.AUTO,
        /** 「用出来的记忆」开关（默认关闭） */
        val memoryEnabled: Boolean = false,
        /** 输入框语音输入开关（默认开启；关闭后聊天输入框隐藏麦克风） */
        val voiceInputEnabled: Boolean = true,
        /** 回答朗读（系统 TTS）：按钮 / 自动朗读 / 语速 */
        val ttsEnabled: Boolean = true,
        val ttsAutoSpeak: Boolean = false,
        val ttsSpeechRate: Float = 1.0f,
        /** 连续语音对话（说完自动发、答完自动听） */
        val continuousVoice: Boolean = false,
        /** 云端编译优先开关（默认开启；关闭后聊天输入区显示"云端关闭"，且不向模型暴露云端编译工具） */
        val cloudBuildEnabled: Boolean = true,
        /** 云端环境是否会员可用（只做 UI 体验判断；真正的拦截在服务端与 ToolRegistry）。 */
        val cloudBuildEntitled: Boolean = false,
        /** 执行浮层（"灵动岛"）开关（默认开启；没悬浮窗权限时静默） */
        val inlineBrowserPreview: Boolean = false,
        val backgroundAppVerify: Boolean = false,
        val overlayEnabled: Boolean = true,
        /** 审批/提问时是否强制切回 KAI（默认关闭：只提醒不打断） */
        val autoReturnOnGate: Boolean = false,
        val effectiveWindow: Int = 0,
        /** 上面这个数字是哪来的（模型自定义 / 手动设置 / 接口返回 / 供应商默认） */
        val effectiveWindowSource: String = "",
        val testing: Boolean = false,
        val testResult: String? = null,
        /** 保存校验失败的行内提示（2026-11-16：详情页没有 Snackbar 收集者，必须留在表单里才看得见） */
        val saveFeedback: String? = null,
        val loaded: Boolean = false,
        // 模型同步
        val syncing: Boolean = false,
        val models: List<ModelInfo> = emptyList(),
        /** 用户勾选要显示在聊天模型面板里的模型（空 = 全部） */
        val selectedModels: List<String> = emptyList(),
        val recommended: String? = null,
        val cacheFetchedAt: Long = 0,
        val syncError: String? = null,
        val pickerOpen: Boolean = false,
        val pickerQuery: String = "",
        // 模型覆盖（别名 / 上下文）
        val overrides: Map<String, com.mobileagent.llm.ModelOverride> = emptyMap(),
        val configOpen: Boolean = false,
        /** 已保存的供应商配置档案（每家一份；设置页据此显示「已配置」与多份自定义中转站） */
        val profiles: Map<String, ProviderProfile> = emptyMap(),
        /** 已用订阅账号登录的供应商（claude_code 等）：列表页据此显示"已配置/已登录"。 */
        val linkedAccountIds: Set<String> = emptySet(),
        /** 供应商下拉项：(id, 展示名) */
        val providerEntries: List<Pair<String, String>> = emptyList(),
        // ---------- 云同步（三期，全部默认关：不打开就不上传） ----------
        val cloudSyncSkills: Boolean = false,
        val cloudSyncMcp: Boolean = false,
        val cloudSyncMemory: Boolean = false,
        val cloudSyncConversations: Boolean = false,
        val cloudSyncAuto: Boolean = true,
        val cloudBusy: Boolean = false,
        val cloudStatus: String = "",
        val cloudStatusAt: Long = 0,
        /**
         * 云同步是否会员可用（服务端 `cloud_sync` 功能点）。**只用于 UI 体验判断**：
         * 非会员时锁提示/开关置灰/立即同步不可点；真正的拦截在服务端与 CloudSyncRepository。
         */
        val cloudSyncEntitled: Boolean = false,
        // ---------- 外观 ----------
        val themeId: String = "kai",
        val amoled: Boolean = false,
        /** 明暗模式：system / light / dark（2026-11-03 UI 升级）。 */
        val themeMode: String = "system",
    )

    private fun cloudSyncEntitledNow(): Boolean =
        runCatching { entitlements.check("cloud_sync").ok }.getOrDefault(false) ||
            // 快照 TTL 内刚开通会员时，cloud_sync 可能还没下发 → 用会员态兜底（服务端仍硬拦）。
            (entitlements.membership.value?.isMember == true)

    /**
     * 云端环境（构建/分析）是会员功能（2026-11-09 用户拍板：免费用户 0 额度）。
     *
     * 这里只控制"能不能开这个开关"和锁提示；真正的拦截在服务端许可接口
     * （未开通返回 `feature_required`）以及 ToolRegistry 的会员态暴露闸门。
     */
    private fun cloudBuildEntitledNow(): Boolean =
        runCatching { entitlements.membership.value?.isMember == true }.getOrDefault(false)

    private val _form = MutableStateFlow(
        // 初值先按当前权益快照算一次：会员进入设置页不该先看到一瞬间的"锁"
        FormState(
            cloudSyncEntitled = runCatching { entitlements.check("cloud_sync").ok }.getOrDefault(false) ||
                (entitlements.membership.value?.isMember == true),
            cloudBuildEntitled = cloudBuildEntitledNow(),
        ),
    )
    val form: StateFlow<FormState> = _form

    /** 已保存内容的快照：判断"有没有未保存的改动"（功能 7）。 */
    private data class SavedSnapshot(
        val providerId: String,
        val baseUrl: String,
        val model: String,
        val contextWindow: Int,
        val protocol: com.mobileagent.llm.ProviderProtocol,
        val apiKey: String = "",
    )

    private var savedSnapshot: SavedSnapshot? = null

    private fun snapshotOf(f: FormState) =
        SavedSnapshot(f.providerId, f.baseUrl.trim(), f.model.trim(), f.contextWindow, f.protocol, f.apiKeyInput)

    /**
     * 有未保存改动吗？只统计"点保存才会落盘"的字段（供应商/地址/模型/上下文窗口/新填的 Key）；
     * 开关类（自动压缩、提示音、权限模式、协议）是即改即存，不算未保存。
     */
    val hasUnsavedChanges: StateFlow<Boolean> = _form
        .map { f ->
            val s = savedSnapshot ?: return@map false
            f.providerId != s.providerId ||
                f.baseUrl.trim() != s.baseUrl ||
                f.model.trim() != s.model ||
                f.contextWindow != s.contextWindow ||
                f.protocol != s.protocol ||
                f.apiKeyInput != s.apiKey
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _message = MutableSharedFlow<String>()
    val message: SharedFlow<String> = _message

    init {
        _accountEmail.value = account.email()
        // 切换账号后邮箱要跟着变（真机 bug：头像换了、邮箱还停在旧账号）。
        viewModelScope.launch {
            account.accountEmail.collect { _accountEmail.value = it }
        }
        viewModelScope.launch {
            loadFromStore()
        }
        // 2026-10-30：记忆开关的可观察状态（供「我的」副标题/记忆页开关使用，避免异步加载跳变）
        viewModelScope.launch {
            settings.settings.collect { s -> _memoryEnabled.value = s.memoryEnabled }
        }
        refreshMemory()
        // 云同步状态（忙碌/最近一次结果）同步到表单，供设置页展示
        viewModelScope.launch {
            cloudSync.status.collect { st ->
                _form.update {
                    it.copy(cloudBusy = st.busy, cloudStatus = st.summary, cloudStatusAt = st.at)
                }
            }
        }
        // 云同步是会员专属（2026-10-28）：权益快照 + 会员态（/ent/membership）任一放行即可。
        // 快照过期时补一次拉取（心跳也会续期；进入设置页时用户不该看到"永久的锁"）。
        viewModelScope.launch {
            entitlements.snapshot.collect {
                _form.update {
                    it.copy(
                        cloudSyncEntitled = cloudSyncEntitledNow(),
                        cloudBuildEntitled = cloudBuildEntitledNow(),
                    )
                }
            }
        }
        viewModelScope.launch {
            entitlements.membership.collect {
                _form.update {
                    it.copy(
                        cloudSyncEntitled = cloudSyncEntitledNow(),
                        cloudBuildEntitled = cloudBuildEntitledNow(),
                    )
                }
            }
        }
        viewModelScope.launch {
            val snap = entitlements.snapshot.value
            if (snap == null || !snap.isFresh()) runCatching { entitlements.refresh() }
            if (entitlements.membership.value == null) runCatching { entitlements.refreshMembership() }
            _form.update {
                it.copy(
                    cloudSyncEntitled = cloudSyncEntitledNow(),
                    cloudBuildEntitled = cloudBuildEntitledNow(),
                )
            }
        }
    }

    // ---------- 云同步（三期，默认全关；打开才上传） ----------

    /** 打开/关闭某类云同步；打开时立即跑一轮（用户要求：开关是上传的前置条件）。 */
    fun setCloudSync(category: String, enabled: Boolean) {
        // 会员门禁（2026-10-28）：非会员**只能关不能开**（关闭是清理旧状态，不该被锁死）。
        if (!CloudSyncMembershipUi.shouldAllowToggle(_form.value.cloudSyncEntitled, enabled)) {
            _message.tryEmit(CloudSyncMembershipUi.LOCK_HINT)
            return
        }
        viewModelScope.launch {
            when (category) {
                "skills" -> settings.setCloudSyncSkills(enabled)
                "mcp" -> settings.setCloudSyncMcp(enabled)
                "memory" -> settings.setCloudSyncMemory(enabled)
                "conversations" -> settings.setCloudSyncConversations(enabled)
                "auto" -> settings.setCloudSyncAuto(enabled)
            }
            _form.update {
                when (category) {
                    "skills" -> it.copy(cloudSyncSkills = enabled)
                    "mcp" -> it.copy(cloudSyncMcp = enabled)
                    "memory" -> it.copy(cloudSyncMemory = enabled)
                    "auto" -> it.copy(cloudSyncAuto = enabled)
                    else -> it.copy(cloudSyncConversations = enabled)
                }
            }
            if (enabled) {
                _message.tryEmit("正在同步…")
                _message.tryEmit(cloudSync.syncNow())
            } else {
                _message.tryEmit("已关闭。账号里已有的备份仍保留，重新打开会继续同步")
            }
        }
    }

    /**
     * 重新读一遍本机设置（2026-11-03 用户反馈：数据同步页开关已开，账号页仍显示未开启）。
     * 账号页每次进入时调用，保证显示的是刚保存的真实开关，而不是旧快照。
     */
    fun refreshCloudSyncState() {
        viewModelScope.launch { runCatching { loadFromStore() } }
    }

    /**
     * 从本机存储重读表单（2026-11-04 配置页 A）：
     * 「模型与渠道」列表页在从详情页返回时调用，保证"当前在用/已配置"是刚保存的真实状态，
     * 而不是列表页 ViewModel 里上一次残留的表单。
     */
    fun reloadFromStore() {
        viewModelScope.launch { runCatching { loadFromStore() } }
    }

    // ---------- 订阅套餐额度（2026-11-04 P1） ----------

    /** 详情页「额度」卡片的状态（只有支持在线查询的供应商才会用到）。 */
    data class UsageState(
        val loading: Boolean = false,
        val windows: List<com.mobileagent.data.remote.UsageWindow> = emptyList(),
        val error: String? = null,
        val fetchedAt: Long = 0L,
    )

    private val _usage = MutableStateFlow(UsageState())
    val usage: StateFlow<UsageState> = _usage

    /**
     * 手动查询当前供应商的订阅额度（OpenCode Go）。不消耗模型额度；
     * 失败只更新错误文案，不影响聊天；重复点按会忽略进行中的请求。
     */
    fun querySubscriptionUsage(providerId: String) {
        if (!com.mobileagent.data.remote.SubscriptionUsageClient.supports(providerId)) return
        if (_usage.value.loading) return
        _usage.value = _usage.value.copy(loading = true, error = null)
        viewModelScope.launch {
            subscriptionUsage.query(providerId)
                .onSuccess { result ->
                    _usage.value = UsageState(
                        windows = result.windows,
                        fetchedAt = result.fetchedAt,
                    )
                }
                .onFailure { t ->
                    _usage.value = _usage.value.copy(
                        loading = false,
                        error = t.message?.takeIf { it.isNotBlank() } ?: "查询额度失败，请稍后重试",
                    )
                }
        }
    }

    // ---------- Claude Code 订阅账号（2026-11-04 P2） ----------

    /** 详情页 Claude 账号卡片的状态（登录/额度/错误）。 */
    data class ClaudeLoginState(
        val linked: Boolean = false,
        val busy: Boolean = false,
        val email: String = "",
        val plan: String = "",
        val expiresAt: Long = 0L,
        /** 非空 = 需要打开浏览器完成授权（UI 消费后调 [consumeClaudeLoginUrl] 清掉，避免重复打开）。 */
        val pendingUrl: String? = null,
        val error: String? = null,
        val usageLoading: Boolean = false,
        val usage: List<com.mobileagent.data.remote.ClaudeOAuth.UsageWindow> = emptyList(),
        val usageError: String? = null,
    )

    private val _claude = MutableStateFlow(ClaudeLoginState())
    val claude: StateFlow<ClaudeLoginState> = _claude
    private var pendingClaudeChallenge: com.mobileagent.data.remote.ClaudeOAuth.CodeChallenge? = null

    /** 载入 Claude 账号状态（进详情页时调用）。 */
    fun refreshClaudeAccount() {
        viewModelScope.launch {
            val tokens = runCatching { claudeAccount.account() }.getOrNull()
            _claude.update {
                it.copy(
                    linked = tokens != null,
                    email = tokens?.accountEmail.orEmpty(),
                    plan = tokens?.plan.orEmpty(),
                    expiresAt = tokens?.expiresAt ?: 0L,
                )
            }
        }
    }

    /** 开始登录：生成 PKCE + 授权 URL，UI 打开浏览器。 */
    fun startClaudeLogin() {
        val challenge = com.mobileagent.data.remote.ClaudeOAuth.newChallenge()
        pendingClaudeChallenge = challenge
        _claude.update {
            it.copy(
                pendingUrl = com.mobileagent.data.remote.ClaudeOAuth.buildAuthorizeUrl(challenge),
                error = null,
            )
        }
    }

    /** UI 已打开浏览器（或用户取消）：清掉一次性 URL。 */
    fun consumeClaudeLoginUrl() {
        _claude.update { it.copy(pendingUrl = null) }
    }

    /** 用户在网页授权后把 code 粘贴回来，完成登录。 */
    fun finishClaudeLogin(pasted: String) {
        val challenge = pendingClaudeChallenge
        if (challenge == null) {
            _message.tryEmit("请先点「登录 Claude」打开授权页，再把 code 粘贴回来")
            return
        }
        if (_claude.value.busy) return
        _claude.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            claudeAccount.login(pasted, challenge)
                .onSuccess { tokens ->
                    pendingClaudeChallenge = null
                    _claude.update {
                        it.copy(
                            busy = false,
                            linked = true,
                            email = tokens.accountEmail,
                            plan = tokens.plan,
                            expiresAt = tokens.expiresAt,
                            error = null,
                        )
                    }
                    refreshLinkedAccountIds()
                    _message.emit("Claude 账号已登录")
                }
                .onFailure { t ->
                    _claude.update {
                        it.copy(busy = false, error = t.message?.takeIf { b -> b.isNotBlank() } ?: "登录失败，请重试")
                    }
                }
        }
    }

    fun logoutClaude() {
        viewModelScope.launch {
            runCatching { claudeAccount.clear() }
            pendingClaudeChallenge = null
            _claude.value = ClaudeLoginState()
            refreshLinkedAccountIds()
            _message.emit("已退出 Claude 账号")
        }
    }

    /** 查询 Claude 的 5 小时/周额度（不消耗模型额度）。 */
    fun queryClaudeUsage() {
        if (_claude.value.usageLoading) return
        _claude.update { it.copy(usageLoading = true, usageError = null) }
        viewModelScope.launch {
            claudeAccount.usage()
                .onSuccess { windows ->
                    _claude.update { it.copy(usageLoading = false, usage = windows, usageError = null) }
                }
                .onFailure { t ->
                    _claude.update {
                        it.copy(
                            usageLoading = false,
                            usageError = t.message?.takeIf { b -> b.isNotBlank() } ?: "查询额度失败",
                        )
                    }
                }
        }
    }

    private suspend fun refreshLinkedAccountIds() {
        val linked = runCatching {
            buildSet {
                if (claudeAccount.linked()) add("claude_code")
                if (chatGptAccount.linked()) add("chatgpt_codex")
                if (copilotAccount.linked()) add("copilot")
                if (geminiAccount.linked()) add("gemini_cli")
            }
        }.getOrDefault(emptySet())
        _form.update { it.copy(linkedAccountIds = linked) }
    }

    // ---------- ChatGPT / Codex 订阅账号（2026-11-04 P2，设备码登录） ----------

    data class ChatGptLoginState(
        val linked: Boolean = false,
        val busy: Boolean = false,
        val email: String = "",
        val plan: String = "",
        /** 设备码登录：网页里要输入的 user code / 授权链接。 */
        val userCode: String = "",
        val verificationUrl: String = "",
        val waiting: Boolean = false,
        val error: String? = null,
        val usageLoading: Boolean = false,
        val usage: List<com.mobileagent.data.remote.ChatGptOAuth.UsageWindow> = emptyList(),
        val usageError: String? = null,
    )

    private val _chatGpt = MutableStateFlow(ChatGptLoginState())
    val chatGpt: StateFlow<ChatGptLoginState> = _chatGpt
    private var chatGptLoginJob: kotlinx.coroutines.Job? = null

    fun refreshChatGptAccount() {
        viewModelScope.launch {
            val account = runCatching { chatGptAccount.account() }.getOrNull()
            _chatGpt.update {
                it.copy(
                    linked = account != null,
                    email = account?.email.orEmpty(),
                    plan = account?.planType.orEmpty(),
                )
            }
        }
    }

    /** 设备码登录第一步：拿 user code，UI 展示并打开授权页；随后自动轮询。 */
    fun startChatGptLogin() {
        if (_chatGpt.value.busy) return
        chatGptLoginJob?.cancel()
        _chatGpt.update { it.copy(busy = true, error = null, userCode = "", verificationUrl = "") }
        viewModelScope.launch {
            chatGptAccount.startDeviceLogin()
                .onSuccess { device ->
                    val url = device.verificationUriComplete.takeIf { it.isNotBlank() }
                        ?: device.verificationUri
                    _chatGpt.update {
                        it.copy(
                            busy = false,
                            userCode = device.userCode,
                            verificationUrl = url,
                            waiting = true,
                            error = null,
                        )
                    }
                    chatGptLoginJob = viewModelScope.launch {
                        chatGptAccount.pollDeviceLogin(device) {
                            _chatGpt.update { it.copy(waiting = true) }
                        }.onSuccess { tokens ->
                            _chatGpt.update {
                                it.copy(
                                    linked = true,
                                    waiting = false,
                                    userCode = "",
                                    verificationUrl = "",
                                    email = tokens.email,
                                    plan = tokens.planType,
                                    error = null,
                                )
                            }
                            refreshLinkedAccountIds()
                            _message.emit("ChatGPT 账号已登录")
                        }.onFailure { t ->
                            _chatGpt.update {
                                it.copy(
                                    waiting = false,
                                    error = t.message?.takeIf { b -> b.isNotBlank() } ?: "登录失败，请重试",
                                )
                            }
                        }
                    }
                }
                .onFailure { t ->
                    _chatGpt.update {
                        it.copy(
                            busy = false,
                            waiting = false,
                            error = t.message?.takeIf { b -> b.isNotBlank() } ?: "获取登录码失败，请重试",
                        )
                    }
                }
        }
    }

    fun cancelChatGptLogin() {
        chatGptLoginJob?.cancel()
        chatGptLoginJob = null
        _chatGpt.update { it.copy(waiting = false, userCode = "", verificationUrl = "") }
    }

    fun logoutChatGpt() {
        chatGptLoginJob?.cancel()
        viewModelScope.launch {
            runCatching { chatGptAccount.clear() }
            _chatGpt.value = ChatGptLoginState()
            refreshLinkedAccountIds()
            _message.emit("已退出 ChatGPT 账号")
        }
    }

    fun queryChatGptUsage() {
        if (_chatGpt.value.usageLoading) return
        _chatGpt.update { it.copy(usageLoading = true, usageError = null) }
        viewModelScope.launch {
            chatGptAccount.usage()
                .onSuccess { windows ->
                    _chatGpt.update { it.copy(usageLoading = false, usage = windows, usageError = null) }
                }
                .onFailure { t ->
                    _chatGpt.update {
                        it.copy(
                            usageLoading = false,
                            usageError = t.message?.takeIf { b -> b.isNotBlank() } ?: "查询额度失败",
                        )
                    }
                }
        }
    }

    // ---------- GitHub Copilot 订阅账号（2026-11-04 P2，设备码登录） ----------

    data class CopilotLoginState(
        val linked: Boolean = false,
        val busy: Boolean = false,
        val login: String = "",
        val plan: String = "",
        val userCode: String = "",
        val verificationUrl: String = "",
        val waiting: Boolean = false,
        val error: String? = null,
        val usageLoading: Boolean = false,
        val usage: List<com.mobileagent.data.remote.GitHubCopilotOAuth.UsageWindow> = emptyList(),
        val usageError: String? = null,
    )

    private val _copilot = MutableStateFlow(CopilotLoginState())
    val copilot: StateFlow<CopilotLoginState> = _copilot
    private var copilotLoginJob: kotlinx.coroutines.Job? = null

    fun refreshCopilotAccount() {
        viewModelScope.launch {
            val account = runCatching { copilotAccount.account() }.getOrNull()
            _copilot.update {
                it.copy(
                    linked = account != null,
                    login = account?.login.orEmpty(),
                    plan = account?.plan.orEmpty(),
                )
            }
        }
    }

    fun startCopilotLogin() {
        if (_copilot.value.busy) return
        copilotLoginJob?.cancel()
        _copilot.update { it.copy(busy = true, error = null, userCode = "", verificationUrl = "") }
        viewModelScope.launch {
            copilotAccount.startDeviceLogin()
                .onSuccess { device ->
                    _copilot.update {
                        it.copy(
                            busy = false,
                            userCode = device.userCode,
                            verificationUrl = device.verificationUri,
                            waiting = true,
                            error = null,
                        )
                    }
                    copilotLoginJob = viewModelScope.launch {
                        copilotAccount.pollDeviceLogin(device) {
                            _copilot.update { it.copy(waiting = true) }
                        }.onSuccess { account ->
                            _copilot.update {
                                it.copy(
                                    linked = true,
                                    waiting = false,
                                    userCode = "",
                                    verificationUrl = "",
                                    login = account.login,
                                    plan = account.plan,
                                    error = null,
                                )
                            }
                            refreshLinkedAccountIds()
                            _message.emit("GitHub Copilot 账号已登录")
                        }.onFailure { t ->
                            _copilot.update {
                                it.copy(
                                    waiting = false,
                                    error = t.message?.takeIf { b -> b.isNotBlank() } ?: "登录失败，请重试",
                                )
                            }
                        }
                    }
                }
                .onFailure { t ->
                    _copilot.update {
                        it.copy(
                            busy = false,
                            waiting = false,
                            error = t.message?.takeIf { b -> b.isNotBlank() } ?: "获取登录码失败，请重试",
                        )
                    }
                }
        }
    }

    fun cancelCopilotLogin() {
        copilotLoginJob?.cancel()
        copilotLoginJob = null
        _copilot.update { it.copy(waiting = false, userCode = "", verificationUrl = "") }
    }

    fun logoutCopilot() {
        copilotLoginJob?.cancel()
        viewModelScope.launch {
            runCatching { copilotAccount.clear() }
            _copilot.value = CopilotLoginState()
            refreshLinkedAccountIds()
            _message.emit("已退出 GitHub Copilot 账号")
        }
    }

    fun queryCopilotUsage() {
        if (_copilot.value.usageLoading) return
        _copilot.update { it.copy(usageLoading = true, usageError = null) }
        viewModelScope.launch {
            copilotAccount.usage()
                .onSuccess { windows ->
                    _copilot.update { it.copy(usageLoading = false, usage = windows, usageError = null) }
                }
                .onFailure { t ->
                    _copilot.update {
                        it.copy(
                            usageLoading = false,
                            usageError = t.message?.takeIf { b -> b.isNotBlank() } ?: "查询额度失败",
                        )
                    }
                }
        }
    }

    // ---------- Gemini CLI 订阅账号（2026-11-04 P2，Google OAuth + loopback 回调） ----------

    data class GeminiLoginState(
        val linked: Boolean = false,
        val busy: Boolean = false,
        val email: String = "",
        /** 非空 = UI 需要打开浏览器完成授权；消费后调 [consumeGeminiAuthUrl] 清掉。 */
        val authUrl: String? = null,
        val waiting: Boolean = false,
        val error: String? = null,
        val usageLoading: Boolean = false,
        val usage: List<com.mobileagent.data.remote.GeminiOAuth.UsageWindow> = emptyList(),
        val usageError: String? = null,
    )

    private val _gemini = MutableStateFlow(GeminiLoginState())
    val gemini: StateFlow<GeminiLoginState> = _gemini
    private var geminiLoginJob: kotlinx.coroutines.Job? = null

    fun refreshGeminiAccount() {
        viewModelScope.launch {
            val account = runCatching { geminiAccount.account() }.getOrNull()
            _gemini.update {
                it.copy(linked = account != null, email = account?.email.orEmpty())
            }
        }
    }

    /** 起本地回调服务 + 生成授权 URL；UI 打开浏览器后自动等待回跳。 */
    fun startGeminiLogin() {
        if (_gemini.value.busy) return
        geminiLoginJob?.cancel()
        _gemini.update { it.copy(busy = true, error = null, authUrl = null, waiting = false) }
        viewModelScope.launch {
            geminiAccount.startLogin()
                .onSuccess { session ->
                    _gemini.update {
                        it.copy(busy = false, authUrl = session.authUrl, waiting = true)
                    }
                    geminiLoginJob = viewModelScope.launch {
                        geminiAccount.awaitLogin()
                            .onSuccess { tokens ->
                                _gemini.update {
                                    it.copy(
                                        linked = true,
                                        waiting = false,
                                        email = tokens.email,
                                        authUrl = null,
                                        error = null,
                                    )
                                }
                                refreshLinkedAccountIds()
                                _message.emit("Gemini 账号已登录")
                            }
                            .onFailure { t ->
                                _gemini.update {
                                    it.copy(
                                        waiting = false,
                                        authUrl = null,
                                        error = t.message?.takeIf { b -> b.isNotBlank() } ?: "登录失败，请重试",
                                    )
                                }
                            }
                    }
                }
                .onFailure { t ->
                    _gemini.update {
                        it.copy(
                            busy = false,
                            waiting = false,
                            error = t.message?.takeIf { b -> b.isNotBlank() } ?: "准备登录失败，请重试",
                        )
                    }
                }
        }
    }

    /** UI 已打开浏览器（或用户取消）：清掉一次性授权 URL，避免重复打开。 */
    fun consumeGeminiAuthUrl() {
        _gemini.update { it.copy(authUrl = null) }
    }

    /** 兜底：系统浏览器打不开 127.0.0.1 时，把地址栏里的完整回调链接粘贴回来。 */
    fun finishGeminiCallback(pasted: String) {
        if (_gemini.value.busy) return
        _gemini.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            geminiAccount.finishWithCallback(pasted)
                .onSuccess { tokens ->
                    geminiLoginJob?.cancel()
                    _gemini.update {
                        it.copy(
                            busy = false,
                            linked = true,
                            waiting = false,
                            email = tokens.email,
                            authUrl = null,
                            error = null,
                        )
                    }
                    refreshLinkedAccountIds()
                    _message.emit("Gemini 账号已登录")
                }
                .onFailure { t ->
                    _gemini.update {
                        it.copy(
                            busy = false,
                            error = t.message?.takeIf { b -> b.isNotBlank() } ?: "登录失败，请重试",
                        )
                    }
                }
        }
    }

    fun cancelGeminiLogin() {
        geminiLoginJob?.cancel()
        geminiLoginJob = null
        runCatching { geminiAccount.cancelLogin() }
        _gemini.update { it.copy(waiting = false, authUrl = null) }
    }

    fun logoutGemini() {
        geminiLoginJob?.cancel()
        viewModelScope.launch {
            runCatching { geminiAccount.clear() }
            _gemini.value = GeminiLoginState()
            refreshLinkedAccountIds()
            _message.emit("已退出 Gemini 账号")
        }
    }

    fun queryGeminiUsage() {
        if (_gemini.value.usageLoading) return
        _gemini.update { it.copy(usageLoading = true, usageError = null) }
        viewModelScope.launch {
            geminiAccount.usage()
                .onSuccess { windows ->
                    _gemini.update { it.copy(usageLoading = false, usage = windows, usageError = null) }
                }
                .onFailure { t ->
                    _gemini.update {
                        it.copy(
                            usageLoading = false,
                            usageError = t.message?.takeIf { b -> b.isNotBlank() } ?: "查询额度失败",
                        )
                    }
                }
        }
    }

    /** 手动「立即同步」（跑一遍所有已开启的类别）。 */
    fun syncCloudNow() {        // 会员门禁：非会员不发起同步（页面按钮已禁用，这里是防御性兜底）。
        if (!_form.value.cloudSyncEntitled) {
            _message.tryEmit(CloudSyncMembershipUi.LOCK_HINT)
            return
        }
        viewModelScope.launch {
            _message.tryEmit("正在同步…")
            _message.tryEmit(cloudSync.syncNow())
        }
    }

    private suspend fun loadFromStore() {
        // F1-4 收尾（2026-11-04）：老数据的全局手动窗口 → 当前供应商档案。
        // App.onCreate 启动时已迁一次；这里兜底（幂等、失败不阻塞设置页）。
        // 兜底很关键：否则升级后马上打开设置页时，表单可能还读到旧全局值/0，
        // 用户随手保存就会把手动窗口洗掉。
        runCatching { settings.migrateContextWindowToProfiles() }
        val s = settings.settings.first()
        val key = settings.getApiKey(s.providerId)
        val cache = settings.modelCache(s.providerId)
        val (effective, effectiveSource) = settings.effectiveContextWindowWithSource()
        val overrides = settings.allModelOverrides()
        val profiles = settings.allProfiles()
        val channels = settings.channelsForUi()
        val linkedAccountIds = runCatching {
            buildSet {
                if (claudeAccount.linked()) add("claude_code")
                if (chatGptAccount.linked()) add("chatgpt_codex")
                if (copilotAccount.linked()) add("copilot")
                if (geminiAccount.linked()) add("gemini_cli")
            }
        }.getOrDefault(emptySet())
        _form.update {
            it.copy(
                profiles = profiles,
                providerEntries = entriesFrom(profiles),
                linkedAccountIds = linkedAccountIds,
                channels = channels,
                autoFailover = s.autoFailover,
                providerId = s.providerId,
                baseUrl = s.baseUrl,
                model = s.model,
                protocol = s.protocol,
                hasSavedKey = !key.isNullOrBlank(),
                backupKeyMasks = s.apiKeyMasks.drop(1),
                // 表单里的手动窗口 = **当前供应商档案自己的**窗口（无则 0=自动）；
                // 不再沿用全局旧值（2026-11-04 F1-4：窗口按供应商隔离）。
                contextWindow = profiles[s.providerId]?.contextWindow ?: 0,
                autoCompact = s.autoCompact,
                soundEnabled = s.soundEnabled,
                memoryEnabled = s.memoryEnabled,
                voiceInputEnabled = s.voiceInputEnabled,
                ttsEnabled = s.ttsEnabled,
                ttsAutoSpeak = s.ttsAutoSpeak,
                ttsSpeechRate = s.ttsSpeechRate,
                continuousVoice = s.continuousVoice,
                cloudBuildEnabled = s.cloudBuildEnabled,
                themeId = s.themeId,
                amoled = s.amoled,
                themeMode = s.themeMode,
                overlayEnabled = s.overlayEnabled,
                inlineBrowserPreview = s.inlineBrowserPreview,
                backgroundAppVerify = s.backgroundAppVerify,
                autoReturnOnGate = s.autoReturnOnGate,
                cloudSyncSkills = s.cloudSyncSkills,
                cloudSyncMcp = s.cloudSyncMcp,
                cloudSyncMemory = s.cloudSyncMemory,
                cloudSyncConversations = s.cloudSyncConversations,
                cloudSyncAuto = s.cloudSyncAuto,
                approvalMode = s.approvalMode,
                effectiveWindow = effective,
                effectiveWindowSource = effectiveSource,
                cacheFetchedAt = cache?.fetchedAt ?: 0,
                models = cache?.models ?: emptyList(),
                selectedModels = settings.selectedModelsFor(s.providerId),
                recommended = cache?.recommended,
                overrides = overrides,
                loaded = true,
            )
        }
        savedSnapshot = snapshotOf(_form.value)
    }

    /**
     * 切到某家供应商：**优先用它自己保存过的配置**（地址/协议/上次选的模型），
     * 没有档案才用预设默认值 —— 这样在 DeepSeek 和中转站之间来回切，不用重填一遍。
     */
    fun selectProvider(id: String) {
        val preset = ProviderRegistry.byId(id)
        viewModelScope.launch {
            val profile = settings.allProfiles()[id]
            val (baseUrl, protocol, model) = ProviderProfiles.resolve(
                profile = profile,
                presetBaseUrl = preset.baseUrl,
                presetProtocol = preset.protocol,
                presetModel = preset.defaultModel,
            )
            val key = settings.getApiKey(id)
            val backupMasks = settings.getApiKeys(id).drop(1)
                .map { com.mobileagent.data.settings.ApiKeyCodec.mask(it) }
            val cache = settings.modelCache(id)
            val overrides = settings.allModelOverrides()
            // 选中供应商的"会生效"窗口：模型自定义 > 该供应商档案 > 接口返回 > 供应商默认
            // （在该家自己的口径下计算，不再拿当前生效供应商的值来估）
            val (effective, effectiveSource) = settings.effectiveContextWindowWithSource(id, model)
            _form.update {
                it.copy(
                    providerId = id,
                    baseUrl = baseUrl,
                    model = model,
                    protocol = protocol,
                    apiKeyInput = key.orEmpty(),
                    testResult = null,
                    syncError = null,
                    hasSavedKey = !key.isNullOrBlank(),
                    backupKeyMasks = backupMasks,
                    models = cache?.models ?: emptyList(),
                    selectedModels = settings.selectedModelsFor(id),
                    recommended = cache?.recommended,
                    cacheFetchedAt = cache?.fetchedAt ?: 0,
                    overrides = overrides,
                    // 表单里的手动窗口 = 选中供应商档案自己的窗口（无则 0=自动），
                    // 不能沿用上一家/全局值（2026-11-04 F1-4）。
                    contextWindow = profile?.contextWindow ?: 0,
                    effectiveWindow = effective,
                    effectiveWindowSource = effectiveSource,
                )
            }
        }
    }

    /**
     * 新增一份**独立的**自定义配置（多个中转站互不覆盖）：
     * 生成一个新 id（custom_2、custom_3…）并存一份空档案，随后切到它。
     */
    fun addCustomProfile(onAdded: ((String) -> Unit)? = null) {
        viewModelScope.launch {
            val id = ProviderRegistry.nextCustomId(settings.allProfiles().keys)
            settings.saveProfile(ProviderProfile(providerId = id))
            val profiles = settings.allProfiles()
            _form.update { it.copy(profiles = profiles, providerEntries = entriesFrom(profiles)) }
            selectProvider(id)
            // 配置页 A：列表页加完直接进详情页，省一步"再点一次"
            onAdded?.invoke(id)
            _message.emit("已新增一份自定义配置：填地址（和 Key）后点「保存」")
        }
    }

    /** 删除一份自定义配置（连同它的 Key）。删掉当前生效的那家时，自动切到另一家。 */
    fun deleteProfile(id: String, onDeleted: () -> Unit = {}) {
        viewModelScope.launch {
            val active = settings.settings.first().providerId
            val profilesNow = settings.allProfiles()
            if (active == id) {
                val next = com.mobileagent.data.settings.ProviderProfiles
                    .replacementAfterDelete(profilesNow, id)
                if (next != null) {
                    settings.switchProvider(next.providerId)
                } else {
                    // 没有其它**可用**配置了：必须清空全局地址/模型，
                    // 否则列表会把旧值重新当成"已配置"，顶部仍显示刚删掉的供应商。
                    settings.clearActiveProviderConfig()
                }
            }
            settings.deleteProfile(id)
            val profiles = settings.allProfiles()
            _form.update { it.copy(profiles = profiles, providerEntries = entriesFrom(profiles)) }
            selectProvider(settings.settings.first().providerId)
            _message.emit("已删除该配置")
            onDeleted()
        }
    }

    /**
     * 批量删除多份配置（用户反馈 2026-11-12：供应商一多只能一个个删）。
     *
     * 关键点：**替补只能从"不在删除名单里"的配置中选**。
     * 逐个调 deleteProfile 会有顺序问题——先删的那家可能把"马上也要被删的"选成替补，
     * 结果列表短暂切到一个已删除的供应商（顶部显示幽灵卡片）。
     */
    fun deleteProfiles(ids: Set<String>) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            val active = settings.settings.first().providerId
            val profilesNow = settings.allProfiles()
            if (active in ids) {
                // 只在幸存者里找替补（纯逻辑在 ProviderProfiles，有单测）
                val next = com.mobileagent.data.settings.ProviderProfiles
                    .replacementAfterBatchDelete(profilesNow, ids)
                if (next != null) {
                    settings.switchProvider(next.providerId)
                } else {
                    settings.clearActiveProviderConfig()
                }
            }
            ids.forEach { settings.deleteProfile(it) }
            val profiles = settings.allProfiles()
            _form.update { it.copy(profiles = profiles, providerEntries = entriesFrom(profiles)) }
            selectProvider(settings.settings.first().providerId)
            _message.emit("已删除 ${ids.size} 个配置")
        }
    }

    /** 供应商下拉项：12 个预设（已保存过的标注「已配置」）+ 用户新增的多份自定义配置。 */
    private fun entriesFrom(profiles: Map<String, ProviderProfile>): List<Pair<String, String>> {
        val presetIds = ProviderRegistry.presets.map { it.id }.toSet()
        val base = ProviderRegistry.presets.map { preset ->
            val profile = profiles[preset.id]
            val label = when {
                profile == null -> preset.label
                ProviderRegistry.isCustomId(preset.id) -> ProviderProfiles.labelFor(profile, preset.label)
                else -> preset.label + "（已配置）"
            }
            preset.id to label
        }
        val extra = profiles.keys
            .filter { it !in presetIds && ProviderRegistry.isCustomId(it) }
            .sorted()
            .map { id -> id to ProviderProfiles.labelFor(profiles.getValue(id), ProviderRegistry.byId(id).label) }
        return base + extra
    }

    /**
     * 协议**只改表单**，保存时才落盘。
     *
     * 以前这里会立即调用 setProtocol()，而协议 chip 只在「自定义」供应商下显示 ——
     * 于是「下拉看着是中转站、点了一下协议」会悄悄改掉**当前生效**那家（真机事故：
     * DeepSeek 的协议被改成 OpenAI Responses，请求打到 /v1/responses，卡 100 多秒没反应）。
     */
    fun updateProtocol(protocol: com.mobileagent.llm.ProviderProtocol) {
        _form.update { it.copy(protocol = protocol) }
    }

    fun updateSoundEnabled(enabled: Boolean) {
        _form.update { it.copy(soundEnabled = enabled) }
        viewModelScope.launch { settings.setSoundEnabled(enabled) }
    }

    fun updateApprovalMode(mode: com.mobileagent.tools.ApprovalMode) {
        _form.update { it.copy(approvalMode = mode) }
        viewModelScope.launch { settings.setApprovalMode(mode) }
    }

    /** 开关执行浮层（"灵动岛"）。 */
    fun updateInlineBrowserPreview(enabled: Boolean) {
        _form.update { it.copy(inlineBrowserPreview = enabled) }
        viewModelScope.launch { settings.setInlineBrowserPreview(enabled) }
    }

    fun updateBackgroundAppVerify(enabled: Boolean) {
        _form.update { it.copy(backgroundAppVerify = enabled) }
        viewModelScope.launch { settings.setBackgroundAppVerify(enabled) }
    }

    fun updateOverlayEnabled(enabled: Boolean) {
        _form.update { it.copy(overlayEnabled = enabled) }
        viewModelScope.launch { settings.setOverlayEnabled(enabled) }
    }

    /** 开关「审批/提问时自动切回 KAI」（默认关：只提醒、不打断）。 */
    fun updateAutoReturnOnGate(enabled: Boolean) {
        _form.update { it.copy(autoReturnOnGate = enabled) }
        viewModelScope.launch { settings.setAutoReturnOnGate(enabled) }
    }

    fun openModelConfig() = _form.update { it.copy(configOpen = true) }

    fun closeModelConfig() = _form.update { it.copy(configOpen = false) }

    /** 保存某个模型的别名 / 上下文覆盖（null 表示清除）。 */
    fun saveModelOverride(modelId: String, displayName: String?, contextWindow: Int?) {
        val f = _form.value
        viewModelScope.launch {
            settings.saveModelOverride(
                f.providerId,
                modelId,
                com.mobileagent.llm.ModelOverride(
                    displayName = displayName?.trim()?.takeIf { it.isNotBlank() },
                    contextWindow = contextWindow?.takeIf { it > 0 },
                    // 用户手动填的窗口必须标 false，否则界面会把来源错标成"自动识别"
                    contextWindowAuto = false,
                ),
            )
            val overrides = settings.allModelOverrides()
            // 该模型在**它所属供应商**口径下的生效窗口（表单里的供应商/model 可能还没保存，
            // 必须显式传，不能落到"当前生效供应商"上）。
            val (effective, source) = settings.effectiveContextWindowWithSource(f.providerId, modelId)
            _form.update {
                it.copy(
                    overrides = overrides,
                    effectiveWindow = effective,
                    effectiveWindowSource = source,
                )
            }
            _message.emit("已保存 $modelId 的配置")
        }
    }

    fun updateBaseUrl(value: String) = _form.update { it.copy(baseUrl = value, saveFeedback = null) }

    fun updateModel(value: String) = _form.update { it.copy(model = value, saveFeedback = null) }

    fun updateApiKey(value: String) = _form.update { it.copy(apiKeyInput = value, saveFeedback = null) }

    fun updateContextWindow(value: String) {
        val parsed = if (value.isBlank()) 0 else value.trim().toIntOrNull() ?: return
        _form.update { it.copy(contextWindow = parsed.coerceIn(0, 2_000_000)) }
    }

    fun updateAutoCompact(enabled: Boolean) {
        _form.update { it.copy(autoCompact = enabled) }
        viewModelScope.launch { settings.setAutoCompact(enabled) }
    }

    /** 真正落盘的动作（保存按钮与「保存并生效」共用）。 */
    /**
     * 保存前的校验（2026-11-15 审计 P0-2.2）：地址/模型必须合法，云供应商还得有 Key；
     * 校验不过就只提示、不落盘，避免把坏配置写进去。
     * @return null = 通过；否则是给用户看的原因。
     */
    private fun validateBeforeSave(f: FormState): String? = com.mobileagent.data.settings.ProviderFormValidation.validate(
        providerId = f.providerId,
        authKind = ProviderRegistry.byId(f.providerId).authKind,
        baseUrl = f.baseUrl,
        model = f.model,
        apiKeyInput = f.apiKeyInput,
        hasSavedKey = f.hasSavedKey,
    )

    private suspend fun applySave(f: FormState): Boolean {
        validateBeforeSave(f)?.let { reason ->
            _form.update { it.copy(saveFeedback = reason) }
            _message.emit(reason)
            return false
        }
        _form.update { it.copy(saveFeedback = null) }
        persist(f)
        // 保存后这组值就是真实配置了：如果它正好是刚测试通过的那组，标记「已验证可用」。
        if (lastVerifiedFingerprint == draftFingerprint(f.baseUrl, f.model, f.apiKeyInput)) {
            runCatching { settings.markProfileVerified(f.providerId, true) }
        }
        settings.setProtocol(f.protocol)
        // 手动窗口只写**表单里这家**供应商的档案（persist 已把它切成当前生效，显式传更稳）
        settings.setContextWindow(f.contextWindow, f.providerId)
        settings.setAutoCompact(f.autoCompact)
        settings.setSoundEnabled(f.soundEnabled)
        settings.setApprovalMode(f.approvalMode)
        return true
    }

    fun save() {
        val f = _form.value
        viewModelScope.launch {
            if (!applySave(f)) return@launch
            savedSnapshot = snapshotOf(f)
            val (effective, source) = settings.effectiveContextWindowWithSource()
            val keyState = settings.settings.first()
            _form.update {
                it.copy(
                    apiKeyInput = f.apiKeyInput,
                    hasSavedKey = keyState.hasApiKey,
                    backupKeyMasks = keyState.apiKeyMasks.drop(1),
                    effectiveWindow = effective,
                    effectiveWindowSource = source,
                )
            }
            _message.emit("已保存")
        }
    }

    /** 功能 7「保存并生效」：保存完成后再离开设置页（跑在 viewModelScope，页面销毁也不会半途而废）。 */
    fun saveThenLeave(action: () -> Unit) {
        val f = _form.value
        viewModelScope.launch {
            if (!applySave(f)) return@launch
            savedSnapshot = snapshotOf(f)
            val (effective, source) = settings.effectiveContextWindowWithSource()
            val keyState = settings.settings.first()
            _form.update {
                it.copy(
                    apiKeyInput = f.apiKeyInput,
                    hasSavedKey = keyState.hasApiKey,
                    backupKeyMasks = keyState.apiKeyMasks.drop(1),
                    effectiveWindow = effective,
                    effectiveWindowSource = source,
                )
            }
            _message.emit("已保存并生效")
            action()
        }
    }

    /** 功能 7「不保存」：丢弃本次全部改动（重新从存储读取）后离开。 */
    fun discardThenLeave(action: () -> Unit) {
        viewModelScope.launch {
            loadFromStore()
            action()
        }
    }

    fun clearApiKey() {
        val f = _form.value
        viewModelScope.launch {
            settings.save(f.providerId, f.baseUrl, f.model, apiKey = "")
            val keyState = settings.settings.first()
            _form.update {
                it.copy(
                    hasSavedKey = keyState.hasApiKey,
                    backupKeyMasks = keyState.apiKeyMasks.drop(1),
                    apiKeyInput = "",
                    testResult = null,
                )
            }
            _message.emit(
                if (keyState.apiKeyMasks.isEmpty()) "已清除该供应商的 API Key"
                else "已清除主 Key（备用 Key 保留）",
            )
        }
    }

    /** 多 Key 第一步：添加一把备用 Key（失败时自动切换用）。 */
    fun addBackupKey(rawKey: String) {
        val f = _form.value
        viewModelScope.launch {
            val added = settings.addBackupApiKey(f.providerId, rawKey)
            if (!added) {
                _message.emit("没有添加：Key 为空或与已有 Key 重复")
                return@launch
            }
            val keyState = settings.settings.first()
            _form.update {
                it.copy(hasSavedKey = keyState.hasApiKey, backupKeyMasks = keyState.apiKeyMasks.drop(1))
            }
            _message.emit("已添加备用 Key，主 Key 失败时会自动切换")
        }
    }

    /** 删除一把备用 Key（backupIndex 从 0 开始，对应 UI 里第 2、3…把）。 */
    fun removeBackupKey(backupIndex: Int) {
        val f = _form.value
        viewModelScope.launch {
            settings.removeApiKeyAt(f.providerId, backupIndex + 1)
            val keyState = settings.settings.first()
            _form.update {
                it.copy(hasSavedKey = keyState.hasApiKey, backupKeyMasks = keyState.apiKeyMasks.drop(1))
            }
        }
    }

    // ---------- 多渠道自动切换（多 Key 第二步） ----------

    fun setAutoFailover(enabled: Boolean) {
        viewModelScope.launch {
            settings.setAutoFailover(enabled)
            _form.update { it.copy(autoFailover = enabled) }
            _message.emit(
                if (enabled) "已开启自动切换：当前渠道不可用时按顺序换下一个"
                else "已关闭自动切换：只使用当前渠道",
            )
        }
    }

    /** 调整渠道顺序（offset = -1 上移 / +1 下移）。当前渠道固定第一，只能调整它后面的备用渠道。 */
    fun moveChannel(providerId: String, offset: Int) {
        val form = _form.value
        if (providerId == form.providerId) return
        val order = form.channels.map { it.providerId }.toMutableList()
        val from = order.indexOf(providerId)
        if (from <= 0) return
        val to = (from + offset).coerceIn(1, order.lastIndex)
        if (to == from) return
        order.removeAt(from)
        order.add(to, providerId)
        viewModelScope.launch {
            settings.setChannelOrder(order)
            _form.update { it.copy(channels = settings.channelsForUi()) }
        }
    }

    fun setChannelEnabled(providerId: String, enabled: Boolean) {
        viewModelScope.launch {
            settings.setChannelEnabled(providerId, enabled)
            _form.update { it.copy(channels = settings.channelsForUi()) }
            _message.emit(
                if (enabled) "已启用该渠道的自动切换"
                else "已停用该渠道（不会自动切过去）",
            )
        }
    }

    /** 给渠道改名（只影响本机展示，便于用户区分"中转站 A/B"）。 */
    fun renameChannel(providerId: String, label: String) {
        viewModelScope.launch {
            settings.setProfileLabel(providerId, label)
            _form.update { it.copy(channels = settings.channelsForUi()) }
        }
    }

    /** 单渠道测试连接（不触发自动切换，失败也只显示在该渠道上）。 */
    fun testChannel(providerId: String) {
        if (_form.value.channelTestingId != null) return
        viewModelScope.launch {
            _form.update {
                it.copy(
                    channelTestingId = providerId,
                    channelTestResults = it.channelTestResults + (providerId to "测试中…"),
                )
            }
            val result = runCatching {
                val config = settings.channelConfig(providerId)
                    ?: throw IllegalStateException("该渠道还没配置好（地址/模型/Key 缺一项）")
                dispatcher.testConnection(config)
            }.getOrNull()
            val text = result?.fold(
                { "✓ 可用" },
                { "✗ " + (it.message ?: "连接失败").take(60) },
            ) ?: "✗ 该渠道还没配置好"
            _form.update {
                it.copy(
                    channelTestingId = null,
                    channelTestResults = it.channelTestResults + (providerId to text),
                )
            }
        }
    }

    fun testConnection() {
        val f = _form.value
        viewModelScope.launch {
            _form.update { it.copy(testing = true, testResult = null) }
            // 2026-11-15 审计 P0-2.2：测试只构造「草稿配置」，不写 DataStore。
            // 以前先 persist 再测，Key 填错会把已经好用的配置覆盖掉（用户实测踩过）。
            val draft = SettingsRepository.LlmDraft(
                baseUrl = f.baseUrl,
                model = f.model,
                apiKey = f.apiKeyInput,
            )
            // 订阅账号也要能"真测"：用与聊天完全相同的配置（OAuth token / 额外头 / Code Assist 项目）
            val preset = ProviderRegistry.byId(f.providerId)
            val config = settings.configFor(f.providerId, draft)
            val result = if (config != null) {
                dispatcher.testConnection(config)
            } else {
                val reason = if (preset.authKind != com.mobileagent.llm.ProviderAuth.API_KEY &&
                    f.providerId !in f.linkedAccountIds
                ) {
                    "请先在上方登录订阅账号，再点测试连接"
                } else {
                    "配置不完整（地址 / 模型 / Key 有缺项），请先填好再测试"
                }
                Result.failure(IllegalStateException(reason))
            }
            // 测试成功只记下"这组值测过"，等用户真的点保存时再标记已验证（不写坏已保存的配置）。
            if (result.isSuccess) {
                lastVerifiedFingerprint = draftFingerprint(f.baseUrl, f.model, f.apiKeyInput)
            }
            _form.update {
                it.copy(
                    testing = false,
                    testResult = result.fold({ ok -> "✓ $ok" }, { err -> "✗ ${err.message}" }),
                    // 测试不再落盘：输入框里的 Key 保留，方便用户看清自己测的是哪把 Key。
                    hasSavedKey = it.hasSavedKey,
                )
            }
        }
    }

    /** 上次「测试连接」通过的那组值；保存时值没变才标记「已验证可用」。 */
    private var lastVerifiedFingerprint: String? = null

    private fun draftFingerprint(baseUrl: String, model: String, apiKeyInput: String): String =
        baseUrl.trim() + "|" + model.trim() + "|" + apiKeyInput.trim()

    /** 从官方 /models 拉取最新模型列表，并自动挑出最新对话模型作为推荐。 */
    fun syncModels() {
        val f = _form.value
        if (f.syncing) return
        viewModelScope.launch {
            _form.update { it.copy(syncing = true, syncError = null) }
            val apiKey = f.apiKeyInput.ifBlank { settings.getApiKey(f.providerId).orEmpty() }
            val result = modelListClient.fetch(f.baseUrl, apiKey)
            result.fold(
                onSuccess = { models ->
                    val recommended = ModelHeuristics.pickLatest(models)?.id
                    val cache = ModelCache(
                        providerId = f.providerId,
                        models = models,
                        recommended = recommended,
                        fetchedAt = System.currentTimeMillis(),
                    )
                    settings.saveModelCache(cache)
                    val adoptRecommended = f.model.isBlank() || !models.any { it.id == f.model }
                    _form.update {
                        it.copy(
                            syncing = false,
                            models = models,
                            recommended = recommended,
                            cacheFetchedAt = cache.fetchedAt,
                            model = if (adoptRecommended && recommended != null) recommended else it.model,
                            syncError = null,
                        )
                    }
                    _message.emit("已同步 ${models.size} 个模型" + (recommended?.let { "，最新：$it" } ?: ""))
                },
                onFailure = { error ->
                    _form.update { it.copy(syncing = false, syncError = error.message ?: "同步失败") }
                },
            )
        }
    }

    fun openPicker() = _form.update { it.copy(pickerOpen = true, pickerQuery = "") }

    fun closePicker() = _form.update { it.copy(pickerOpen = false) }

    fun updatePickerQuery(value: String) = _form.update { it.copy(pickerQuery = value) }

    fun pickModel(id: String) {
        _form.update { f ->
            f.copy(
                model = id,
                pickerOpen = false,
                // 选了当前模型但没在勾选列表里 → 自动加进去，避免"选了却看不见"
                selectedModels = if (f.selectedModels.isEmpty()) f.selectedModels
                else (f.selectedModels + id).distinct(),
            )
        }
        viewModelScope.launch {
            val f = _form.value
            if (f.selectedModels.isNotEmpty()) settings.setSelectedModels(f.providerId, f.selectedModels)
        }
    }

    /**
     * 勾选/取消勾选"聊天模型面板要显示哪些模型"。
     *
     * 语义：从未勾选过（空列表）= 全部显示；第一次取消勾选会把"全部"物化成明确列表，
     * 之后只显示勾选的那些。若把最后一个也取消，回退成"全部显示"（避免聊天页没模型可选）。
     */
    fun toggleSelectedModel(id: String) {
        _form.update { f ->
            val current = if (f.selectedModels.isEmpty()) f.models.map { it.id } else f.selectedModels
            val next = if (id in current) current - id else current + id
            f.copy(selectedModels = if (next.isEmpty()) emptyList() else next)
        }
        viewModelScope.launch {
            val f = _form.value
            settings.setSelectedModels(f.providerId, f.selectedModels)
        }
    }

    /** 全选（= 恢复显示全部：空列表语义）。 */
    fun selectAllModels() {
        _form.update { it.copy(selectedModels = emptyList()) }
        viewModelScope.launch {
            settings.setSelectedModels(_form.value.providerId, emptyList())
        }
    }

    fun clearConversation() {
        viewModelScope.launch {
            val id = settings.activeConversationId.first()
                ?: conversations.ensureConversation(null)
            conversations.clearAll(id)
            conversations.clearSummary(id)
            _message.emit("已清空当前会话的消息与摘要")
        }
    }

    private suspend fun persist(f: FormState) {
        settings.save(
            providerId = f.providerId,
            baseUrl = f.baseUrl,
            model = f.model,
            apiKey = if (f.apiKeyInput.isNotBlank()) f.apiKeyInput else null,
        )
    }
}
