package com.mobileagent.ui.membership

import com.mobileagent.agent.AgentLevel
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 会员体系 UI 模型（2026-10-28，契约 docs/MEMBERSHIP-DESIGN-2026-10-28.md §3）。
 *
 * 为什么单独一层：核心层给的是网络 DTO，页面不直接依赖 data 层类型；这里只留页面要展示的
 * 字段 + 纯格式化函数，便于 JVM 单测（不依赖 Compose / Hilt）。
 *
 * 安全边界：本文件与会员页只负责"展示与引导"。能不能用专家/自动档最终由服务端权益与
 * 执行侧（AgentLoop / EntitlementRepository）门禁决定；改这里不会多拿到任何权益。
 */
data class MembershipView(
    /** 服务端套餐标识：pro / team / enterprise（空 = 未知）。 */
    val plan: String = "",
    /** 到期时间原文（服务端 ISO 串，展示时格式化）。 */
    val planExpires: String = "",
    val isMember: Boolean = false,
    /** 服务端算好的剩余天数（客户端不自己算，避免时区/时钟差异）。 */
    val daysLeft: Int = 0,
    /** 卡网购买链接（云端配置，可随时改，不用发版）；空 = 未配置。 */
    val cardUrl: String = "",
    /** 价格说明（云端配置；不写死任何价格）。 */
    val priceNote: String = "",
    /** 权益列表（云端配置）。 */
    val benefits: List<String> = emptyList(),
    /** 兑换码入口是否开放（云端开关）。 */
    val redeemEnabled: Boolean = true,
    /** 客服联系方式（云端配置，可空）。 */
    val contact: String = "",
    /** 免费模式（服务端虚拟会员；关闭后自动恢复真实套餐）。 */
    val freeMode: Boolean = false,
    val freeModeLabel: String = "免费模式",
    val freeModeMode: String = "",
    val freeModeNote: String = "",
)

/**
 * 会员页状态（纯 UI 数据）。
 *
 * 注意：页面上的 🔒 与"回落标准档"只按**服务端会员状态**（[MembershipView.isMember]）判断，
 * 不按本地权益快照的 `canUseExpertModes()`——那个判定含快照新鲜度，冷启动还没拉到快照时
 * 会把真会员误判成"不可用"。真正的执行门禁在服务端与 AgentLoop，不依赖这里。
 */
data class MembershipUiState(
    val info: MembershipView? = null,
    /** 正在请求（首次进入或点刷新）。 */
    val loading: Boolean = false,
    /** 拉取失败的用户可读提示（需要联网）；成功为 null。 */
    val loadError: String? = null,
    val redeeming: Boolean = false,
    /** 兑换结果文案（成功/失败都写这里，页面直接展示）。 */
    val redeemFeedback: String? = null,
    val redeemSucceeded: Boolean = false,
) {
    val isMember: Boolean get() = info?.isMember == true

    /** 免费模式（只影响展示；服务端权益判定才是权威）。 */
    val isFreeMode: Boolean get() = info?.freeMode == true

    /** 是否已经拿到服务端会员状态（避免"还没拉到就提示回落标准档"）。 */
    val known: Boolean get() = info != null

    /**
     * 专家/自动档是否显示为**解锁**（2026-11-04 用户反馈：打开软件快速建话题会闪 🔒）。
     *
     * 还没拿到服务端状态时先乐观解锁：真正的付费门禁在服务端，客户端这一下只影响"要不要显示锁"；
     * 显示锁再秒变解锁比"先解锁后上锁"更让用户困惑，而且闪锁会让用户误以为会员丢了。
     * 已知是非会员时才锁。
     */
    val expertUnlocked: Boolean get() = isMember || !known
}

/** 会员相关文案与格式化（纯函数，JVM 可单测）。 */
object MembershipFormat {

