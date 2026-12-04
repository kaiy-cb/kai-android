package com.mobileagent.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mobileagent.agent.AgentLevel
import com.mobileagent.llm.ChannelRoute
import com.mobileagent.llm.LlmConfig
import com.mobileagent.llm.ModelCache
import com.mobileagent.llm.ModelInfo
import com.mobileagent.llm.ModelOverride
import com.mobileagent.llm.ProviderProtocol
import com.mobileagent.llm.ProviderRegistry
import com.mobileagent.llm.ReasoningEffort
import com.mobileagent.security.KeystoreStore
import com.mobileagent.tools.ApprovalMode
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

data class AppSettings(
    val providerId: String = "deepseek",
    val baseUrl: String = "https://api.deepseek.com/v1",
    val model: String = "deepseek-v4-pro",
    val protocol: ProviderProtocol = ProviderProtocol.OPENAI,
    /**
     * 全局手动上下文窗口（token）。**仅作老数据兼容**：2026-11-04 起手动窗口按供应商存进
     * `ProviderProfile.contextWindow`；App 启动时 [SettingsRepository.migrateContextWindowToProfiles]
     * 会把这里的值搬进当前供应商档案并清零，之后本字段恒为 0。
     * 需要"实际生效窗口"请用 [SettingsRepository.effectiveContextWindow]。
     */
    val contextWindow: Int = 0,
    val autoCompact: Boolean = true,
    /** 个性化：用户自定义指令/规则，注入系统提示词 */
    val customInstructions: String = "",
    /** 工具执行权限模式（默认「自动审核」：常规操作直通，命令不能证明安全仍先问） */
    val approvalMode: ApprovalMode = ApprovalMode.AUTO,
    /** 任务完成提示音 */
    val soundEnabled: Boolean = true,
    /** 当前推理强度（全局，随模型可被覆盖） */
    val reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
    /**
     * 执行模式（内部名 AgentLevel）：日常 / 开发 / 逆向 / 自动。
     * 调的是执行方式（拆步、验证、预算、子代理、压缩阈值），不是模型单步思考深度。
     */
    val agentLevel: AgentLevel = AgentLevel.AUTO,
    /** 子代理（专家档）：一次最多派几个任务（1~12）。 */
    val subagentMaxTasks: Int = 6,
    /** 子代理（专家档）：每个子代理的上下文预算（tokens；0 = 不限）。 */
    val subagentContextTokens: Int = 32_000,
    val onboardingDone: Boolean = false,
    val hasApiKey: Boolean = false,
    /**
     * 当前是否已用「订阅账号」登录（Claude Code 等）。没有 API Key 但有登录账号时，
     * 聊天也必须判定为"已配置"，否则登录成功后仍会被「未配置 AI 服务」拦住。
     */
    val hasOauthAccount: Boolean = false,
    /**
     * 当前供应商已保存在本机的 Key（只给 UI 用的**脱敏**后 4 位；明文永远不出仓库）。
     * 第 1 个是主 Key，后面是备用 Key（多 Key 第一步）。
     */
    val apiKeyMasks: List<String> = emptyList(),
    /**
     * 「用出来的记忆」开关。**默认关闭**（2026-11-03 用户明确要求：新版用户拿到手必须是关闭的，
     * 由用户自己选择开启；开启后才会记录/注入，关闭时完全不参与）。
     */
    val memoryEnabled: Boolean = false,
    /**
     * 输入框语音输入开关。**默认开启**（2026-11-03 用户要求：新用户直接能用语音输入，
     * 不想用的可到设置里关闭；关闭后输入框右侧不再显示麦克风，语音功能也不初始化）。
     */
    val voiceInputEnabled: Boolean = true,
    /**
     * 回答朗读（系统 TTS，2026-11-11）。默认开启 = 每条回答下方显示朗读按钮，
     * 但**不会自动朗读**（自动朗读由 [ttsAutoSpeak] 单独控制）。
     */
    val ttsEnabled: Boolean = true,
    /** 回答完成后自动朗读最后一条（默认关闭：很多人只在需要时才听）。 */
    val ttsAutoSpeak: Boolean = false,
    /** 朗读语速（0.5–2.0，1.0 = 引擎默认）。 */
    val ttsSpeechRate: Float = 1.0f,
    /**
     * 连续语音对话（默认关闭）：语音输入说完自动发送，回答播完后自动重新聆听。
     * 适合"边看设备边干活"的场景；开着容易误触发，所以默认关。
     */
    val continuousVoice: Boolean = false,
    /**
     * 云端环境开关（2026-11-10 用户拍板：构建/编译类任务优先云端）。
     * 开 = 构建/编译/打包类任务优先用云端环境，其他任务按需使用，工具常驻暴露；
     * 关 = 不向模型暴露云端工具，只用本机。
     * 默认开启（会员能力；免费用户即使开启，服务端仍会拒绝）。
     */
    val cloudBuildEnabled: Boolean = true,
    /**
     * 网页预览位置（2026-10-30 用户要求做成设置，而不是写死在提示词里）：
     * 开 = 在聊天里内联渲染（AI 可操作，点全屏才切浏览器）；
     * 关 = 和旧版一样直接打开全屏内置浏览器。
     * 2026-10-30：标记为**实验测试版本**，默认关闭（可能不稳定，不默认开启）。
     */
    val inlineBrowserPreview: Boolean = false,
    /**
     * App/游戏验收位置：开 = 后台虚拟屏里启动并验收（不切 KAI 前台，需要 root 或 Shizuku）；
     * 关 = 旧行为：前台启动目标 App 验收（会切走 KAI）。
     * 2026-10-30：标记为**实验测试版本**，默认关闭（可能不稳定，不默认开启）。
     */
    val backgroundAppVerify: Boolean = false,
    /**
     * 「让模型自己看屏幕」开关。**默认开启**。
     *
     * 开启时：截图会作为图片**发给有视觉的模型**——它终于能看见自己改的界面，
     * 而不是只能读无障碍树 + 让你确认。只对**当前这一张**截图生效（不囤历史截图，控 token）。
     * 模型不支持视觉、或用户关掉时，行为与以前完全一致（截图只给你看）。
     */
    val screenVisionEnabled: Boolean = true,
    /**
     * 执行浮层（"灵动岛"）开关。**默认开启**（没给悬浮窗权限时整体静默、不影响任何功能）。
     * 只在有任务运行且 KAI 不在前台时显示——Agent 去操作别的 App 时你能看到它在干嘛。
     */
    val overlayEnabled: Boolean = true,
    /**
     * 审批/提问在后台出现时，是否**强制把 KAI 拉到前台**。
     *
     * **默认关闭**（0.1.20 起）：用户实测在横屏游戏里被突然拉走，体验很差。
     * 关闭时只发通知 + 浮层提示「需要你确认」，点通知/浮层才回 KAI；
     * 打开则恢复 0.1.13 的行为（需要确认直接切回前台）。
     */
    val autoReturnOnGate: Boolean = false,
    // ---------- 云同步开关（三期，全部默认关：用户明确要求"不打开就不上传"） ----------
    /** 上传「你自己装的技能」到账号云端（内置技能走内容分发，不在此列）。 */
    val cloudSyncSkills: Boolean = false,
    /** 上传 MCP 服务器配置（**可能含第三方服务密钥**，界面上必须提醒）。 */
    val cloudSyncMcp: Boolean = false,
    /** 上传记忆与经验（experience/ 与 notes/ 的 .md 文件）。 */
    val cloudSyncMemory: Boolean = false,
    /** 上传对话历史（聊天内容会上传，界面上必须提醒）。 */
    val cloudSyncConversations: Boolean = false,
    /** 自动同步：true=启动/改动/心跳自动上传；false=只有手动「立即同步」。 */
    val cloudSyncAuto: Boolean = true,
    /**
     * 已经给哪个账号弹过"是否恢复云端数据"提示（按邮箱记）。
     * 重装/换机登录后只有第一次会问；不同账号各自独立。
     */
    val cloudRestorePromptedFor: String = "",
    // ---------- 外观 ----------
    /** 主题色 id：kai（默认靛蓝）/ forest（苔绿）/ violet（梅紫）/ graphite（石墨） */
    val themeId: String = "kai",
    /** 深色模式下纯黑背景（OLED 省电 + 更"高级"） */
    val amoled: Boolean = false,
    /** 明暗模式：system（跟随系统，默认）/ light / dark —— 2026-11-03 UI 升级新增 */
    val themeMode: String = "system",
    // ---------- 多渠道自动切换（多 Key 第二步） ----------
    /** 渠道不可用时自动换下一个（默认开） */
    val autoFailover: Boolean = true,
    /** 用户排的渠道顺序（空 = 当前渠道打头 + 其余已配置渠道） */
    val channelOrder: List<String> = emptyList(),
    /** 用户手动停用、不参与自动切换的渠道 */
    val disabledChannels: Set<String> = emptySet(),
) {
    /** 是否已具备发送条件（本地/自定义端点允许不填 Key）。 */
    val configured: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() &&
            (hasApiKey || hasOauthAccount || ProviderRegistry.allowsEmptyKey(providerId))
}

