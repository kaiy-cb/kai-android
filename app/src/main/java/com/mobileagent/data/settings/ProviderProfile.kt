package com.mobileagent.data.settings

import com.mobileagent.llm.ProviderProtocol
import com.mobileagent.llm.ProviderRegistry
import java.net.URI
import kotlinx.serialization.Serializable

/**
 * 一条「供应商配置档案」。
 *
 * 用户反馈的真实问题：配置好 DeepSeek 之后，想换个中转站/别的供应商用，就得回设置里重填一遍，
 * 原来那家的地址/模型也被覆盖了。原因是从前只有**一个**全局配置槽（provider + baseUrl + model + protocol），
 * 换供应商 = 覆盖它。
 *
 * 现在每家供应商各自存一份档案（API Key 本来就是按供应商分开加密存的），
 * 于是：切回来不用重填、输入框里也能直接挑别家的模型。
 */
@Serializable
data class ProviderProfile(
    val providerId: String,
    /** 该供应商下用户实际填的地址（可能与预设不同，例如走了代理/中转） */
    val baseUrl: String = "",
    val protocol: ProviderProtocol = ProviderProtocol.OPENAI,
    /** 上次在这家供应商下用的模型 */
    val model: String = "",
    /** 展示名：自定义配置可以自己起名，留空时按「预设名 · 主机名」生成 */
    val label: String = "",
    /**
     * 用户勾选要保留在「聊天模型面板」里的模型 id。
     * 空列表 = 全部显示（兼容老数据/未勾选过的用户）。
     */
    val selectedModels: List<String> = emptyList(),
    /**
     * 用户为**这家供应商**手动填的上下文窗口（token）。
     *
     * 2026-11-04 修复：以前手动窗口是全局单值，给 DeepSeek 填大窗口后切到 GPT 也按旧值发，
     * 长会话切小窗口供应商时会被裁剪/压缩成摘要（用户反馈"换模型后像从零开始"）。
     * null/0 = 未填，继续回落到全局旧值（兼容老数据）。
     */
    val contextWindow: Int? = null,
    val updatedAt: Long = 0L,
    /**
     * 上次「测试连接」成功的绝对时间（0 = 从未验证）。
     *
     * 2026-11-04 用户反馈：只填过/保存过的配置页也会显示「已配置」，但可能根本连不通。
     * 列表页现在区分：已验证可用 / 已保存但未验证；只有测试连接成功才写这个字段。
     */
    val verifiedAt: Long = 0L,
)

/** 档案相关的纯逻辑（不碰 Android，可直接单测）。 */
object ProviderProfiles {

    /** 展示名：自定义档案默认带上主机名，多个中转站一眼能区分。 */
    fun labelFor(profile: ProviderProfile, presetLabel: String): String {
        profile.label.trim().takeIf { it.isNotBlank() }?.let { return it }
        if (!ProviderRegistry.isCustomId(profile.providerId)) return presetLabel
        val host = hostOf(profile.baseUrl) ?: return presetLabel
        return presetLabel + " · " + host
    }

    /** 从地址里取主机名（用于给自定义配置起名 / 去重）。 */
    fun hostOf(baseUrl: String): String? {
        val raw = baseUrl.trim()
        if (raw.isEmpty()) return null
        return runCatching { URI(raw).host?.takeIf { it.isNotBlank() } }.getOrNull()
    }

    /**
     * 已保存的档案 + 「当前正在用、但还没落成档案」的那一份。
     *
     * 用来兼容老版本：升级前只有单一配置槽，用户正在用的那家不该在列表里消失。
     */
    fun mergeWithActive(
        stored: Map<String, ProviderProfile>,
        activeProviderId: String,
        activeBaseUrl: String,
        activeModel: String,
        activeProtocol: ProviderProtocol,
        /** 当前全局「手动窗口」；只带给"在用但还没落档"的那一份（兼容老数据）。 */
        activeContextWindow: Int = 0,
    ): Map<String, ProviderProfile> {
        if (activeProviderId.isBlank()) return stored
        if (stored.containsKey(activeProviderId)) return stored
        if (activeBaseUrl.isBlank() && activeModel.isBlank()) return stored
        return stored + (
            activeProviderId to ProviderProfile(
                providerId = activeProviderId,
                baseUrl = activeBaseUrl,
                protocol = activeProtocol,
                model = activeModel,
                contextWindow = activeContextWindow.takeIf { it > 0 },
            )
            )
    }

    /** 上下文窗口解析结果：实际值 + 来源（界面/日志展示用）。 */
    data class ContextWindowResolution(val tokens: Int, val source: String)

    /** 「模型与渠道」配置页 A 列表页的一行（纯数据，可单测）。 */
    data class ProviderCard(
        val id: String,
        val label: String,
        val subtitle: String,
        val configured: Boolean,
        val active: Boolean,
        val custom: Boolean,
        /** 订阅套餐类（账号由用户自行提供，条款与风险自担）。 */
        val subscription: Boolean = false,
        /** 是否已验证可用（测试连接成功，或订阅账号已登录）。 */
        val verified: Boolean = false,
    )