    private const val DISPLAY_PATTERN = "yyyy-MM-dd HH:mm"
    private val displayFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern(DISPLAY_PATTERN)
    private val displayDateOnly: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /**
     * 到期时间展示（2026-11-19 挑刺审计优化）：离到期还有 7 天以上只显示日期
     * （用户不需要知道下个月哪一分钟过期）；临期 7 天内显示到分钟（用户要知道确切失效点）。
     * 解析失败时原样截断展示，不吞信息。now 可注入（测试传固定时钟）。
     */
    fun expiryLabel(raw: String, zone: ZoneId = ZoneId.systemDefault(), now: java.time.Instant = java.time.Instant.now()): String {
        val text = raw.trim()
        if (text.isEmpty()) return "—"
        val instant = parseInstant(text)
        return if (instant != null) {
            val zoned = instant.atZone(zone)
            val daysLeft = java.time.Duration.between(now, instant).toDays()
            if (daysLeft > 7) displayDateOnly.format(zoned) else displayFormatter.format(zoned)
        } else {
            text.replace('T', ' ').take(DISPLAY_PATTERN.length)
        }
    }

    /** 剩余天数文案（服务端给值；0 = 今天到期，负数 = 已过期）。 */
    fun daysLabel(daysLeft: Int): String = when {
        daysLeft > 1 -> "剩余 $daysLeft 天"
        daysLeft == 1 -> "剩余 1 天"
        daysLeft == 0 -> "今天到期"
        else -> "已过期"
    }

    /**
     * 按**到期时间**自己算剩余时长（2026-10-28 修 bug：1 小时兑换码曾显示"剩余 1 天"）。
     *
     * 服务端 `days_left` 是取整天数（1 小时 → 1 天），只看它会严重误导；
     * 这里用 `planExpires - now`：
     * - < 1 天：显示「剩余 N 小时」；< 1 小时：「剩余 N 分钟」；
     * - ≥ 1 天：显示「剩余 N 天」；
     * - 已过期：「已过期」。
     *
     * @return null = 到期时间解析不了（调用方回退服务端 days_left）
     */
    fun remainingLabel(
        planExpires: String,
        now: Instant = Instant.now(),
    ): String? {
        val expiry = parseInstant(planExpires) ?: return null
        val totalSeconds = Duration.between(now, expiry).seconds
        if (totalSeconds <= 0L) return "已过期"
        val days = totalSeconds / 86_400L
        if (days >= 1L) return "剩余 $days 天"
        val hours = totalSeconds / 3_600L
        if (hours >= 1L) return "剩余 $hours 小时"
        // 不足 1 小时：按分钟（向上取整，别让"还剩 30 秒"显示成 0 分钟）
        val minutes = ((totalSeconds + 59L) / 60L).coerceAtLeast(1L)
        return if (minutes >= 60L) "剩余 1 小时" else "剩余 $minutes 分钟"
    }

    /**
     * 「到期 yyyy-MM-dd HH:mm（剩余 …）」。
     *
     * 剩余时长优先按 planExpires 实际时间差算（小时/分钟/天）；解析失败才回退服务端 days_left。
     */
    fun expirySummary(
        planExpires: String,
        daysLeft: Int,
        zone: ZoneId = ZoneId.systemDefault(),
        now: Instant = Instant.now(),
    ): String {
        val remaining = remainingLabel(planExpires, now) ?: daysLabel(daysLeft)
        return "到期 ${expiryLabel(planExpires, zone, now)}（$remaining）"
    }

    /**
     * 用户可见的到期时间，例如「到期 2026-10-30 21:47」。
     *
     * 2026-10-28 用户要求：会员卡片只显示"会员 · 已开通 + 到期时间"，
     * **不显示**剩余天数、也不显示套餐名（专业版/团队版等）。
     * 剩余时长逻辑仍保留（[remainingLabel]），后台/内部判断还会用。
     */
    fun expiryLine(planExpires: String, zone: ZoneId = ZoneId.systemDefault(), now: java.time.Instant = java.time.Instant.now()): String =
        "到期 ${expiryLabel(planExpires, zone, now)}"

