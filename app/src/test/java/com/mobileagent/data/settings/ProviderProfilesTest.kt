package com.mobileagent.data.settings

import com.mobileagent.llm.ProviderProtocol
import com.mobileagent.llm.ProviderRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「配置了哪些供应商就要保留哪些」的纯逻辑：
 * 每家一份档案、切换时用档案而不是预设默认值、自定义中转站可以有多份。
 */
class ProviderProfilesTest {

    @Test
    fun keepsLegacyActiveProviderVisibleAfterUpgrade() {
        // 老版本只有一个配置槽：升级后当前在用的那家不能从列表里消失
        val merged = ProviderProfiles.mergeWithActive(
            stored = emptyMap(),
            activeProviderId = "deepseek",
            activeBaseUrl = "https://api.deepseek.com/v1",
            activeModel = "deepseek-v4-pro",
            activeProtocol = ProviderProtocol.OPENAI,
        )
        assertEquals(1, merged.size)
        val profile = merged.getValue("deepseek")
        assertEquals("https://api.deepseek.com/v1", profile.baseUrl)
        assertEquals("deepseek-v4-pro", profile.model)
    }

    @Test
    fun deletingCurrentProviderNeverPicksAnEmptyProfileAsReplacement() {
        // 用户反馈：删掉当前 DeepSeek 后顶部仍显示它。原因是旁边有一个"只有名字、没有地址"
        // 的自定义档案，旧逻辑把它当替补切过去，结果全局地址没被清掉。
        val emptyCustom = ProviderProfile(providerId = "custom_empty", baseUrl = "", model = "")
        val validRelay = ProviderProfile(
            providerId = "custom_relay",
            baseUrl = "https://relay.example.com/v1",
            model = "gpt-5.2",
            verifiedAt = 123L,
        )
        val picked = ProviderProfiles.replacementAfterDelete(
            mapOf(
                "deepseek" to ProviderProfile(providerId = "deepseek", baseUrl = "https://api.deepseek.com", model = "x"),
                "custom_empty" to emptyCustom,
                "custom_relay" to validRelay,
            ),
            deletedId = "deepseek",
        )
        assertEquals("只有带接口地址的档案才能接手", "custom_relay", picked?.providerId)
        assertNull(
            "没有可用替补时返回 null（调用方会清空当前配置）",
            ProviderProfiles.replacementAfterDelete(
                mapOf(
                    "deepseek" to ProviderProfile(providerId = "deepseek", baseUrl = "https://api.deepseek.com", model = "x"),
                    "custom_empty" to emptyCustom,
                ),
                deletedId = "deepseek",
            ),
        )
    }

    @Test
    fun alreadySavedProfileIsNotOverwrittenByLegacySlot() {
        val stored = mapOf(
            "deepseek" to ProviderProfile(
                providerId = "deepseek",
                baseUrl = "https://my-proxy.example.com/v1",
                model = "deepseek-chat",
            ),
        )
        val merged = ProviderProfiles.mergeWithActive(
            stored, "deepseek", "https://api.deepseek.com/v1", "deepseek-v4-pro", ProviderProtocol.OPENAI,
        )
        assertEquals("用户自己填的地址不能被预设/旧槽覆盖", "https://my-proxy.example.com/v1", merged.getValue("deepseek").baseUrl)
    }

    @Test
    fun switchingBackRestoresThatProvidersOwnConfig() {
        val profile = ProviderProfile(
            providerId = "custom_2",
            baseUrl = "https://relay.example.com/v1",
            protocol = ProviderProtocol.OPENAI_RESPONSES,
            model = "gpt-5.2",
        )
        // 有档案：用档案的地址/协议/上次的模型
        val (url, protocol, model) = ProviderProfiles.resolve(
            profile = profile,
            presetBaseUrl = "",
            presetProtocol = ProviderProtocol.OPENAI,
            presetModel = "",
        )
        assertEquals("https://relay.example.com/v1", url)
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, protocol)
        assertEquals("gpt-5.2", model)

        // 选定某个模型时以它为准
        val (_, _, picked) = ProviderProfiles.resolve(profile, "", ProviderProtocol.OPENAI, "", requestedModel = "gpt-5.1")
        assertEquals("gpt-5.1", picked)

