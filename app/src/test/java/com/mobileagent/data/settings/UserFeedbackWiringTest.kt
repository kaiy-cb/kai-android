package com.mobileagent.data.settings

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户反馈三件事的接线守卫（2026-11-04 晚）：
 * 1) OpenCode Go 报 400 MissingSessionID → 必须在请求头带稳定的 `x-opencode-session`；
 * 2) 聊天模型面板渠道太多 → 必须可折叠；
 * 3) 没测通的配置显示"已配置" → 改为"已验证 / 已保存·尚未验证"。
 */
class UserFeedbackWiringTest {

    @Test
    fun openCodeRequestsCarryStableSessionHeader() {
        val src = source("data/settings/SettingsRepository.kt")
        assertTrue("必须带 x-opencode-session", src.contains("x-opencode-session"))
        assertTrue("session 必须按会话稳定（RunContextHolder）",
            src.contains("RunContextHolder.conversationId"))
        assertTrue("普通渠道构建必须应用额外头", src.contains("providerExtraHeaders(pid)"))
        assertTrue("统一配置构建也必须应用额外头", src.contains("providerExtraHeaders(providerId)"))
    }

    @Test
    fun providerVerificationIsPersistedOnlyAfterSuccessfulTest() {
        val repo = source("data/settings/SettingsRepository.kt")
        assertTrue("档案必须有 verifiedAt", source("data/settings/ProviderProfile.kt").contains("verifiedAt"))
        assertTrue("保存配置要把验证作废", repo.contains("verifiedAt = 0L"))
        assertTrue("必须提供标记验证结果的方法", repo.contains("markProfileVerified"))
        val vm = source("ui/settings/SettingsViewModel.kt")
        // 2026-11-15 用户反馈 P0：点「测试连接」不能把没保存的表单写进 DataStore（会盖掉好配置），
        // 所以测试只构造草稿配置；真正落盘发生在保存时，且只有「测过同一份配置」才记已验证。
        assertTrue("测试连接必须走草稿配置、不落盘",
            vm.contains("settings.configFor(f.providerId, draft)"))
        assertTrue("测试成功要记住指纹", vm.contains("lastVerifiedFingerprint = draftFingerprint("))
        assertTrue("保存时才写验证态", vm.contains("settings.markProfileVerified(f.providerId, true)"))
        assertTrue("测试连接不再直接写验证态",
            !vm.contains("settings.markProfileVerified(f.providerId, result.isSuccess)"))
        val listUi = source("ui/settings/SettingsSubpages.kt")
        assertTrue("列表页区分已验证/已保存（不再用红色未验证吓人）", listUi.contains("\"已验证\"") && listUi.contains("\"已保存\""))
    }

    @Test
    fun subscriptionAccountsCanBeReallyTested() {
        // 用户追问"订阅账号会不会也用不了"：测试连接必须真的发模型请求（不是只验证登录），
        // 且订阅账号与聊天用同一套配置（OAuth token/额外头/Code Assist 项目）。
        val dispatcher = source("llm/LlmDispatcher.kt")
        assertTrue("分发器必须提供真实测试", dispatcher.contains("suspend fun testConnection"))
        assertTrue("测试要真的发模型请求", dispatcher.contains("LlmMessage(Role.USER"))
        val repo = source("data/settings/SettingsRepository.kt")
        assertTrue("要能构造任意供应商配置",
            repo.contains("suspend fun configFor(providerId: String")
                && repo.contains("draft: LlmDraft? = null"))
        assertTrue("渠道测试也复用同一配置", repo.contains("val config = configFor(providerId) ?: return null"))
        val vm = source("ui/settings/SettingsViewModel.kt")
        assertTrue("设置页测试走真实分发", vm.contains("dispatcher.testConnection(config)"))
        assertTrue("订阅账号用当前配置测", vm.contains("settings.configFor(f.providerId"))
        val ui = source("ui/settings/SettingsSubpages.kt")
        assertTrue("订阅账号登录后显示测试按钮", ui.contains("accountLinked"))
    }