/** 供应商的默认上下文窗口（用户未指定、接口也未提供时兜底）。 */
fun defaultContextWindowFor(providerId: String): Int = when (providerId) {
    "deepseek" -> 128 * 1024
    "zhipu" -> 128 * 1024
    "moonshot" -> 256 * 1024
    "dashscope" -> 128 * 1024
    "siliconflow" -> 128 * 1024
    "openai" -> 128 * 1024
    "anthropic" -> 200 * 1024
    "gemini" -> 1024 * 1024
    "xai" -> 256 * 1024
    "openrouter" -> 128 * 1024
    "ollama" -> 32 * 1024
    // 2026-11-20 用户拍板：自定义渠道（中转站/自建端点）的模型接口通常不返回窗口，
    // 兜底从 64K 提到 128K（现代模型普遍 ≥128K；64K 会让长任务在 ~45K 就压缩历史）。
    // 兜底仍不准时由"上游报错自动识别"纠正（见 ContextLimitLearning）。
    else -> 128 * 1024
}

/**
 * 一家「已配置、可切换」的供应商：输入框的模型面板与设置页都用它。
 *
 * 与 [ProviderProfile] 的区别：档案是**存下来的**（地址/协议/模型），
 * 这里还带上了运行时信息（有没有 Key、同步过哪些模型、是不是当前生效的那家）。
 */
data class ProviderSummary(
    val providerId: String,
    val label: String,
    val baseUrl: String,
    val protocol: ProviderProtocol,
    val model: String,
    val hasKey: Boolean,
    val models: List<ModelInfo> = emptyList(),
    val recommended: String? = null,
    val active: Boolean = false,
) {
    /** 能不能真的拿来跑：地址非空，且（有 Key 或该端点允许空 Key）。 */
    val usable: Boolean get() = baseUrl.isNotBlank() && (hasKey || ProviderRegistry.allowsEmptyKey(providerId))
}