        // 没有档案：退回预设默认值
        val (presetUrl, presetProtocol, presetModel) = ProviderProfiles.resolve(
            null, "https://api.deepseek.com/v1", ProviderProtocol.OPENAI, "deepseek-v4-pro",
        )
        assertEquals("https://api.deepseek.com/v1", presetUrl)
        assertEquals(ProviderProtocol.OPENAI, presetProtocol)
        assertEquals("deepseek-v4-pro", presetModel)
    }

    @Test
    fun customRelaysGetTheirOwnIdsAndLabels() {
        assertEquals("custom", ProviderRegistry.nextCustomId(emptySet()))
        assertEquals("custom", ProviderRegistry.nextCustomId(setOf("deepseek")))
        assertEquals("custom_2", ProviderRegistry.nextCustomId(setOf("custom")))
        assertEquals("custom_3", ProviderRegistry.nextCustomId(setOf("custom", "custom_2")))

        assertTrue(ProviderRegistry.isCustomId("custom"))
        assertTrue(ProviderRegistry.isCustomId("custom_7"))
        assertFalse(ProviderRegistry.isCustomId("deepseek"))
        // 自定义端点允许不填 Key（很多中转站/自建端点不要 Key）
        assertTrue(ProviderRegistry.allowsEmptyKey("custom_7"))
        assertFalse(ProviderRegistry.allowsEmptyKey("deepseek"))
    }

    @Test
    fun labelDistinguishesSeveralRelays() {
        val a = ProviderProfile(providerId = "custom", baseUrl = "https://relay-a.example.com/v1")
        val b = ProviderProfile(providerId = "custom_2", baseUrl = "https://relay-b.example.com/v1")
        val labelA = ProviderProfiles.labelFor(a, "自定义")
        val labelB = ProviderProfiles.labelFor(b, "自定义")
        assertTrue(labelA, labelA.contains("relay-a.example.com"))
        assertTrue(labelB, labelB.contains("relay-b.example.com"))
        assertFalse("两份中转站的展示名必须能区分开", labelA == labelB)

        // 用户自己起名优先
        assertEquals("我的中转站", ProviderProfiles.labelFor(b.copy(label = "我的中转站"), "自定义"))
        // 预设供应商保持预设名
        assertEquals("DeepSeek 深度求索", ProviderProfiles.labelFor(ProviderProfile(providerId = "deepseek"), "DeepSeek 深度求索"))
    }

    @Test
    fun hostParsingIsForgiving() {
        assertEquals("api.deepseek.com", ProviderProfiles.hostOf("https://api.deepseek.com/v1"))
        assertEquals("127.0.0.1", ProviderProfiles.hostOf("http://127.0.0.1:11434/v1"))
        assertNull(ProviderProfiles.hostOf(""))
        assertNull(ProviderProfiles.hostOf("不是地址"))
    }

    // ---------- 2026-11-04：手动上下文窗口按供应商隔离 ----------

    @Test
    fun contextWindowPrefersModelThenProviderThenGlobalThenCacheThenDefault() {
        // 模型自定义最高
        val model = ProviderProfiles.resolveContextWindow(
            modelOverride = 500_000, providerWindow = 64_000, globalManual = 128_000,
            cacheWindow = 32_000, providerDefault = 128_000,
        )
        assertEquals(500_000, model.tokens)
        assertEquals("模型自定义", model.source)

        // 该供应商自己填的窗口 > 全局旧值（关键修复：A 家窗口不能泄漏到 B 家）
        val provider = ProviderProfiles.resolveContextWindow(
            modelOverride = null, providerWindow = 64_000, globalManual = 1_000_000,
            cacheWindow = 32_000, providerDefault = 128_000,
        )
        assertEquals(64_000, provider.tokens)
        assertEquals("该供应商设置", provider.source)

        // 老数据没有按供应商存过 → 才回落全局手动值
        val legacy = ProviderProfiles.resolveContextWindow(
            modelOverride = null, providerWindow = null, globalManual = 200_000,
            cacheWindow = 32_000, providerDefault = 128_000,
        )
        assertEquals(200_000, legacy.tokens)
        assertEquals("手动设置", legacy.source)

        // 接口返回 > 供应商默认
        val cache = ProviderProfiles.resolveContextWindow(
            modelOverride = null, providerWindow = 0, globalManual = 0,
            cacheWindow = 32_000, providerDefault = 128_000,
        )
        assertEquals(32_000, cache.tokens)
        assertEquals("接口返回", cache.source)

        val fallback = ProviderProfiles.resolveContextWindow(
            modelOverride = null, providerWindow = 0, globalManual = 0,
            cacheWindow = null, providerDefault = 128_000,
        )
        assertEquals(128_000, fallback.tokens)
        assertEquals("供应商默认", fallback.source)
    }

    @Test
    fun mergingLegacyActiveSlotCarriesGlobalWindowOnlyWhenMissing() {
        val merged = ProviderProfiles.mergeWithActive(
            stored = emptyMap(),
            activeProviderId = "deepseek",
            activeBaseUrl = "https://api.deepseek.com/v1",
            activeModel = "deepseek-chat",
            activeProtocol = ProviderProtocol.OPENAI,
            activeContextWindow = 200_000,
        )
        assertEquals(200_000, merged.getValue("deepseek").contextWindow)

        // 已有档案时不被旧槽覆盖（窗口也不覆盖）
        val stored = mapOf("deepseek" to ProviderProfile(providerId = "deepseek", contextWindow = 64_000))
        val kept = ProviderProfiles.mergeWithActive(
            stored, "deepseek", "x", "y", ProviderProtocol.OPENAI, activeContextWindow = 200_000,
        )
        assertEquals(64_000, kept.getValue("deepseek").contextWindow)

        // 全局旧值为 0：补出来的档案不能带窗口（0 不等于"手动窗口"）
        val zero = ProviderProfiles.mergeWithActive(
            stored = emptyMap(),
            activeProviderId = "deepseek",
            activeBaseUrl = "https://api.deepseek.com/v1",
            activeModel = "deepseek-chat",
            activeProtocol = ProviderProtocol.OPENAI,
            activeContextWindow = 0,
        )
        assertNull(zero.getValue("deepseek").contextWindow)
    }

    // ---------- 2026-11-04 F1-4：老全局窗口 → 当前供应商档案的一次性迁移 ----------

    @Test
    fun legacyGlobalWindowMigratesIntoCurrentProviderOnly() {
        // 老数据：全局手动窗口 200k、当前供应商档案没有窗口 → 写进档案并清全局
        val missing = ProviderProfiles.planLegacyContextWindowMigration(
            globalManual = 200_000, providerWindow = null,
        )
        assertNotNull(missing)
        assertEquals(200_000, missing!!.providerWindow)
        assertTrue(missing.clearGlobal)

        // 档案窗口 0 与 null 等价（都算"没填过"）
        val zero = ProviderProfiles.planLegacyContextWindowMigration(200_000, 0)
        assertEquals(200_000, zero!!.providerWindow)

        // 档案已有新窗口：保留用户的，不覆盖；但全局旧值仍要清（迁移收尾）
        val keep = ProviderProfiles.planLegacyContextWindowMigration(200_000, 64_000)
        assertNotNull(keep)
        assertNull(keep!!.providerWindow)
        assertTrue(keep.clearGlobal)

        // 0.1.146 残留：全局值其实是上一家档案里的副本（切供应商时没清全局）
        // → 只清全局，不能复制给当前供应商（否则又会把 A 家的窗口装到 B 家头上）
        val ownedElsewhere = ProviderProfiles.planLegacyContextWindowMigration(
            globalManual = 200_000,
            providerWindow = null,
            otherProviderWindows = listOf(200_000),
        )
        assertNotNull(ownedElsewhere)
        assertNull(ownedElsewhere!!.providerWindow)
        assertTrue(ownedElsewhere.clearGlobal)

        // 别家窗口是不同值 → 全局旧值确实没有归属，正常迁给当前供应商
        val different = ProviderProfiles.planLegacyContextWindowMigration(
            globalManual = 200_000,
            providerWindow = null,
            otherProviderWindows = listOf(64_000),
        )
        assertEquals(200_000, different!!.providerWindow)
    }

    @Test
    fun legacyWindowMigrationIsIdempotent() {
        // 已迁移 / 从未设置：没有计划 → 重复调用不再写盘（幂等）
        assertNull(ProviderProfiles.planLegacyContextWindowMigration(0, null))
        assertNull(ProviderProfiles.planLegacyContextWindowMigration(0, 64_000))
        assertNull(ProviderProfiles.planLegacyContextWindowMigration(-1, null))
        assertFalse(ProviderProfiles.shouldMigrateLegacyContextWindow(0))
        assertFalse(ProviderProfiles.shouldMigrateLegacyContextWindow(-5))
        assertTrue(ProviderProfiles.shouldMigrateLegacyContextWindow(1))
        assertTrue(ProviderProfiles.shouldMigrateLegacyContextWindow(200_000))
    }

    @Test
    fun oneProvidersWindowNeverLeaksIntoAnother() {
        // A 家填了 200k：解析 A 用 A 的窗口
        val a = ProviderProfiles.resolveContextWindow(
            modelOverride = null, providerWindow = 200_000, globalManual = 0,
            cacheWindow = null, providerDefault = 64 * 1024,
        )
        assertEquals(200_000, a.tokens)
        assertEquals("该供应商设置", a.source)

        // B 家没填：必须回落到 B 自己的接口/默认，绝不能命中 A 家窗口或全局旧值
        val b = ProviderProfiles.resolveContextWindow(
            modelOverride = null, providerWindow = null, globalManual = 0,
            cacheWindow = null, providerDefault = 64 * 1024,
        )
        assertEquals(64 * 1024, b.tokens)
        assertEquals("供应商默认", b.source)
    }

    // ---------- 配置页 A 列表页卡片（2026-11-04） ----------

    @Test
    fun cardsListPresetsPlusCustomProfiles() {
        val profiles = mapOf(
            "deepseek" to ProviderProfile(
                providerId = "deepseek",
                baseUrl = "https://api.deepseek.com/v1",
                model = "deepseek-chat",
            ),
            "custom_2" to ProviderProfile(
                providerId = "custom_2",
                baseUrl = "https://relay.example.com/v1",
                model = "claude-sonnet",
                label = "我的中转站",
            ),
        )
        val cards = ProviderProfiles.cards(
            profiles = profiles,
            activeProviderId = "deepseek",
            activeBaseUrl = "https://api.deepseek.com/v1",
            activeModel = "deepseek-chat",
        )
        // 预设都在 + 多份自定义都出现（不能只留一份）
        assertEquals(ProviderRegistry.presets.size + 1, cards.size)
        val deepseek = cards.first { it.id == "deepseek" }
        assertTrue(deepseek.configured)
        assertTrue(deepseek.active)
        assertEquals("当前在用 · api.deepseek.com", deepseek.subtitle)
        val custom = cards.first { it.id == "custom_2" }
        assertTrue(custom.custom)
        assertTrue(custom.configured)
        assertEquals("我的中转站", custom.label)
        // 只保存过、没测通：不再显示"已配置"，而是明确"已保存 · 尚未验证"
        assertEquals("已保存 · 尚未验证", custom.subtitle)
        assertFalse(custom.verified)
        // 订阅套餐类供应商在列表里要有标记（UI 显示"订阅"标签）
        val subscription = cards.first { it.id == "opencode_go" }
        assertTrue(subscription.subscription)
        assertFalse(cards.first { it.id == "deepseek" }.subscription)
        // 当前在用的排最前（两步式列表一眼看到）
        assertEquals("deepseek", cards.first().id)
    }

    @Test
    fun cardsTreatLegacyActiveSlotAsConfigured() {
        // 老版本只有一个配置槽、没有档案：正在用的那家要显示「已配置」，不能显示「未配置」
        val cards = ProviderProfiles.cards(
            profiles = emptyMap(),
            activeProviderId = "moonshot",
            activeBaseUrl = "https://api.moonshot.cn/v1",
            activeModel = "kimi-latest",
        )
        val moonshot = cards.first { it.id == "moonshot" }
        assertTrue(moonshot.configured)
        assertTrue(moonshot.active)
        // 其它家仍是未配置，副标题给预设主机名
        val unused = cards.first { it.id == "deepseek" }
        assertFalse(unused.configured)
        assertFalse(unused.active)
        assertEquals("api.deepseek.com", unused.subtitle)
    }

    @Test
    fun verifiedProfileShowsVerifiedInsteadOfSaved() {
        // 2026-11-04 用户反馈：没测通的配置也显示"已配置"。现在只有测试连接成功才算"已验证"
        val verifiedProfile = ProviderProfile(
            providerId = "deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-chat",
            verifiedAt = 123L,
        )
        val active = ProviderProfiles.cards(mapOf("deepseek" to verifiedProfile), "deepseek")
            .first { it.id == "deepseek" }
        assertTrue(active.verified)
        assertEquals("当前在用 · api.deepseek.com", active.subtitle)

        val inactiveVerified = ProviderProfiles.cards(
            mapOf(
                "moonshot" to ProviderProfile(
                    providerId = "moonshot",
                    baseUrl = "https://api.moonshot.cn/v1",
                    verifiedAt = 456L,
                ),
            ),
            activeProviderId = "deepseek",
        ).first { it.id == "moonshot" }
        assertTrue(inactiveVerified.verified)
        assertEquals("已验证可用 · api.moonshot.cn", inactiveVerified.subtitle)

        val savedOnly = ProviderProfiles.cards(
            mapOf("zhipu" to ProviderProfile(providerId = "zhipu", baseUrl = "https://open.bigmodel.cn/api/paas/v4")),
            activeProviderId = "deepseek",
        ).first { it.id == "zhipu" }
        assertFalse(savedOnly.verified)
        assertEquals("已保存 · 尚未验证", savedOnly.subtitle)
    }

    @Test
    fun unconfiguredProviderShowsHostFromPreset() {
        val cards = ProviderProfiles.cards(
            profiles = emptyMap(),
            activeProviderId = "deepseek",
            activeBaseUrl = "",
            activeModel = "",
        )
        val gemini = cards.first { it.id == "gemini" }
        assertFalse(gemini.configured)
        assertEquals("generativelanguage.googleapis.com", gemini.subtitle)
    }

    @Test
    fun linkedOauthAccountCountsAsConfigured() {
        // Claude Code 是"登录账号型"：没有 API Key 档案，但登录后也要显示已配置/已登录
        val cards = ProviderProfiles.cards(
            profiles = emptyMap(),
            activeProviderId = "deepseek",
            linkedAccountIds = setOf("claude_code"),
        )
        val claude = cards.first { it.id == "claude_code" }
        assertTrue(claude.configured)
        assertTrue(claude.subscription)
        assertEquals("订阅账号已登录 · api.anthropic.com", claude.subtitle)
        // 没登录的账号型供应商仍显示未配置
        val fresh = ProviderProfiles.cards(
            profiles = emptyMap(),
            activeProviderId = "deepseek",
        ).first { it.id == "claude_code" }
        assertFalse(fresh.configured)
        // ChatGPT/Codex 订阅账号登录后同样算已配置
        val chatGpt = ProviderProfiles.cards(
            profiles = emptyMap(),
            activeProviderId = "deepseek",
            linkedAccountIds = setOf("chatgpt_codex"),
        ).first { it.id == "chatgpt_codex" }
        assertTrue(chatGpt.configured)
        assertTrue(chatGpt.subscription)
        // GitHub Copilot 订阅账号同理
        val copilot = ProviderProfiles.cards(
            profiles = emptyMap(),
            activeProviderId = "deepseek",
            linkedAccountIds = setOf("copilot"),
        ).first { it.id == "copilot" }
        assertTrue(copilot.configured)
        assertTrue(copilot.subscription)
        // Gemini CLI 订阅账号同理
        val gemini = ProviderProfiles.cards(
            profiles = emptyMap(),
            activeProviderId = "deepseek",
            linkedAccountIds = setOf("gemini_cli"),
        ).first { it.id == "gemini_cli" }
        assertTrue(gemini.configured)
        assertTrue(gemini.subscription)
    }

    @Test
    fun `cached context window is used as-is without provider default cap`() {
        // 2026-11-08 用户拍板：渠道能拿到模型支持多少上下文就按多少用（不再按供应商默认值封顶）。
        assertEquals(1_048_576, ProviderProfiles.safeCacheWindow("deepseek", 1_048_576, 128 * 1024))
        assertEquals(1_048_576, ProviderProfiles.safeCacheWindow("custom_x", 1_048_576, 64 * 1024))
        assertEquals(32_768, ProviderProfiles.safeCacheWindow("deepseek", 32_768, 128 * 1024))
        assertNull(ProviderProfiles.safeCacheWindow("deepseek", null, 128 * 1024))
        assertNull(ProviderProfiles.safeCacheWindow("deepseek", 0, 128 * 1024))
    }

    @Test
    fun `custom provider fallback window is 128k`() {
        // 2026-11-20 用户拍板：自配渠道（中转站/自建端点）兜底从 64K 提到 128K。
        // 现代模型普遍 ≥128K；64K 会让长任务在约 45K 就压缩历史。
        assertEquals(128 * 1024, defaultContextWindowFor("custom"))
        assertEquals(128 * 1024, defaultContextWindowFor("custom_2"))
        assertEquals(128 * 1024, defaultContextWindowFor("deepseek"))
        assertEquals(200 * 1024, defaultContextWindowFor("anthropic"))
        assertEquals(1024 * 1024, defaultContextWindowFor("gemini"))
        // 本地小模型保持保守值（Ollama 常见 32K）
        assertEquals(32 * 1024, defaultContextWindowFor("ollama"))
    }

    @Test
    fun `auto learned window reports auto source`() {
        val auto = ProviderProfiles.resolveContextWindow(
            modelOverride = 131_072, providerWindow = null, globalManual = 0,
            cacheWindow = null, providerDefault = 128 * 1024, modelWindowAuto = true,
        )
        assertEquals(131_072, auto.tokens)
        assertEquals("自动识别", auto.source)

        // 用户手填的同值不能被标成自动识别
        val manual = ProviderProfiles.resolveContextWindow(
            modelOverride = 131_072, providerWindow = null, globalManual = 0,
            cacheWindow = null, providerDefault = 128 * 1024, modelWindowAuto = false,
        )
        assertEquals("模型自定义", manual.source)
    }
}