    /**
     * 配置页 A 列表页的卡片数据（纯函数，可单测）。
     *
     * 规则：
     * - 预设全部列出，用户新增的多份自定义配置追加在后面；
     * - 「已配置」= 有档案，或正在用但还没落档（兼容老版本单配置槽）；
     * - 「当前在用」优先显示（active 置顶）；
     * - 副标题给接口主机，未配置的给"点此填写"。
     */
    /**
     * 删除当前供应商后，挑一个**真正可用**的替补：
     * 必须有接口地址；只有名字/空档案的自定义供应商不能接手"当前生效"，
     * 否则删除后旧地址会继续留在全局设置里，顶部仍显示已删除的供应商。
     */
    fun replacementAfterDelete(
        profiles: Map<String, ProviderProfile>,
        deletedId: String,
    ): ProviderProfile? = profiles.values
        .filter { it.providerId != deletedId && it.baseUrl.isNotBlank() }
        .maxByOrNull { it.verifiedAt }

    /**
     * 批量删除时的替补选择（2026-11-12 用户要求"长按多选删除"）。
     *
     * 和 [replacementAfterDelete] 的差别：**替补只能从"不在删除名单里"的配置中挑**。
     * 逐个删会有顺序问题——先删的那家可能把"马上也要被删的"选成替补，
     * 结果列表短暂切到一个已删除的供应商（顶部出现幽灵卡片）。
     *
     * @return 替补；没有任何可用幸存者时返回 null（调用方应清空全局地址/模型）
     */
    fun replacementAfterBatchDelete(
        profiles: Map<String, ProviderProfile>,
        deletedIds: Set<String>,
    ): ProviderProfile? = profiles.values
        .filter { it.providerId !in deletedIds && it.baseUrl.isNotBlank() }
        .maxByOrNull { it.verifiedAt }

    fun cards(
        profiles: Map<String, ProviderProfile>,
        activeProviderId: String,
        activeBaseUrl: String = "",
        activeModel: String = "",
        /** 已用订阅账号登录的供应商（如 claude_code）：没有档案也算"已配置"。 */
        linkedAccountIds: Set<String> = emptySet(),
    ): List<ProviderCard> {
        fun card(id: String, presetLabel: String, presetBaseUrl: String): ProviderCard {
            val profile = profiles[id]
            val active = id == activeProviderId
            val linked = id in linkedAccountIds
            val configured = profiles.containsKey(id) ||
                linked ||
                (active && (activeBaseUrl.isNotBlank() || activeModel.isNotBlank()))
            val verified = linked || (profile?.verifiedAt ?: 0L) > 0L
            val baseUrl = profile?.baseUrl?.takeIf { it.isNotBlank() } ?: presetBaseUrl
            val host = hostOf(baseUrl)
            val subtitle = when {
                active -> "当前在用" + (host?.let { " · $it" } ?: "")
                linked -> "订阅账号已登录" + (host?.let { " · $it" } ?: "")
                verified -> "已验证可用" + (host?.let { " · $it" } ?: "")
                configured -> "已保存 · 尚未验证"
                host != null -> host
                else -> "未配置 · 点此填写"
            }
            return ProviderCard(
                id = id,
                label = labelFor(profile ?: ProviderProfile(id), presetLabel),
                subtitle = subtitle,
                configured = configured,
                active = active,
                custom = ProviderRegistry.isCustomId(id),
                subscription = ProviderRegistry.byId(id).subscription,
                verified = verified,
            )
        }

        val presetIds = ProviderRegistry.presets.map { it.id }.toSet()
        val base = ProviderRegistry.presets.map { preset ->
            card(preset.id, preset.label, preset.baseUrl)
        }
        val extra = profiles.keys
            .filter { it !in presetIds && ProviderRegistry.isCustomId(it) }
            .sorted()
            .map { id ->
                val preset = ProviderRegistry.byId(id)
                card(id, preset.label, preset.baseUrl)
            }
        return (base + extra).sortedWith(
            compareByDescending<ProviderCard> { it.active }.thenByDescending { it.configured },
        )
    }

    /**
     * 上下文窗口解析（纯函数，可单测）。
     *
     * 优先级：模型自定义 > **该供应商手动窗口** > 全局手动（老数据兼容）> 接口返回 > 供应商默认。
     * 关键修复：手动窗口按供应商隔离，A 家填的窗口不能泄漏到 B 家。
     */
    /**
     * 接口/模型目录返回的上下文窗口。
     *
     * 2026-11-08 用户拍板：**渠道能拿到模型支持多少上下文，就按多少用**，不再用供应商默认值
     * 封顶（此前按 128k 封顶会让 1M 模型只按 13 万跑，用户明确反对这种"声明/生效两套值"）。
     * providerDefault 仅在接口没返回窗口时作为兜底（由 resolveContextWindow 使用）。
     * 用户手动填的 providerWindow/modelOverride 优先级仍更高。
     */
    fun safeCacheWindow(providerId: String, cacheWindow: Int?, providerDefault: Int): Int? {
        if (cacheWindow == null || cacheWindow <= 0) return null
        return cacheWindow
    }