@Singleton
class SettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keystore: KeystoreStore,
    private val json: Json,
    /** 订阅账号（2026-11-04 P2）：Claude Code OAuth 的 token 与刷新。 */
    private val claudeAccount: com.mobileagent.data.remote.ClaudeAccountRepository,
    /** 订阅账号（2026-11-04 P2）：ChatGPT/Codex 订阅的设备码登录与刷新。 */
    private val chatGptAccount: com.mobileagent.data.remote.ChatGptAccountRepository,
    /** 订阅账号（2026-11-04 P2）：GitHub Copilot 订阅的设备码登录与刷新。 */
    private val githubCopilotAccount: com.mobileagent.data.remote.GitHubCopilotAccountRepository,
    /** 订阅账号（2026-11-04 P2）：Gemini CLI 订阅的 Google OAuth 与刷新。 */
    private val geminiAccount: com.mobileagent.data.remote.GeminiAccountRepository,
) {

    private object Keys {
        val PROVIDER = stringPreferencesKey("provider_id")
        val BASE_URL = stringPreferencesKey("base_url")
        val MODEL = stringPreferencesKey("model")
        val PROTOCOL = stringPreferencesKey("provider_protocol")
        /**
         * 老数据的**全局**手动上下文窗口。2026-11-04 起按供应商存进 ProviderProfile.contextWindow，
         * 启动迁移后本键恒 0（只保留 key 以便读旧数据 + 迁移）。新代码一律走 effectiveContextWindow。
         */
        val CONTEXT_WINDOW = intPreferencesKey("context_window_tokens")
        val AUTO_COMPACT = booleanPreferencesKey("auto_compact")
        val CUSTOM_INSTRUCTIONS = stringPreferencesKey("custom_instructions")
        val APPROVAL_MODE = stringPreferencesKey("approval_mode")
        val AGENT_LEVEL = stringPreferencesKey("agent_level")
        val SUBAGENT_MAX_TASKS = intPreferencesKey("subagent_max_tasks")
        val SUBAGENT_CONTEXT_TOKENS = intPreferencesKey("subagent_context_tokens")
        val SOUND = booleanPreferencesKey("sound_enabled")
        val EFFORT = stringPreferencesKey("reasoning_effort")
        val ONBOARDING = booleanPreferencesKey("onboarding_done")
        val MEMORY_ENABLED = booleanPreferencesKey("memory_enabled")
        /** 输入框语音输入开关（默认开，2026-11-03 用户要求；关闭后隐藏麦克风）。 */
        val VOICE_INPUT = booleanPreferencesKey("voice_input_enabled")
        /** 回答朗读（系统 TTS）：显示朗读按钮 / 完成后自动朗读 / 语速。 */
        val TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        val TTS_AUTO_SPEAK = booleanPreferencesKey("tts_auto_speak")
        val TTS_SPEECH_RATE = floatPreferencesKey("tts_speech_rate")
        /** 连续语音对话：说完自动发、答完自动听。 */
        val CONTINUOUS_VOICE = booleanPreferencesKey("continuous_voice")
        /** 云端编译优先开关（默认开；关闭后不向模型暴露 cloud_build/cloud_env）。 */
        val CLOUD_BUILD = booleanPreferencesKey("cloud_build_enabled")
        val SCREEN_VISION = booleanPreferencesKey("screen_vision_enabled")
        val OVERLAY = booleanPreferencesKey("overlay_enabled")
        val AUTO_RETURN_ON_GATE = booleanPreferencesKey("auto_return_on_gate")
        val INLINE_BROWSER_PREVIEW = booleanPreferencesKey("inline_browser_preview")
        val BACKGROUND_APP_VERIFY = booleanPreferencesKey("background_app_verify")
        val CLOUD_SYNC_SKILLS = booleanPreferencesKey("cloud_sync_skills")
        val CLOUD_SYNC_MCP = booleanPreferencesKey("cloud_sync_mcp")
        val CLOUD_SYNC_MEMORY = booleanPreferencesKey("cloud_sync_memory")
        val CLOUD_SYNC_CONVERSATIONS = booleanPreferencesKey("cloud_sync_conversations")
        val CLOUD_SYNC_AUTO = booleanPreferencesKey("cloud_sync_auto")
        val CLOUD_RESTORE_PROMPTED_FOR = stringPreferencesKey("cloud_restore_prompted_for")
        val KEYS_BLOB = stringPreferencesKey("api_keys_blob")
        /** 多渠道自动切换：用户排的渠道顺序（JSON 数组，providerId） */
        val CHANNEL_ORDER = stringPreferencesKey("channel_order")
        /** 用户手动停用、不参与自动切换的渠道（JSON 数组） */
        val CHANNEL_DISABLED = stringPreferencesKey("channel_disabled")
        /** 自动切换总开关（默认开：渠道挂了自动换下一个） */
        val AUTO_FAILOVER = booleanPreferencesKey("auto_failover")
        val ACTIVE_CONV = longPreferencesKey("active_conversation_id")
        val MODELS_CACHE = stringPreferencesKey("models_cache")
        val MODEL_OVERRIDES = stringPreferencesKey("model_overrides")
        /** 每家供应商各自的配置档案（地址/协议/上次用的模型） */
        val PROFILES = stringPreferencesKey("provider_profiles")
        // 外观
        val THEME_ID = stringPreferencesKey("theme_id")
        val AMOLED = booleanPreferencesKey("amoled_black")
        /** 明暗模式：system / light / dark（2026-11-03 新增；旧数据缺省 = 跟随系统） */
        val THEME_MODE = stringPreferencesKey("theme_mode")
    }

    private val modelCacheSerializer = MapSerializer(String.serializer(), ModelCache.serializer())
    private val modelOverrideSerializer = MapSerializer(String.serializer(), ModelOverride.serializer())
    private val profileSerializer = MapSerializer(String.serializer(), ProviderProfile.serializer())
    private val stringListSerializer = ListSerializer(String.serializer())

    val settings: Flow<AppSettings> = kotlinx.coroutines.flow.combine(
        context.settingsDataStore.data,
        claudeAccount.linkedFlow,
        chatGptAccount.linkedFlow,
        githubCopilotAccount.linkedFlow,
        geminiAccount.linkedFlow,
    ) { prefs, claudeLinked, chatGptLinked, copilotLinked, geminiLinked ->
        val providerId = prefs[Keys.PROVIDER] ?: "deepseek"
        val preset = ProviderRegistry.byId(providerId)
        val keyLists = readKeyLists(prefs[Keys.KEYS_BLOB])
        // 只解密当前供应商、只用于算"有没有 Key / 脱敏后 4 位"；明文不写进 AppSettings
        val currentKeys = runCatching {
            keyLists[providerId].orEmpty().mapNotNull { keystore.decrypt(it, providerId) }
        }.getOrDefault(emptyList())
        AppSettings(
            providerId = providerId,
            baseUrl = prefs[Keys.BASE_URL] ?: preset.baseUrl,
            model = prefs[Keys.MODEL] ?: preset.defaultModel,
            // 非自定义供应商强制用预设协议：历史误配置（例如 DeepSeek 被写成 Responses）读到就自动纠正
            protocol = ProviderRegistry.effectiveProtocol(
                providerId,
                ProviderProtocol.entries.firstOrNull {
                    it.name.equals(prefs[Keys.PROTOCOL] ?: preset.protocol.name, ignoreCase = true)
                } ?: preset.protocol,
            ),
            contextWindow = prefs[Keys.CONTEXT_WINDOW] ?: 0,
            autoCompact = prefs[Keys.AUTO_COMPACT] ?: true,
            customInstructions = prefs[Keys.CUSTOM_INSTRUCTIONS] ?: "",
            approvalMode = ApprovalMode.fromId(prefs[Keys.APPROVAL_MODE]),
            soundEnabled = prefs[Keys.SOUND] ?: true,
            reasoningEffort = ReasoningEffort.fromWire(prefs[Keys.EFFORT]),
            agentLevel = AgentLevel.fromId(prefs[Keys.AGENT_LEVEL]),
            subagentMaxTasks = (prefs[Keys.SUBAGENT_MAX_TASKS] ?: 6).coerceIn(1, 12),
            subagentContextTokens = (prefs[Keys.SUBAGENT_CONTEXT_TOKENS] ?: 32_000).coerceIn(0, 1_000_000),
            onboardingDone = prefs[Keys.ONBOARDING] ?: false,
            hasApiKey = currentKeys.any { it.isNotBlank() },
            hasOauthAccount = claudeLinked || chatGptLinked || copilotLinked || geminiLinked,
            apiKeyMasks = currentKeys.map(ApiKeyCodec::mask),
            // 缺省 false（2026-11-03 用户明确要求：记忆默认关闭，用户自己选择开启）
            memoryEnabled = prefs[Keys.MEMORY_ENABLED] ?: false,
            // 缺省 true：新装用户直接有语音输入；老用户升级也是开（可随时关）
            voiceInputEnabled = prefs[Keys.VOICE_INPUT] ?: true,
            ttsEnabled = prefs[Keys.TTS_ENABLED] ?: true,
            ttsAutoSpeak = prefs[Keys.TTS_AUTO_SPEAK] ?: false,
            ttsSpeechRate = prefs[Keys.TTS_SPEECH_RATE] ?: 1.0f,
            continuousVoice = prefs[Keys.CONTINUOUS_VOICE] ?: false,
            cloudBuildEnabled = prefs[Keys.CLOUD_BUILD] ?: true,
            // 缺省 true：新装用户直接享受"模型能看屏幕"；老用户升级也是开（可随时关）
            screenVisionEnabled = prefs[Keys.SCREEN_VISION] ?: true,
            // 缺省 true：用户明确要求把"灵动岛"加回来（只在后台运行中显示，不挡消息）
            overlayEnabled = prefs[Keys.OVERLAY] ?: true,
            // 缺省 false：需要确认时默认只提醒、不强行打断用户正在用的 App
            autoReturnOnGate = prefs[Keys.AUTO_RETURN_ON_GATE] ?: false,
            // 缺省 false（2026-10-30）：两项均标记为实验测试版本，默认关闭、不默认开启
            inlineBrowserPreview = prefs[Keys.INLINE_BROWSER_PREVIEW] ?: false,
            backgroundAppVerify = prefs[Keys.BACKGROUND_APP_VERIFY] ?: false,
            // 云同步全部缺省 false：没打开就一个字节都不上传（隐私红线）
            cloudSyncSkills = prefs[Keys.CLOUD_SYNC_SKILLS] ?: false,
            cloudSyncMcp = prefs[Keys.CLOUD_SYNC_MCP] ?: false,
            cloudSyncMemory = prefs[Keys.CLOUD_SYNC_MEMORY] ?: false,
            cloudSyncConversations = prefs[Keys.CLOUD_SYNC_CONVERSATIONS] ?: false,
        cloudSyncAuto = prefs[Keys.CLOUD_SYNC_AUTO] ?: true,
            cloudRestorePromptedFor = prefs[Keys.CLOUD_RESTORE_PROMPTED_FOR] ?: "",
            themeId = prefs[Keys.THEME_ID] ?: "kai",
            amoled = prefs[Keys.AMOLED] ?: false,
            themeMode = prefs[Keys.THEME_MODE]
                ?.takeIf { it in setOf("system", "light", "dark") }
                ?: "system",
            autoFailover = prefs[Keys.AUTO_FAILOVER] ?: true,
            channelOrder = readStringList(prefs[Keys.CHANNEL_ORDER]),
            disabledChannels = readStringList(prefs[Keys.CHANNEL_DISABLED]).toSet(),
        )
    }

    val activeConversationId: Flow<Long?> = context.settingsDataStore.data.map { prefs ->
        prefs[Keys.ACTIVE_CONV]?.takeIf { it > 0 }
    }

    // ---------- 外观 ----------

    suspend fun setThemeId(id: String) {
        context.settingsDataStore.edit { it[Keys.THEME_ID] = id }
    }

    suspend fun setAmoled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AMOLED] = enabled }
    }

    /** 明暗模式：system / light / dark（2026-11-03 新增）。 */
    suspend fun setThemeMode(mode: String) {
        val safe = mode.takeIf { it in setOf("system", "light", "dark") } ?: "system"
        context.settingsDataStore.edit { it[Keys.THEME_MODE] = safe }
    }

    // ---------- 多渠道自动切换（多 Key 第二步） ----------

    suspend fun setAutoFailover(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUTO_FAILOVER] = enabled }
    }

    /**
     * 只切当前渠道（错误卡「换渠道重试」用，2026-11-16 体验批次 2）：
     * 不动地址/模型/Key（那些是目标渠道自己已保存的档案）。
     */
    suspend fun switchProvider(providerId: String) {
        context.settingsDataStore.edit { it[Keys.PROVIDER] = providerId }
    }

    suspend fun setChannelOrder(order: List<String>) {
        context.settingsDataStore.edit {
            it[Keys.CHANNEL_ORDER] = json.encodeToString(stringListSerializer, order.distinct())
        }
    }

    /** 启用/停用一个渠道（停用后不参与自动切换，但仍可手动切换过去）。 */
    suspend fun setChannelEnabled(providerId: String, enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            val current = readStringList(prefs[Keys.CHANNEL_DISABLED]).toMutableSet()
            if (enabled) current.remove(providerId) else current.add(providerId)
            prefs[Keys.CHANNEL_DISABLED] = json.encodeToString(stringListSerializer, current.toList())
        }
    }

    /** Copilot 订阅请求必须的标识头（官方客户端同款）。 */
    private fun copilotHeaders(): Map<String, String> = mapOf(
        "Copilot-Integration-Id" to com.mobileagent.data.remote.GitHubCopilotOAuth.INTEGRATION_ID,
        "Editor-Version" to com.mobileagent.data.remote.GitHubCopilotOAuth.EDITOR_VERSION,
        "User-Agent" to "KAI",
    )

    /**
     * OpenCode Go/Zen 网关要求的请求头（2026-11-04 真机实测）：
     * 缺 `x-opencode-session` 会直接 400 MissingSessionID；文档要求每个会话一个稳定 id，
     * 这样网关才能做路由与 prompt 缓存。这里用"KAI 会话 id"保证同一对话内稳定。
     */
    private fun openCodeHeaders(providerId: String): Map<String, String> {
        if (providerId != "opencode_go" && providerId != "opencode_zen") return emptyMap()
        val conversationId = com.mobileagent.tools.RunContextHolder.conversationId
        val session = if (conversationId != null && conversationId > 0) {
            "kai-conv-$conversationId"
        } else {
            "kai-session-default"
        }
        return mapOf(
            "x-opencode-session" to session,
            "x-opencode-client" to "kai",
            "User-Agent" to "KAI",
        )
    }

    /** 通用供应商额外请求头（订阅/网关适配器各取所需）。 */
    private fun providerExtraHeaders(providerId: String): Map<String, String> =
        openCodeHeaders(providerId)

    /**
     * 自动切换路线：按用户渠道顺序展开成「渠道 × 每把 Key」的扁平列表。
     * 第 1 条就是当前行为；关掉自动切换时只有当前渠道的 Key。
     */
    suspend fun failoverRoutes(): List<ChannelRoute> {
        val s = settings.first()
        val profiles = profilesWithActive()
        val order = com.mobileagent.llm.ChannelOrder.resolve(
            activeProviderId = s.providerId,
            configuredProviderIds = profiles.keys.toList(),
            storedOrder = s.channelOrder,
            disabled = s.disabledChannels,
            autoFailover = s.autoFailover,
        )
        val routes = ArrayList<ChannelRoute>()
        for (pid in order) {
            val profile = profiles[pid] ?: continue
            val preset = ProviderRegistry.byId(pid)
            val (baseUrl, protocol, model) = ProviderProfiles.resolve(
                profile = profile,
                presetBaseUrl = preset.baseUrl,
                presetProtocol = preset.protocol,
                presetModel = preset.defaultModel,
            )
            if (baseUrl.isBlank() || model.isBlank()) continue
            val modelInfo = modelCache(pid)?.models?.firstOrNull { it.id == model }
            val declared = modelInfo?.supportedEfforts.orEmpty()
            val supported = com.mobileagent.llm.ModelCapabilities.effortsFor(model, declared)
            val effort = if (s.reasoningEffort in supported) s.reasoningEffort else ReasoningEffort.DEFAULT
            // 第三步：把"这个模型能不能看图"随路线带上，有图请求据此过滤（不切到盲模型）
            val modelSupportsVision = com.mobileagent.llm.ModelCapabilities.supportsVision(
                model,
                modelInfo?.inputModalities.orEmpty(),
            )
            val label = ProviderProfiles.labelFor(profile, preset.label)
            if (preset.authKind == com.mobileagent.llm.ProviderAuth.CLAUDE_OAUTH) {
                // 订阅账号：用 OAuth access token（临期自动刷新）；没有登录就跳过这条渠道。
                val token = claudeAccount.accessToken() ?: continue
                routes += ChannelRoute(
                    providerId = pid,
                    label = label,
                    model = model,
                    keyIndex = 0,
                    keyCount = 1,
                    config = LlmConfig(
                        baseUrl = baseUrl,
                        apiKey = token,
                        model = model,
                        protocol = com.mobileagent.llm.ProviderProtocol.ANTHROPIC,
                        effort = effort,
                        oauth = true,
                    ),
                    supportsVision = modelSupportsVision,
                )
                continue
            }
            if (preset.authKind == com.mobileagent.llm.ProviderAuth.CHATGPT_OAUTH) {
                // ChatGPT/Codex 订阅：Codex 后端需要 account id + 订阅鉴权头
                val account = chatGptAccount.validAccount() ?: continue
                routes += ChannelRoute(
                    providerId = pid,
                    label = label,
                    model = model,
                    keyIndex = 0,
                    keyCount = 1,
                    config = LlmConfig(
                        baseUrl = baseUrl,
                        apiKey = account.accessToken,
                        model = model,
                        protocol = com.mobileagent.llm.ProviderProtocol.OPENAI_RESPONSES,
                        effort = effort,
                        oauth = true,
                        chatgptAccountId = account.accountId,
                    ),
                    supportsVision = modelSupportsVision,
                )
                continue
            }
            if (preset.authKind == com.mobileagent.llm.ProviderAuth.COPILOT_OAUTH) {
                // GitHub Copilot 订阅：OpenAI 兼容接口 + Copilot 专用请求头
                val account = githubCopilotAccount.validAccount() ?: continue
                routes += ChannelRoute(
                    providerId = pid,
                    label = label,
                    model = model,
                    keyIndex = 0,
                    keyCount = 1,
                    config = LlmConfig(
                        baseUrl = baseUrl,
                        apiKey = account.copilotToken,
                        model = model,
                        protocol = com.mobileagent.llm.ProviderProtocol.OPENAI,
                        effort = effort,
                        oauth = true,
                        extraHeaders = copilotHeaders(),
                    ),
                    supportsVision = modelSupportsVision,
                )
                continue
            }
            if (preset.authKind == com.mobileagent.llm.ProviderAuth.GEMINI_OAUTH) {
                // Gemini CLI 订阅：Code Assist 包装协议 + Google 项目 id
                val account = geminiAccount.validAccount() ?: continue
                routes += ChannelRoute(
                    providerId = pid,
                    label = label,
                    model = model,
                    keyIndex = 0,
                    keyCount = 1,
                    config = LlmConfig(
                        baseUrl = baseUrl,
                        apiKey = account.accessToken,
                        model = model,
                        protocol = com.mobileagent.llm.ProviderProtocol.GEMINI_CODE_ASSIST,
                        effort = effort,
                        oauth = true,
                        codeAssistProject = account.project,
                    ),
                    supportsVision = modelSupportsVision,
                )
                continue
            }
            val keys = getApiKeys(pid)
            if (keys.isEmpty() && !ProviderRegistry.allowsEmptyKey(pid)) continue
            val usableKeys = keys.ifEmpty { listOf("") }
            usableKeys.forEachIndexed { index, key ->
                routes += ChannelRoute(
                    providerId = pid,
                    label = label,
                    model = model,
                    keyIndex = index,
                    keyCount = usableKeys.size,
                    config = LlmConfig(
                        baseUrl = baseUrl,
                        apiKey = key,
                        model = model,
                        protocol = protocol,
                        effort = effort,
                        extraHeaders = providerExtraHeaders(pid),
                    ),
                    supportsVision = modelSupportsVision,
                )
            }
        }
        if (routes.isEmpty()) {
            currentConfig()?.let {
                val declared = modelCache(s.providerId)?.models
                    ?.firstOrNull { m -> m.id == s.model }?.inputModalities.orEmpty()
                routes += ChannelRoute(
                    providerId = s.providerId,
                    label = ProviderRegistry.byId(s.providerId).label,
                    model = s.model,
                    keyIndex = 0,
                    keyCount = 1,
                    config = it,
                    supportsVision = com.mobileagent.llm.ModelCapabilities.supportsVision(s.model, declared),
                )
            }
        }
        return routes
    }

    /** 给渠道起个用户看得懂的名字（只改本机档案 label，不改供应商/Key）。 */
    suspend fun setProfileLabel(providerId: String, label: String) {
        context.settingsDataStore.edit { prefs ->
            val profiles = readProfiles(prefs).toMutableMap()
            val existing = profiles[providerId] ?: return@edit
            profiles[providerId] = existing.copy(label = label.trim().take(24))
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, profiles)
        }
    }

    /** 当前供应商被勾选要显示在聊天模型面板里的模型（空 = 全部）。 */
    suspend fun selectedModelsFor(providerId: String): List<String> =
        profilesWithActive()[providerId]?.selectedModels.orEmpty()

    /**
     * 保存用户在"模型列表"里勾选的模型（空列表 = 恢复全部显示）。
     * 只改本机档案，不动模型缓存/Key/地址。
     */
    suspend fun setSelectedModels(providerId: String, models: List<String>) {
        val s = settings.first()
        context.settingsDataStore.edit { prefs ->
            val profiles = ProviderProfiles.mergeWithActive(
                readProfiles(prefs), s.providerId, s.baseUrl, s.model, s.protocol,
                activeContextWindow = s.contextWindow,
            ).toMutableMap()
            val existing = profiles[providerId] ?: ProviderProfile(providerId)
            profiles[providerId] = existing.copy(
                selectedModels = models.distinct().take(200),
                updatedAt = System.currentTimeMillis(),
            )
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, profiles)
        }
    }

    /** 单渠道「测试连接」用：该渠道当前配置（第一把 Key / 订阅账号 token），不走自动切换。 */
    suspend fun channelConfig(providerId: String): LlmConfig? {
        val preset = ProviderRegistry.byId(providerId)
        val config = configFor(providerId) ?: return null
        // 普通 Key 渠道没填 Key 视为"没配置好"；订阅账号的登录态由 configFor 判定
        if (preset.authKind == com.mobileagent.llm.ProviderAuth.API_KEY &&
            config.apiKey.isBlank() &&
            !ProviderRegistry.allowsEmptyKey(providerId)
        ) {
            return null
        }
        return config
    }

    /** 设置页「渠道顺序」展示用：全部已配置渠道 + 顺序 + 启停/Key 数量（不含明文）。 */
    suspend fun channelsForUi(): List<com.mobileagent.llm.ChannelInfo> {
        val s = settings.first()
        val profiles = profilesWithActive()
        val order = com.mobileagent.llm.ChannelOrder.resolve(
            activeProviderId = s.providerId,
            configuredProviderIds = profiles.keys.toList(),
            storedOrder = s.channelOrder,
            disabled = emptySet(),
            autoFailover = true,
        )
        return order.mapNotNull { pid ->
            val profile = profiles[pid] ?: return@mapNotNull null
            val preset = ProviderRegistry.byId(pid)
            val (_, _, model) = ProviderProfiles.resolve(
                profile = profile,
                presetBaseUrl = preset.baseUrl,
                presetProtocol = preset.protocol,
                presetModel = preset.defaultModel,
            )
            val keyCount = getApiKeys(pid).size
            com.mobileagent.llm.ChannelInfo(
                providerId = pid,
                label = ProviderProfiles.labelFor(profile, preset.label),
                model = model,
                enabled = pid !in s.disabledChannels,
                hasKey = keyCount > 0 || ProviderRegistry.allowsEmptyKey(pid),
                keyCount = keyCount,
            )
        }
    }

    private fun readStringList(blob: String?): List<String> {
        if (blob.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(stringListSerializer, blob) }.getOrDefault(emptyList())
    }

    suspend fun save(
        providerId: String,
        baseUrl: String,
        model: String,
        apiKey: String?,
        protocol: ProviderProtocol? = null,
    ) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PROVIDER] = providerId
            prefs[Keys.BASE_URL] = baseUrl.trim()
            prefs[Keys.MODEL] = model.trim()
            if (protocol != null) prefs[Keys.PROTOCOL] = protocol.name
            if (apiKey != null) {
                val keys = readKeyLists(prefs[Keys.KEYS_BLOB]).toMutableMap()
                val old = keys[providerId].orEmpty()
                val replaced = if (apiKey.isBlank()) {
                    // 清主 Key：保留备用 Key
                    old.drop(1)
                } else {
                    // 写主 Key：保留备用 Key 不变
                    listOf(keystore.encrypt(apiKey, providerId)) + old.drop(1)
                }
                if (replaced.isEmpty()) keys.remove(providerId) else keys[providerId] = replaced
                prefs[Keys.KEYS_BLOB] = ApiKeyCodec.encode(keys)
            }
            // 顺手把这家的配置存成档案：以后切回来不用重填，输入框里也能直接挑它的模型
            val profiles = readProfiles(prefs).toMutableMap()
            val previous = profiles[providerId]
            profiles[providerId] = ProviderProfile(
                providerId = providerId,
                baseUrl = baseUrl.trim(),
                protocol = protocol ?: previous?.protocol ?: ProviderRegistry.byId(providerId).protocol,
                model = model.trim(),
                label = previous?.label.orEmpty(),
                // 保存基本配置时不能把用户勾选的模型列表弄丢
                selectedModels = previous?.selectedModels.orEmpty(),
                // 2026-11-04：手动上下文窗口按供应商保存，切走再切回不丢
                contextWindow = previous?.contextWindow,
                updatedAt = System.currentTimeMillis(),
                // 配置变了（地址/Key/模型）：之前的"测试通过"作废，列表页重新显示"未验证"
                verifiedAt = 0L,
            )
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, profiles)
        }
    }

    // ---------- 供应商配置档案（每家一份，互不覆盖） ----------

    private fun readProfiles(prefs: androidx.datastore.preferences.core.Preferences): Map<String, ProviderProfile> {
        val blob = prefs[Keys.PROFILES] ?: return emptyMap()
        return runCatching { json.decodeFromString(profileSerializer, blob) }.getOrDefault(emptyMap())
    }

    suspend fun allProfiles(): Map<String, ProviderProfile> =
        readProfiles(context.settingsDataStore.data.first())

    /** 已保存的档案 + 当前正在用的那家（老版本只有一个槽），供列表展示与切换。 */
    suspend fun profilesWithActive(): Map<String, ProviderProfile> {
        val s = settings.first()
        return ProviderProfiles.mergeWithActive(
            allProfiles(), s.providerId, s.baseUrl, s.model, s.protocol,
            activeContextWindow = s.contextWindow,
        )
    }

    suspend fun saveProfile(profile: ProviderProfile) {
        context.settingsDataStore.edit { prefs ->
            val map = readProfiles(prefs).toMutableMap()
            map[profile.providerId] = profile.copy(updatedAt = System.currentTimeMillis())
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, map)
        }
    }

    /**
     * 记录某家供应商「测试连接」的结果（2026-11-04 用户反馈：没连通也显示"已配置"）。
     * 成功 → verifiedAt=now（列表页显示"已验证可用"）；失败 → 清 0（显示"已保存 · 尚未验证"）。
     */
    suspend fun markProfileVerified(providerId: String, verified: Boolean) {
        context.settingsDataStore.edit { prefs ->
            val map = readProfiles(prefs).toMutableMap()
            val existing = map[providerId] ?: ProviderProfile(providerId)
            map[providerId] = existing.copy(
                verifiedAt = if (verified) System.currentTimeMillis() else 0L,
                updatedAt = System.currentTimeMillis(),
            )
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, map)
        }
    }

    /** 删除一份配置（自定义中转站可以删；预设供应商删了只是清掉它的档案）。 */
    suspend fun deleteProfile(providerId: String) {
        context.settingsDataStore.edit { prefs ->
            val map = readProfiles(prefs).toMutableMap()
            map.remove(providerId)
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, map)
        }
        // Key 也一起清掉，避免留下一个「有 Key 但没配置」的幽灵供应商
        context.settingsDataStore.edit { prefs ->
            val keys = readKeyLists(prefs[Keys.KEYS_BLOB]).toMutableMap()
            if (keys.remove(providerId) != null) {
                prefs[Keys.KEYS_BLOB] = ApiKeyCodec.encode(keys)
            }
        }
    }

    /**
     * 删除当前供应商配置且没有其它可用供应商时调用：
     * 把"当前生效"的地址/模型清空，但不改变用户选中的 providerId（仍可重新填）。
     * 不这样做的话，删除当前唯一配置后旧 baseUrl/model 还留在全局设置里，
     * 列表页会把它重新算成"已配置"，看起来像"删不掉"。
     */
    suspend fun clearActiveProviderConfig() {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PROVIDER] = "deepseek"
            prefs[Keys.BASE_URL] = ""
            prefs[Keys.MODEL] = ""
            prefs[Keys.PROTOCOL] = ProviderProtocol.OPENAI.name
            prefs[Keys.CONTEXT_WINDOW] = 0
        }
    }

    /**
     * 切换到某家供应商（可同时指定模型）：地址 / 协议 / 模型都按**这家自己的档案**来，
     * 不会再拿预设默认值把它冲掉。输入框的模型面板就是调这个。
     */
    suspend fun switchProvider(providerId: String, modelId: String? = null) {
        // F1-4 收尾：切换前先把老数据的全局手动窗口迁给**当前**供应商，避免它被错误地
        // 记到切换后的那家头上（迁移幂等、失败忽略，不阻塞切换）。
        runCatching { migrateContextWindowToProfiles() }
        val current = settings.first()
        val stored = allProfiles().toMutableMap()
        // 当前生效但还没落成档案的那家 → 先补一份。
        // 两个作用：① 老版本只有一个配置槽，升级后切走不会把它的地址/模型冲掉；
        // ② 原地「重选同一家」时也能保住用户当前用的模型（而不是掉回预设默认值）。
        if (stored[current.providerId] == null && current.baseUrl.isNotBlank()) {
            val snapshot = ProviderProfile(
                providerId = current.providerId,
                baseUrl = current.baseUrl,
                protocol = current.protocol,
                model = current.model,
                // 迁移万一失败也不能把旧全局窗口弄丢（切走再切回仍能用）
                contextWindow = current.contextWindow.takeIf { it > 0 },
            )
            saveProfile(snapshot)
            stored[current.providerId] = snapshot
        }
        val profile = stored[providerId]
        val preset = ProviderRegistry.byId(providerId)
        val (baseUrl, resolvedProtocol, model) = ProviderProfiles.resolve(
            profile = profile,
            presetBaseUrl = preset.baseUrl,
            presetProtocol = preset.protocol,
            presetModel = preset.defaultModel,
            requestedModel = modelId,
        )
        // 预设供应商不允许被档案里的历史协议带偏（自愈：切一次就修好）
        val protocol = ProviderRegistry.effectiveProtocol(providerId, resolvedProtocol)
        save(providerId, baseUrl, model, apiKey = null, protocol = protocol)
    }

    /**
     * 已配置的供应商一览（含各自的模型列表与 Key 状态），给输入框的模型面板和设置页用。
     * 顺序：当前生效的排最前，其余按名字。
     */
    suspend fun providerSummaries(): List<ProviderSummary> {
        val prefs = context.settingsDataStore.data.first()
        val s = settings.first()
        val keyLists = readKeyLists(prefs[Keys.KEYS_BLOB])
        val profiles = ProviderProfiles.mergeWithActive(
            readProfiles(prefs), s.providerId, s.baseUrl, s.model, s.protocol,
            activeContextWindow = s.contextWindow,
        )
        val caches = runCatching {
            prefs[Keys.MODELS_CACHE]?.let { json.decodeFromString(modelCacheSerializer, it) }
        }.getOrNull().orEmpty()
        return profiles.values.map { p ->
            val preset = ProviderRegistry.byId(p.providerId)
            val cache = caches[p.providerId]
            ProviderSummary(
                providerId = p.providerId,
                label = ProviderProfiles.labelFor(p, preset.label),
                baseUrl = p.baseUrl.ifBlank { preset.baseUrl },
                // 报「实际会用」的协议：预设供应商以预设为准（与 settings 流一致），否则调试信息会骗人
                protocol = ProviderRegistry.effectiveProtocol(p.providerId, p.protocol),
                model = p.model,
                hasKey = keyLists[p.providerId].orEmpty().isNotEmpty(),
                // 聊天模型面板只显示用户勾选过的模型（空 = 全部，兼容老用户）
                models = ProviderProfiles.applySelection(cache?.models.orEmpty(), p.selectedModels),
                recommended = cache?.recommended,
                active = p.providerId == s.providerId,
            )
        }.sortedWith(compareByDescending<ProviderSummary> { it.active }.thenBy { it.label })
    }

    suspend fun setProtocol(protocol: ProviderProtocol) {
        context.settingsDataStore.edit { prefs ->
            val pid0 = prefs[Keys.PROVIDER] ?: "deepseek"
            // 预设供应商写回它自己的协议（而不是调用方传来的值）—— 从源头堵住协议被改错
            val safe = ProviderRegistry.effectiveProtocol(pid0, protocol)
            prefs[Keys.PROTOCOL] = safe.name
            val pid = pid0
            val profiles = readProfiles(prefs).toMutableMap()
            profiles[pid] = (profiles[pid] ?: ProviderProfile(pid)).copy(
                protocol = safe,
                updatedAt = System.currentTimeMillis(),
            )
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, profiles)
        }
    }

    /** 切换模型；若当前推理强度不被新模型支持，自动重置为默认。 */
    suspend fun setModel(modelId: String) {
        context.settingsDataStore.edit { prefs ->
            val clean = modelId.trim()
            prefs[Keys.MODEL] = clean
            // 记住「这家供应商上次用的是哪个模型」，切走再切回来还是它
            val pid = prefs[Keys.PROVIDER] ?: "deepseek"
            val profiles = readProfiles(prefs).toMutableMap()
            profiles[pid] = (profiles[pid] ?: ProviderProfile(pid)).copy(
                model = clean,
                updatedAt = System.currentTimeMillis(),
            )
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, profiles)
            val current = ReasoningEffort.fromWire(prefs[Keys.EFFORT])
            if (current != ReasoningEffort.DEFAULT) {
                // 用「模型族推断」判定即可（官方声明在需要时也包含在族推断的宽松档位内）
                val supported = com.mobileagent.llm.ModelCapabilities.effortsFor(clean)
                if (current !in supported) prefs[Keys.EFFORT] = ReasoningEffort.DEFAULT.wire
            }
        }
    }

    /**
     * 手动上下文窗口：**只写目标供应商的档案**（`ProviderProfile.contextWindow`），
     * 全局旧键顺手清 0（弃用）。
     *
     * 2026-11-04 F1-4：窗口按供应商隔离，避免给 A 家填的大窗口被带到 B 家
     * （长会话切到小窗口供应商时被裁剪/压缩成摘要，用户反馈"换模型后像从零开始"）。
     *
     * @param providerId 目标供应商；null = 当前生效的那家（设置页保存时显式传入表单里的供应商）。
     */
    suspend fun setContextWindow(tokens: Int, providerId: String? = null) {
        val value = tokens.coerceIn(0, 2_000_000)
        context.settingsDataStore.edit { prefs ->
            val pid = providerId?.trim()?.takeIf { it.isNotBlank() }
                ?: prefs[Keys.PROVIDER] ?: "deepseek"
            val profiles = readProfiles(prefs).toMutableMap()
            val existing = profiles[pid] ?: legacyProfileSnapshot(prefs, pid)
            profiles[pid] = existing.copy(
                contextWindow = value.takeIf { it > 0 },
                updatedAt = System.currentTimeMillis(),
            )
            prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, profiles)
            // 弃用全局键：清零后 effectiveContextWindow 的"老数据兜底"不再命中，
            // 防止之后每次保存又把旧值写回成全局。
            prefs[Keys.CONTEXT_WINDOW] = 0
        }
    }

    /**
     * 一次性迁移（F1-4 收尾，2026-11-04）：把**全局**手动上下文窗口搬进**当前供应商档案**。
     *
     * 背景：旧版本手动窗口是全局单值，切供应商会被带跑。现在按供应商存；
     * 老用户升级时把旧值迁给升级时正在用的那家，然后全局置 0 弃用。
     *
     * 幂等：全局 <= 0（已迁移 / 从未设置）直接返回 false，不写盘。
     * 失败不阻塞：所有异常都被吞掉并返回 false（App 启动路径不能因为迁移失败而中断）。
     *
     * @return 是否真的执行了一次迁移写入（用于日志/测试）。
     */
    suspend fun migrateContextWindowToProfiles(): Boolean {
        // 只读预检，避免每次都触发 DataStore 写事务（迁移后全局恒 0，这里直接短路）。
        val planNeeded = runCatching {
            val prefs = context.settingsDataStore.data.first()
            ProviderProfiles.shouldMigrateLegacyContextWindow(prefs[Keys.CONTEXT_WINDOW] ?: 0)
        }.getOrDefault(false)
        if (!planNeeded) return false
        var wrote = false
        val ok = runCatching {
            context.settingsDataStore.edit { prefs ->
                // 在写事务里重读全局值：并发入口可能已经迁过/改过，保证真正幂等。
                val globalManual = prefs[Keys.CONTEXT_WINDOW] ?: 0
                if (globalManual <= 0) return@edit
                val pid = prefs[Keys.PROVIDER] ?: "deepseek"
                val profiles = readProfiles(prefs).toMutableMap()
                val existing = profiles[pid] ?: legacyProfileSnapshot(prefs, pid)
                // 档案已有窗口 → 保留（不覆盖用户新值），只清全局旧值；
                // 旧值已被别家档案持有（0.1.146 切供应商不清全局的残留）→ 同样只清全局，
                // 绝不复制给当前供应商（否则升级时又会把 A 家窗口装到 B 家）。
                val otherWindows = profiles.values
                    .filter { it.providerId != pid }
                    .mapNotNull { it.contextWindow }
                    .filter { it > 0 }
                val target = ProviderProfiles.planLegacyContextWindowMigration(
                    globalManual = globalManual,
                    providerWindow = existing.contextWindow,
                    otherProviderWindows = otherWindows,
                )?.providerWindow ?: existing.contextWindow
                profiles[pid] = existing.copy(
                    contextWindow = target,
                    updatedAt = System.currentTimeMillis(),
                )
                prefs[Keys.PROFILES] = json.encodeToString(profileSerializer, profiles)
                prefs[Keys.CONTEXT_WINDOW] = 0
                wrote = true
            }
        }.isSuccess
        return ok && wrote
    }

    /**
     * 老版本只有一个全局配置槽：为当前供应商补一份档案快照。
     * 迁移手动窗口/切换供应商时用，字段取自旧全局槽，保证档案不会只剩一个空 providerId。
     */
    private fun legacyProfileSnapshot(
        prefs: androidx.datastore.preferences.core.Preferences,
        providerId: String,
    ): ProviderProfile {
        val preset = ProviderRegistry.byId(providerId)
        val storedProtocol = prefs[Keys.PROTOCOL]?.let { name ->
            ProviderProtocol.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
        } ?: preset.protocol
        return ProviderProfile(
            providerId = providerId,
            baseUrl = prefs[Keys.BASE_URL]?.takeIf { it.isNotBlank() } ?: preset.baseUrl,
            protocol = ProviderRegistry.effectiveProtocol(providerId, storedProtocol),
            model = prefs[Keys.MODEL]?.takeIf { it.isNotBlank() } ?: preset.defaultModel,
        )
    }

    suspend fun setAutoCompact(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUTO_COMPACT] = enabled }
    }

    suspend fun setCustomInstructions(text: String) {
        context.settingsDataStore.edit { it[Keys.CUSTOM_INSTRUCTIONS] = text }
    }

    suspend fun setApprovalMode(mode: ApprovalMode) {
        context.settingsDataStore.edit { it[Keys.APPROVAL_MODE] = mode.name }
    }

    /** 执行深度（内部名 AgentLevel）：快速 / 标准 / 专家 / 自动。 */
    suspend fun setAgentLevel(level: AgentLevel) {
        context.settingsDataStore.edit { it[Keys.AGENT_LEVEL] = level.id }
    }

    /** 子代理：一次最多派几个任务（1~12；AI 按任务自己决定，不超过这个值）。 */
    suspend fun setSubagentMaxTasks(n: Int) {
        context.settingsDataStore.edit { it[Keys.SUBAGENT_MAX_TASKS] = n.coerceIn(1, 12) }
    }

    /** 子代理：单个子代理的上下文预算（tokens；0 = 不限）。 */
    suspend fun setSubagentContextTokens(tokens: Int) {
        context.settingsDataStore.edit {
            it[Keys.SUBAGENT_CONTEXT_TOKENS] = tokens.coerceIn(0, 1_000_000)
        }
    }

    suspend fun setSoundEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.SOUND] = enabled }
    }

    suspend fun setReasoningEffort(effort: ReasoningEffort) {
        context.settingsDataStore.edit { it[Keys.EFFORT] = effort.wire }
    }

    suspend fun setActiveConversation(id: Long) {
        context.settingsDataStore.edit { it[Keys.ACTIVE_CONV] = id }
    }

    /** 开关「让模型自己看屏幕」（截图是否发给有视觉的模型）。 */
    suspend fun setCloudBuildEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CLOUD_BUILD] = enabled }
    }

    suspend fun setScreenVisionEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.SCREEN_VISION] = enabled }
    }

    /** 开关执行浮层（"灵动岛"）。 */
    suspend fun setOverlayEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.OVERLAY] = enabled }
    }

    /** 审批/提问出现时是否强制切回 KAI（默认关：只提醒、不打断正在用的 App）。 */
    suspend fun setAutoReturnOnGate(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUTO_RETURN_ON_GATE] = enabled }
    }

    /** 开关「用出来的记忆」。 */
    /** 网页预览位置：聊天内联（true）/ 全屏浏览器（false）。 */
    suspend fun setInlineBrowserPreview(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.INLINE_BROWSER_PREVIEW] = enabled }
    }

    /** App/游戏验收位置：后台虚拟屏（true）/ 前台启动（false）。 */
    suspend fun setBackgroundAppVerify(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.BACKGROUND_APP_VERIFY] = enabled }
    }

    suspend fun setMemoryEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.MEMORY_ENABLED] = enabled }
    }

    /** 输入框语音输入开关（默认开；关闭后聊天输入框隐藏麦克风）。 */
    suspend fun setVoiceInputEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.VOICE_INPUT] = enabled }
    }

    /** 回答朗读开关（显示按钮 / 自动朗读 / 语速）。 */
    suspend fun setTtsEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.TTS_ENABLED] = enabled }
    }

    suspend fun setTtsAutoSpeak(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.TTS_AUTO_SPEAK] = enabled }
    }

    suspend fun setTtsSpeechRate(rate: Float) {
        context.settingsDataStore.edit { it[Keys.TTS_SPEECH_RATE] = rate.coerceIn(0.5f, 2.0f) }
    }

    /** 连续语音对话（说完自动发、答完自动听）。 */
    suspend fun setContinuousVoice(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CONTINUOUS_VOICE] = enabled }
    }

    /** 云同步开关（三期）：打开/关闭某类数据的上传与恢复。 */
    suspend fun setCloudSyncSkills(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CLOUD_SYNC_SKILLS] = enabled }
    }

    suspend fun setCloudSyncMcp(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CLOUD_SYNC_MCP] = enabled }
    }

    suspend fun setCloudSyncMemory(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CLOUD_SYNC_MEMORY] = enabled }
    }

    suspend fun setCloudSyncConversations(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CLOUD_SYNC_CONVERSATIONS] = enabled }
    }

    /** 自动同步开关：关闭后只有手动「立即同步」才上传。 */
    suspend fun setCloudSyncAuto(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.CLOUD_SYNC_AUTO] = enabled }
    }

    /**
     * 会员到期/非会员时强制关掉全部云同步开关（用户 2026-11-05 要求）：
     * 不能出现"已经不是会员，但账号数据开关还开着"的状态。
     * 本地数据不动，只停上传/恢复入口；重新开通后需要用户自己再打开。
     */
    suspend fun disableAllCloudSync() {
        context.settingsDataStore.edit {
            it[Keys.CLOUD_SYNC_SKILLS] = false
            it[Keys.CLOUD_SYNC_MCP] = false
            it[Keys.CLOUD_SYNC_MEMORY] = false
            it[Keys.CLOUD_SYNC_CONVERSATIONS] = false
            it[Keys.CLOUD_SYNC_AUTO] = false
        }
    }

    /** 记下"已经给哪个账号弹过恢复提示"，避免每次进列表都打扰。 */
    suspend fun setCloudRestorePromptedFor(email: String) {
        context.settingsDataStore.edit {
            it[Keys.CLOUD_RESTORE_PROMPTED_FOR] = email.trim().lowercase()
        }
    }

    suspend fun setOnboardingDone(done: Boolean) {
        context.settingsDataStore.edit { it[Keys.ONBOARDING] = done }
    }

    suspend fun currentConfig(): LlmConfig? = configFor(settings.first().providerId)

    /**
     * 任意供应商的可用配置（聊天、测试连接、渠道测试共用）。
     *
     * 2026-11-04：测试连接要能验证订阅账号是否"真能用"，所以这里统一处理四类订阅账号
     * （Claude/ChatGPT/Copilot/Gemini）的 token、额外头与项目 id；测试与真实聊天走同一套配置。
     */
    /**
     * 「测试连接」用的草稿配置：只覆盖正在编辑的地址/模型/Key，**不写 DataStore**。
     * 2026-11-15 审计 P0-2.2：以前测试连接先保存再测，Key 填错会把已经好用的配置覆盖掉。
     */
    data class LlmDraft(
        val baseUrl: String,
        val model: String,
        /** 空 = 沿用已保存的 Key（测试时输入框留空就是"测现有 Key"）。 */
        val apiKey: String? = null,
    )

    suspend fun configFor(providerId: String, draft: LlmDraft? = null): LlmConfig? {
        val s = settings.first()
        val preset = ProviderRegistry.byId(providerId)
        val active = providerId == s.providerId
        var baseUrl: String
        var model: String
        val protocol: com.mobileagent.llm.ProviderProtocol
        if (active) {
            baseUrl = s.baseUrl
            model = s.model
            protocol = s.protocol
        } else {
            val profile = profilesWithActive()[providerId]
            if (profile == null && draft == null) return null
            val resolved = if (profile != null) {
                ProviderProfiles.resolve(
                    profile = profile,
                    presetBaseUrl = preset.baseUrl,
                    presetProtocol = preset.protocol,
                    presetModel = preset.defaultModel,
                )
            } else {
                Triple(preset.baseUrl, preset.protocol, preset.defaultModel)
            }
            baseUrl = resolved.first
            protocol = resolved.second
            model = resolved.third
        }
        // 草稿值优先（测试连接专用；正式聊天传 null）。
        if (draft != null) {
            val draftBaseUrl = draft.baseUrl.trim()
            if (draftBaseUrl.isNotBlank()) baseUrl = draftBaseUrl
            val draftModel = draft.model.trim()
            if (draftModel.isNotBlank()) model = draftModel
        }
        if (baseUrl.isBlank() || model.isBlank()) return null
        // 强度按模型能力自适应：优先官方 /models 声明，其次模型族推断；
        // 模型不支持时回退为默认（不发送任何强度参数）
        val declared = modelCache(providerId)?.models?.firstOrNull { it.id == model }
            ?.supportedEfforts.orEmpty()
        val supported = com.mobileagent.llm.ModelCapabilities.effortsFor(model, declared)
        val effort = if (s.reasoningEffort in supported) s.reasoningEffort else ReasoningEffort.DEFAULT
        if (preset.authKind == com.mobileagent.llm.ProviderAuth.CLAUDE_OAUTH) {
            // 订阅账号：token 由 ClaudeAccountRepository 管理（临期自动刷新）；没登录 = 没有可用配置
            val token = claudeAccount.accessToken() ?: return null
            return LlmConfig(
                baseUrl = baseUrl,
                apiKey = token,
                model = model,
                protocol = com.mobileagent.llm.ProviderProtocol.ANTHROPIC,
                effort = effort,
                oauth = true,
            )
        }
        if (preset.authKind == com.mobileagent.llm.ProviderAuth.CHATGPT_OAUTH) {
            val account = chatGptAccount.validAccount() ?: return null
            return LlmConfig(
                baseUrl = baseUrl,
                apiKey = account.accessToken,
                model = model,
                protocol = com.mobileagent.llm.ProviderProtocol.OPENAI_RESPONSES,
                effort = effort,
                oauth = true,
                chatgptAccountId = account.accountId,
            )
        }
        if (preset.authKind == com.mobileagent.llm.ProviderAuth.COPILOT_OAUTH) {
            val account = githubCopilotAccount.validAccount() ?: return null
            return LlmConfig(
                baseUrl = baseUrl,
                apiKey = account.copilotToken,
                model = model,
                protocol = com.mobileagent.llm.ProviderProtocol.OPENAI,
                effort = effort,
                oauth = true,
                extraHeaders = copilotHeaders(),
            )
        }
        if (preset.authKind == com.mobileagent.llm.ProviderAuth.GEMINI_OAUTH) {
            val account = geminiAccount.validAccount() ?: return null
            return LlmConfig(
                baseUrl = baseUrl,
                apiKey = account.accessToken,
                model = model,
                protocol = com.mobileagent.llm.ProviderProtocol.GEMINI_CODE_ASSIST,
                effort = effort,
                oauth = true,
                codeAssistProject = account.project,
            )
        }
        return LlmConfig(
            baseUrl = baseUrl,
            apiKey = draft?.apiKey?.trim()?.takeIf { it.isNotBlank() } ?: getApiKey(providerId).orEmpty(),
            model = model,
            protocol = protocol,
            effort = effort,
            extraHeaders = providerExtraHeaders(providerId),
        )
    }

    suspend fun currentApprovalMode(): ApprovalMode = settings.first().approvalMode

    suspend fun getApiKey(providerId: String): String? = getApiKeys(providerId).firstOrNull()

    /** 某供应商的全部 Key（主 Key 在前，备用 Key 按保存顺序；明文只在内存）。 */
    suspend fun getApiKeys(providerId: String): List<String> {
        val prefs = context.settingsDataStore.data.first()
        return readKeyLists(prefs[Keys.KEYS_BLOB])[providerId].orEmpty()
            .mapNotNull { keystore.decrypt(it, providerId) }
            .filter { it.isNotBlank() }
    }

    /** 追加一个备用 Key（不覆盖主 Key）。返回 false 表示输入为空或已存在。 */
    suspend fun addBackupApiKey(providerId: String, rawKey: String): Boolean {
        val clean = rawKey.trim()
        if (clean.isBlank()) return false
        var added = false
        context.settingsDataStore.edit { prefs ->
            val keys = readKeyLists(prefs[Keys.KEYS_BLOB]).toMutableMap()
            val encrypted = keys[providerId].orEmpty()
            val existingPlain = encrypted.mapNotNull { keystore.decrypt(it, providerId) }
            if (clean in existingPlain) return@edit
            keys[providerId] = encrypted + keystore.encrypt(clean, providerId)
            prefs[Keys.KEYS_BLOB] = ApiKeyCodec.encode(keys)
            added = true
        }
        return added
    }

    /** 删除一个备用 Key（index 是完整列表下标；0 号主 Key 也允许删，删完由下一个顶上）。 */
    suspend fun removeApiKeyAt(providerId: String, index: Int) {
        context.settingsDataStore.edit { prefs ->
            val keys = readKeyLists(prefs[Keys.KEYS_BLOB]).toMutableMap()
            val list = keys[providerId].orEmpty().toMutableList()
            if (index !in list.indices) return@edit
            list.removeAt(index)
            if (list.isEmpty()) keys.remove(providerId) else keys[providerId] = list
            prefs[Keys.KEYS_BLOB] = ApiKeyCodec.encode(keys)
        }
    }

    // ---------- 模型列表缓存 ----------

    suspend fun modelCache(providerId: String): ModelCache? = allModelCaches()[providerId]

    suspend fun allModelCaches(): Map<String, ModelCache> {
        val prefs = context.settingsDataStore.data.first()
        val blob = prefs[Keys.MODELS_CACHE] ?: return emptyMap()
        return runCatching { json.decodeFromString(modelCacheSerializer, blob) }.getOrDefault(emptyMap())
    }

    suspend fun saveModelCache(cache: ModelCache) {
        context.settingsDataStore.edit { prefs ->
            val map = runCatching {
                prefs[Keys.MODELS_CACHE]?.let { json.decodeFromString(modelCacheSerializer, it) }
            }.getOrNull()?.toMutableMap() ?: mutableMapOf()
            map[cache.providerId] = cache
            prefs[Keys.MODELS_CACHE] = json.encodeToString(modelCacheSerializer, map)
        }
    }

    // ---------- 模型覆盖（别名 / 上下文 / 强度） ----------

    suspend fun allModelOverrides(): Map<String, ModelOverride> {
        val prefs = context.settingsDataStore.data.first()
        val blob = prefs[Keys.MODEL_OVERRIDES] ?: return emptyMap()
        return runCatching { json.decodeFromString(modelOverrideSerializer, blob) }.getOrDefault(emptyMap())
    }

    suspend fun modelOverride(providerId: String, modelId: String): ModelOverride? =
        allModelOverrides()[ModelOverride.key(providerId, modelId)]

    suspend fun saveModelOverride(providerId: String, modelId: String, override: ModelOverride?) {
        context.settingsDataStore.edit { prefs ->
            val map = runCatching {
                prefs[Keys.MODEL_OVERRIDES]?.let { json.decodeFromString(modelOverrideSerializer, it) }
            }.getOrNull()?.toMutableMap() ?: mutableMapOf()
            val key = ModelOverride.key(providerId, modelId)
            if (override == null || override.isEmpty) {
                map.remove(key)
            } else {
                map[key] = override
            }
            prefs[Keys.MODEL_OVERRIDES] = json.encodeToString(modelOverrideSerializer, map)
        }
    }

    /** 模型在界面上展示的名称：自定义别名 > 接口返回的名字 > 原始 id。 */
    suspend fun displayName(providerId: String, modelId: String): String {
        modelOverride(providerId, modelId)?.displayName?.takeIf { it.isNotBlank() }?.let { return it }
        val cache = modelCache(providerId)
        cache?.models?.firstOrNull { it.id == modelId }?.displayName?.let { return it }
        return modelId
    }

    /**
     * 推导应使用的上下文窗口：模型覆盖 > **该供应商档案的手动窗口** > 接口返回 > 供应商默认。
     * （老数据的全局手动值只在"当前供应商完全没有档案"时兜底；启动迁移后不再命中。）
     */
    suspend fun effectiveContextWindow(providerId: String? = null, modelId: String? = null): Int {
        return effectiveContextWindowWithSource(providerId, modelId).first
    }

    /**
     * 与 [effectiveContextWindow] 同一套优先级，额外告诉调用方"这个数字是哪来的"
     * （界面展示用：中转站接口读不到窗口时，用户能看懂现在按什么值在跑、要不要自己填）。
     *
     * 优先级：模型自定义 > **该供应商档案的手动窗口** > 全局旧值（仅老数据兜底）> 接口返回 > 供应商默认。
     * 全局旧值只在「**当前生效供应商完全没有档案**」时参与（旧版本单槽形态）；迁移后全局=0，不再命中。
     */
    suspend fun effectiveContextWindowWithSource(
        providerId: String? = null,
        modelId: String? = null,
    ): Pair<Int, String> {
        val s = settings.first()
        val pid = providerId ?: s.providerId
        val mid = modelId ?: s.model
        val prefs = context.settingsDataStore.data.first()
        val storedProfile = readProfiles(prefs)[pid]
        // 老数据兼容：全局旧值只属于"旧版本当前供应商"，且该供应商完全没有档案时才算它的窗口；
        // 其它供应商绝不能命中（否则又变成"A 家的窗口泄漏到 B 家"）。
        val legacyGlobalWindow = if (pid == s.providerId && storedProfile == null) s.contextWindow else 0
        val cache = modelCache(pid)
        val override = modelOverride(pid, mid)
        val resolved = ProviderProfiles.resolveContextWindow(
            modelOverride = override?.contextWindow,
            providerWindow = storedProfile?.contextWindow,
            globalManual = legacyGlobalWindow,
            // 2026-11-08 用户实测：接口/目录返回的窗口可能比上游实际支持的大很多（例如模型目录 1M，
            // 实际发 60 万就被上游判超限，导致“2% 就压缩”）。缓存值以供应商文档默认值封顶，
            // 用户仍可在模型/供应商设置里手动覆盖成真实窗口。
            cacheWindow = ProviderProfiles.safeCacheWindow(
                providerId = pid,
                cacheWindow = cache?.models?.firstOrNull { it.id == mid }?.contextWindow,
                providerDefault = defaultContextWindowFor(pid),
            ),
            providerDefault = defaultContextWindowFor(pid),
            modelWindowAuto = override?.contextWindowAuto == true,
        )
        // 2026-11-08 用户拍板：渠道返回多少上下文就用多少，不再拿供应商默认值封顶。
        // safeCacheWindow 已不再截断，这里直接把生效值与来源返回给界面。
        return resolved.tokens to resolved.source
    }

    /** 读取 Key 列表（兼容旧版单 Key 格式，见 [ApiKeyCodec]）。 */
    private fun readKeyLists(blob: String?): Map<String, List<String>> = ApiKeyCodec.decode(blob)
}