    @Test
    fun chatModelPanelProvidersAreCollapsible() {
        val chat = source("ui/chat/ChatScreen.kt")
        assertTrue("模型面板必须记录展开的渠道", chat.contains("expandedProviders"))
        assertTrue("必须有展开/收起图标", chat.contains("ExpandLess") && chat.contains("ExpandMore"))
        assertTrue("点渠道名可切换", chat.contains("expandedProviders - p.providerId"))
        // 2026-11-04 用户反馈：纯文字折叠不好看 → 改成渠道卡片
        assertTrue("渠道要用卡片呈现", chat.contains("ProviderGroupCard"))
        assertTrue("卡片内模型行选中态", chat.contains("ModelRowCard"))
    }

    @Test
    fun subagentRunsLocallyButMembershipStillCheckedByServer() {
        // 用户 2026-11-04 拍板：子代理模型调用全部本地直连（不再逐步走服务端），
        // 但派发前必须过服务端会员校验（非会员 100% 拿不到许可 → 用不了）。
        // 注意：单任务 spawn_agent 与并行 spawn_agents 两条路径都必须本地化。
        val single = source("tools/SubagentTool.kt")
        assertTrue("必须先向服务端申请许可", single.contains("runGuard.authorize(\"subagent\""))
        assertTrue("单任务模型调用要本地直连", single.contains("client.streamChat(routeConfig"))
        assertTrue("单任务不得再走服务端代调", !single.contains("runGuard.complete("))

        val parallel = source("tools/SpawnAgentsTool.kt")
        assertTrue("并行子代理也要申请许可", parallel.contains("runGuard.authorize(\"subagent\""))
        assertTrue("并行子代理本地直连", parallel.contains("localReply("))
        assertTrue("并行子代理不得再走服务端代调", !parallel.contains("runGuard.complete("))

        // 真机诊断：run 接口失败要能在 logcat 看到状态码/返回片段（不含 token/Key）
        val client = source("data/remote/KaiAccountClient.kt")
        assertTrue("run 接口失败要有诊断日志", client.contains("KAI_RUN"))
    }

    @Test
    fun updatePromptWaitsUntilNoTaskIsRunning() {
        // 2026-11-04 用户要求：所有页面可提示更新，但正在使用/跑任务时绝不打断。
        val nav = source("ui/nav/AppNav.kt")
        assertTrue("弹窗要按是否在跑任务来判定", nav.contains("UpdatePromptPolicy.shouldShow"))
        assertTrue("运行态要接进 AppNav", nav.contains("anyRunActive"))
        assertTrue("回前台要补检查", nav.contains("updateVm.checkIfStale()"))
        val vm = source("ui/nav/UpdateViewModel.kt")
        assertTrue("运行态来自 RunRegistry", vm.contains("runRegistry.running"))
        assertTrue("稍后要记住版本", vm.contains("dismissedVersionCode"))
    }

    @Test
    fun quickNewConversationKeepsMembershipUnlockedFromCache() {
        // 用户反馈：打开软件快速新建话题，有概率专家/自动档显示未解锁，过一会才恢复。
        // 修复：会员 + 权益快照落盘，冷启动先读缓存，再后台刷新。
        val repo = source("data/repo/EntitlementRepository.kt")
        assertTrue("冷启动要读会员缓存", repo.contains("MembershipCacheCodec.decode"))
        assertTrue("冷启动要读权益快照缓存", repo.contains("EntitlementSnapshotCodec.decode"))
        assertTrue("刷新成功要写缓存", repo.contains("MembershipCacheCodec.encode"))
        assertTrue("要能判断状态是否已知", repo.contains("fun hasKnownState()"))
        val vm = source("ui/membership/MembershipViewModel.kt")
        assertTrue("用到缓存时要补刷新", vm.contains("cachedStateNeedsRefresh()"))
        // 2026-11-15 无档位化：档位会员锁已随选择入口移除，聊天页只保留会员状态预拉。
        val chat = source("ui/chat/ChatScreen.kt")
        assertTrue("聊天页要预拉会员状态", chat.contains("membershipViewModel.refreshIfUnknown()"))
        val activity = source("MainActivity.kt")
        assertTrue("启动即预取会员/权益", activity.contains("entitlements.refreshMembership()"))
        // 2026-11-07 用户拍板：除云同步外全免费 —— 档位不再因会员态降级（旧断言随行为变化移除）。
        val loop = source("agent/AgentLoop.kt")
        assertFalse("档位不应再按会员态降级", loop.contains("effectiveWithMembership("))
        assertTrue("档位解析不再依赖会员态", loop.contains("val membershipActive = true"))
    }