    /** 套餐展示名（仅管理台/内部用；用户端卡片不再展示）。 */
    fun planLabel(plan: String): String = when (plan.trim().lowercase(Locale.ROOT)) {
        "pro" -> "专业版"
        "team" -> "团队会员"
        "enterprise" -> "企业会员"
        else -> "会员"
    }

    /** 兑换码规范化：去首尾空白 + 大写（服务端还会再规范化一次，这里只为显示/提交一致）。 */
    fun normalizeRedeemCode(raw: String): String = raw.trim().uppercase(Locale.ROOT)

    /**
     * 购买区价格文案：云端没配价格时不写“未配置”（内部实现词），
     * 只说“以购买页为准”，用户知道下一步去哪看。
     */
    fun priceLabel(priceNote: String): String =
        priceNote.trim().ifBlank { "价格以购买页为准" }

    /**
     * 服务端权益里已经由页面顶部“会员能做什么”讲过的两项（云端环境/云同步），
     * 在下方“更多权益”里去掉，避免同一句话出现两遍。
     *
     * 只做展示去重，不改权益本身；服务端配置的顺序与措辞保持原样。
     */
    fun extraBenefits(benefits: List<String>): List<String> {
        val core = listOf("云同步", "换机恢复", "云端环境", "云端构建", "云端分析")
        return benefits
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { line -> core.none { keyword -> line.contains(keyword) } }
            .distinct()
    }

    /** 拉取会员信息失败的提示（必须是"用户能懂且能行动"的一句话）。 */
    fun loadErrorMessage(raw: String?): String {
        val text = raw?.trim().orEmpty()
        // 核心层已经把超时/断网翻成中文（"连接超时：…"/"网络连接失败：…"），原样展示更具体。
        if (text.any { it.code in 0x4E00..0x9FFF }) return text
        val lower = text.lowercase(Locale.ROOT)
        return when {
            lower.contains("unauthenticated") || lower.contains("not logged") ->
                "请先登录后再查看会员信息。"
            lower.contains("offline") || lower.contains("network") || lower.contains("timeout") ->
                "需要联网获取会员信息，请检查网络后重试。"
            else -> "暂时无法获取会员信息，请检查网络后重试。"
        }
    }

    /** 兑换失败的提示：仓库若已给可读中文就原样展示，否则按错误码映射成人话。 */
    fun redeemErrorMessage(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return "兑换失败，请稍后重试。"
        // 已经是中文可读文案（核心层/服务端给的），直接展示，不再套壳。
        if (text.any { it.code in 0x4E00..0x9FFF }) return text
        val lower = text.lowercase(Locale.ROOT)
        return when {
            lower.contains("invalid_or_used") -> "兑换码无效或已被使用。"
            lower.contains("unauthenticated") || lower.contains("not logged") -> "请先登录后再兑换。"
            lower.contains("disabled") -> "兑换功能暂未开放。"
            lower.contains("offline") || lower.contains("network") ||
                lower.contains("timeout") -> "网络异常，请检查网络后重试。"
            else -> "兑换失败，请稍后重试。"
        }
    }

    /**
     * 服务端到期串解析：兼容 `2026-11-27T10:30:00.000Z`、`2026-11-27 10:30:00.000Z`、
     * `+08:00` 偏移与无时区（按 UTC）四种形态。
     */
    private fun parseInstant(raw: String): java.time.Instant? {
        val iso = raw.replace(' ', 'T')
        runCatching { return OffsetDateTime.parse(iso).toInstant() }
        runCatching { return LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC) }
        return null
    }
}

/**
 * 2026-11-05 用户拍板：专家/自动对所有用户开放，不再显示会员锁。
 * 云同步仍是会员功能，锁提示在云同步页面处理。
 */
fun AgentLevel.isMembershipOnly(): Boolean = false