    fun resolveContextWindow(
        modelOverride: Int?,
        providerWindow: Int?,
        globalManual: Int,
        cacheWindow: Int?,
        providerDefault: Int,
        /** 模型窗口是不是自动识别出来的（2026-11-20）：只影响来源标注，不影响取值。 */
        modelWindowAuto: Boolean = false,
    ): ContextWindowResolution {
        modelOverride?.takeIf { it > 0 }?.let {
            return ContextWindowResolution(it, if (modelWindowAuto) "自动识别" else "模型自定义")
        }
        providerWindow?.takeIf { it > 0 }?.let { return ContextWindowResolution(it, "该供应商设置") }
        if (globalManual > 0) return ContextWindowResolution(globalManual, "手动设置")
        cacheWindow?.takeIf { it > 0 }?.let { return ContextWindowResolution(it, "接口返回") }
        return ContextWindowResolution(providerDefault, "供应商默认")
    }

    /**
     * 老数据迁移计划（纯函数，可单测）。
     *
     * 2026-11-04 之前手动上下文窗口是**全局单值**：给 DeepSeek 填 200k 后切到 GPT，
     * 长会话会按 200k 去裁/压缩（或反过来切小窗口供应商时被压缩成摘要，用户反馈"像从零开始"）。
     * 现在窗口按供应商存进 [ProviderProfile.contextWindow]；升级时把全局旧值迁给**当前在用**的那家。
     *
     * - [globalManual] <= 0 → null（已迁移 / 从未设置；重复调用不再写盘，保证幂等）；
     * - 该供应商档案已有窗口 → [providerWindow] = null（保留档案新值，不覆盖），但仍需清全局旧值；
     * - 该供应商档案没有窗口（null/0）→ 把全局旧值写进档案，然后清全局旧值。
     *
     * [otherProviderWindows] 用于识别"全局旧值其实是某家档案的残留副本"：
     * 0.1.146 的 setContextWindow 同时写全局和当前供应商档案（但切供应商不会清全局），
     * 所以全局值可能属于**上一家**。只要其它任何一家档案里已有同一个值，就只清全局、
     * 不再复制给当前供应商——否则升级时又会把 A 家的窗口装到 B 家头上（正是要修的 bug）。
     */
    data class LegacyContextWindowMigration(
        /** 要写进当前供应商档案的窗口；null = 档案已有窗口（或旧值已归属别家），只清全局旧值。 */
        val providerWindow: Int?,
        /** 迁移完成后必须把全局 `contextWindow` 键清 0（弃用）。 */
        val clearGlobal: Boolean = true,
    )

    fun planLegacyContextWindowMigration(
        globalManual: Int,
        providerWindow: Int?,
        /** 其它供应商档案里已保存的窗口（不含当前供应商）；命中全局旧值 = 旧值已归属别家。 */
        otherProviderWindows: List<Int> = emptyList(),
    ): LegacyContextWindowMigration? {
        if (globalManual <= 0) return null
        val alreadyOwnedElsewhere = otherProviderWindows.any { it == globalManual }
        val target = globalManual.takeIf { !alreadyOwnedElsewhere && (providerWindow ?: 0) <= 0 }
        return LegacyContextWindowMigration(providerWindow = target)
    }

    /** 老数据是否还需要迁移：全局手动窗口仍在使用（>0）。迁移后恒 false，可安全重复调用。 */
    fun shouldMigrateLegacyContextWindow(globalManual: Int): Boolean = globalManual > 0

    /**
     * 聊天模型面板只展示用户勾选过的模型；没勾选（空）= 全部显示。
     *
     * 纯函数：不认识的 id 忽略、保持接口返回顺序。
     */
    fun applySelection(
        models: List<com.mobileagent.llm.ModelInfo>,
        selectedModels: List<String>,
    ): List<com.mobileagent.llm.ModelInfo> {
        if (selectedModels.isEmpty()) return models
        val allow = selectedModels.toHashSet()
        return models.filter { it.id in allow }
    }

    /**
     * 切换供应商时要用的三项配置：档案里的优先，没有就用预设默认值。
     * 返回 (baseUrl, protocol, model)。
     */
    fun resolve(
        profile: ProviderProfile?,
        presetBaseUrl: String,
        presetProtocol: ProviderProtocol,
        presetModel: String,
        requestedModel: String? = null,
    ): Triple<String, ProviderProtocol, String> {
        val baseUrl = profile?.baseUrl?.takeIf { it.isNotBlank() } ?: presetBaseUrl
        val protocol = profile?.protocol ?: presetProtocol
        val model = requestedModel?.takeIf { it.isNotBlank() }
            ?: profile?.model?.takeIf { it.isNotBlank() }
            ?: presetModel
        return Triple(baseUrl, protocol, model)
    }
}