    @Test
    fun autoModePicksModeAndExposesSubagentsByMode() {
        // 2026-11-07 四档：自动档开跑时选 日常/开发/逆向；子代理按档位（开发/逆向）开放。
        val levels = source("agent/AgentLevel.kt")
        assertTrue("要有自动选域函数", levels.contains("fun autoPickMode("))
        assertTrue("子代理边界由档位决定", levels.contains("fun subagentToolsExposed(effective: AgentLevel)"))
        val loop = source("agent/AgentLoop.kt")
        assertTrue("工具过滤必须走同一口径", loop.contains("AgentLevels.subagentToolsExposed(agentSpec.effective)"))
    }

    @Test
    fun webResearchRanksCachesAndExtractsJson() {
        // 2026-11-04 用户要求：结果按新鲜度/可信度排序、同对话缓存、JSON 只取字段。
        val web = source("tools/web/WebTools.kt")
        assertTrue("搜索要按新鲜度/可信度排序", web.contains("WebSearchRanker.rank("))
        assertTrue("web_fetch 要查对话缓存", web.contains("pageCache.get(") && web.contains("pageCache.put("))
        assertTrue("JSON 字段提取要接入", web.contains("JsonExtractor.project("))
        assertTrue("JSON 自动格式化要接入", web.contains("JsonExtractor.pretty("))
        assertTrue("新增 json_fields 参数", web.contains("\"json_fields\" to prop("))
        assertTrue("排序实现存在", source("tools/web/WebSearchRanker.kt").contains("fun rank("))
        assertTrue("缓存实现存在", source("tools/web/WebPageCache.kt").contains("fun get("))
    }

    @Test
    fun webSearchSupportsDeepResearchWithCitations() {
        // 2026-11-04 用户要求借鉴大厂：搜完直接读正文、来源编号、可引用。
        val web = source("tools/web/WebTools.kt")
        assertTrue("web_search 要有 deep 参数", web.contains("\"deep\" to prop("))
        assertTrue("支持限定站点", web.contains("\"site\" to prop(") && web.contains("site:"))
        assertTrue("要并发深读正文", web.contains("readTop("))
        assertTrue("来源要编号且带引用提示", web.contains("标注来源") && web.contains("["))
        assertTrue("去重要接上", web.contains("dedupeSearchHits"))
        val parser = source("tools/web/WebParser.kt")
        assertTrue("去重实现存在", parser.contains("fun dedupeSearchHits"))
    }

    @Test
    fun longWebContentCanBeReadInPages() {
        // 用户反馈：抓网页/JSON 被截断，担心丢关键信息。
        val web = source("tools/web/WebTools.kt")
        assertTrue("web_fetch 要支持 offset 分段", web.contains("\"offset\" to prop("))
        assertTrue("web_fetch 要用分段切片", web.contains("WebFetchSlice.slice("))
        assertTrue("返回要提示下次 offset", web.contains("offset="))
        assertTrue("max_chars 上限要放大", web.contains("coerceIn(500, 20000)"))
    }

    @Test
    fun providerConfigCanBeDeletedFromVisibleBottomAction() {
        // 用户反馈：找不到删除配置入口（原来藏在高级设置且只对自定义配置显示）。
        val ui = source("ui/settings/SettingsSubpages.kt")
        assertTrue("底部要有删除入口", ui.contains("删除此供应商配置"))
        assertTrue("删除要二次确认", ui.contains("删除「${'$'}{preset.label}」的配置？"))
        assertTrue("确认后调用删除并返回列表", ui.contains("viewModel.deleteProfile(preset.id, onDeleted)"))
    }

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }
}
