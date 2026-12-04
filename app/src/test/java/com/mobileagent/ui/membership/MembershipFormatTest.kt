package com.mobileagent.ui.membership

import com.mobileagent.agent.AgentLevel
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会员页纯逻辑单测（不依赖 Compose / Hilt / 网络）：
 * 到期时间格式化、剩余时长（小时/分钟/天）、兑换与拉取失败的用户可读提示、会员专属档位判定。
 *
 * 时间格式化统一用固定 ZoneId + 固定 now，避免测试机时区/时钟导致 flaky。
 */
class MembershipFormatTest {

    private val utc: ZoneId = ZoneId.of("UTC")
    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")

    /** 固定基准时间：2026-11-27T09:30:00Z（到期前 1 小时）。 */
    private val now: Instant = Instant.parse("2026-11-27T09:30:00Z")

    @Test
    fun `expiry label formats iso zulu time`() {
        // 2026-11-19：临期（基准 now 后 1 小时）显示到分钟；now 注入固定时钟防漂移。
        assertEquals(
            "2026-11-27 10:30",
            MembershipFormat.expiryLabel("2026-11-27T10:30:00.000Z", utc, now),
        )
    }

    @Test
    fun `expiry label shows date only when far away`() {
        // 2026-11-19 挑刺审计：离到期 >7 天只显示日期（哪一分钟过期用户不关心）。
        val far = now.plusSeconds(20L * 24 * 3600)
        val label = MembershipFormat.expiryLabel(far.toString(), utc, now)
        assertEquals(10, label.length) // yyyy-MM-dd
        assertTrue(label.startsWith(far.atZone(utc).year.toString()))
    }

    @Test
    fun `expiry line shows only absolute expiry without remaining or plan`() {
        // 2026-10-28 用户要求：会员卡片只显示「到期 yyyy-MM-dd HH:mm」，
        // 不能出现"剩余 N 天"或"套餐：专业版"。
        val line = MembershipFormat.expiryLine("2026-11-27T10:30:00.000Z", utc, now)
        assertEquals("到期 2026-11-27 10:30", line)
        assertFalse(line.contains("剩余"))
        assertFalse(line.contains("套餐"))
    }

    @Test
    fun `expiry label respects device zone`() {
        // 服务端发 UTC 10:30 → 上海时区用户看到 18:30（用户按本地时间理解到期）
        assertEquals(
            "2026-11-27 18:30",
            MembershipFormat.expiryLabel("2026-11-27T10:30:00.000Z", shanghai, now),
        )
    }

    @Test
    fun `expiry label accepts pocketbase space separated date`() {
        assertEquals(
            "2026-11-27 10:30",
            MembershipFormat.expiryLabel("2026-11-27 10:30:00.000Z", utc, now),
        )
    }

    @Test
    fun `expiry label accepts offset and no-zone forms`() {
        assertEquals("2026-11-27 10:30", MembershipFormat.expiryLabel("2026-11-27T18:30:00+08:00", utc, now))
        // 不带时区的串按 UTC 解释（服务端统一 ISO，不猜本地时区）
        assertEquals("2026-11-27 10:30", MembershipFormat.expiryLabel("2026-11-27T10:30:00", utc, now))
    }

    @Test
    fun `expiry label falls back to raw text when unparsable`() {
        assertEquals("2026/11/27 10:30", MembershipFormat.expiryLabel("2026/11/27 10:30", utc))
        assertEquals("—", MembershipFormat.expiryLabel("   ", utc))
    }

    @Test
    fun `days label covers remaining today and expired`() {
        assertEquals("剩余 30 天", MembershipFormat.daysLabel(30))
        assertEquals("剩余 1 天", MembershipFormat.daysLabel(1))
        assertEquals("今天到期", MembershipFormat.daysLabel(0))
        assertEquals("已过期", MembershipFormat.daysLabel(-3))
    }

    @Test
    fun `remaining label uses hours for under one day`() {
        // 1 小时兑换码：必须显示"剩余 1 小时"，不能显示"剩余 1 天"（旧 bug）
        assertEquals(
            "剩余 1 小时",
            MembershipFormat.remainingLabel("2026-11-27T10:30:00Z", now),
        )
        assertEquals(
            "剩余 23 小时",
            MembershipFormat.remainingLabel("2026-11-28T08:30:00Z", now),
        )
    }

    @Test
    fun `remaining label uses minutes under one hour`() {
        assertEquals(
            "剩余 30 分钟",
            MembershipFormat.remainingLabel("2026-11-27T10:00:00Z", now),
        )
        assertEquals(
            "剩余 1 分钟",
            MembershipFormat.remainingLabel("2026-11-27T09:30:10Z", now),
        )
    }

    @Test
    fun `remaining label uses days from two days up`() {
        assertEquals(
            "剩余 2 天",
            MembershipFormat.remainingLabel("2026-11-29T09:30:00Z", now),
        )
        assertEquals(
            "剩余 30 天",
            MembershipFormat.remainingLabel("2026-12-27T09:30:00Z", now),
        )
        assertEquals(
            "剩余 1 天",
            MembershipFormat.remainingLabel("2026-11-28T09:30:00Z", now),
        )
    }

    @Test
    fun `remaining label handles expired and unparsable`() {
        assertEquals(
            "已过期",
            MembershipFormat.remainingLabel("2026-11-27T08:30:00Z", now),
        )
        assertNull(
            "解析不了 → caller 回退服务端 days_left",
            MembershipFormat.remainingLabel("2026/11/27 10:30", now),
        )
        assertNull(MembershipFormat.remainingLabel("", now))
    }

    @Test
    fun `expiry summary matches contract wording`() {
        // 固定 now：剩余 1 小时（不是服务端取整的 1 天）
        assertEquals(
            "到期 2026-11-27 10:30（剩余 1 小时）",
            MembershipFormat.expirySummary("2026-11-27T10:30:00Z", 1, utc, now),
        )
        // 解析不了到期时间时，回退服务端 days_left
        assertEquals(
            "到期 2026/11/27 10:30（剩余 30 天）",
            MembershipFormat.expirySummary("2026/11/27 10:30", 30, utc, now),
        )
    }

    @Test
    fun `plan label maps known plans and falls back to member`() {
        assertEquals("专业版", MembershipFormat.planLabel("pro"))
        assertEquals("团队会员", MembershipFormat.planLabel("team"))
        assertEquals("企业会员", MembershipFormat.planLabel("enterprise"))
        assertEquals("会员", MembershipFormat.planLabel(""))
        assertEquals("会员", MembershipFormat.planLabel("whatever"))
    }

    @Test
    fun `redeem code is normalized for display and submission`() {
        assertEquals("KA-ABCD-EFGH", MembershipFormat.normalizeRedeemCode("  ka-abcd-efgh "))
        assertEquals("KA1234", MembershipFormat.normalizeRedeemCode("ka1234"))
    }

    @Test
    fun `load error messages are readable`() {
        assertEquals(
            "需要联网获取会员信息，请检查网络后重试。",
            MembershipFormat.loadErrorMessage("network unavailable"),
        )
        assertEquals(
            "请先登录后再查看会员信息。",
            MembershipFormat.loadErrorMessage("unauthenticated"),
        )
        assertEquals(
            "暂时无法获取会员信息，请检查网络后重试。",
            MembershipFormat.loadErrorMessage(null),
        )
        // 核心层已给中文（超时/断网）→ 原样展示，更具体
        assertEquals(
            "连接超时：请检查网络后重试",
            MembershipFormat.loadErrorMessage("连接超时：请检查网络后重试"),
        )
    }

    @Test
    fun `redeem errors are translated to actionable text`() {
        // 服务端/核心层已给中文可读文案 → 原样展示
        assertEquals("兑换码无效或已被使用", MembershipFormat.redeemErrorMessage("兑换码无效或已被使用"))
        assertEquals("兑换码无效或已被使用。", MembershipFormat.redeemErrorMessage("invalid_or_used"))
        assertEquals("请先登录后再兑换。", MembershipFormat.redeemErrorMessage("unauthenticated"))
        assertEquals("兑换功能暂未开放。", MembershipFormat.redeemErrorMessage("redeem_disabled"))
        assertEquals("网络异常，请检查网络后重试。", MembershipFormat.redeemErrorMessage("network error"))
        assertEquals("兑换失败，请稍后重试。", MembershipFormat.redeemErrorMessage(null))
        assertEquals("兑换失败，请稍后重试。", MembershipFormat.redeemErrorMessage("   "))
    }

    @Test
    fun `price label never leaks unconfigured wording`() {
        // 云端没配价格时，只告诉用户去哪看，不暴露“未配置”这种内部状态。
        assertEquals("价格以购买页为准", MembershipFormat.priceLabel(""))
        assertEquals("价格以购买页为准", MembershipFormat.priceLabel("   "))
        assertEquals("7 天 9.9 元 / 30 天 39.9 元", MembershipFormat.priceLabel(" 7 天 9.9 元 / 30 天 39.9 元 "))
    }

    @Test
    fun `extra benefits removes core value lines and duplicates`() {
        // 固定价值区已经讲云同步/云端环境，下面“更多权益”里不要重复。
        val benefits = listOf(
            "云同步（换机恢复聊天记录）",
            "云端环境（构建与逆向分析）",
            "更多模型额度",
            "  ",
            "更多模型额度",
            "优先支持",
        )
        assertEquals(listOf("更多模型额度", "优先支持"), MembershipFormat.extraBenefits(benefits))
        assertEquals(emptyList<String>(), MembershipFormat.extraBenefits(emptyList()))
    }

    @Test
    fun `no execution level requires membership anymore`() {
        // 2026-11-05 用户拍板：专家/自动/子代理对所有用户开放，只有云同步是会员功能。
        AgentLevel.entries.forEach { level ->
            assertFalse("${level.id} 不应再显示会员锁", level.isMembershipOnly())
        }
    }

    @Test
    fun `ui state derives member flags from server info`() {
        // 还没拉到状态：不能据此弹"回落标准档"（known=false），也不显示已开通
        val unknown = MembershipUiState()
        assertFalse(unknown.isMember)
        assertFalse(unknown.known)

        // 拉到非会员：known=true（UI 可以据此回落标准档）
        val nonMember = MembershipUiState(info = MembershipView(isMember = false))
        assertFalse(nonMember.isMember)
        assertTrue(nonMember.known)

        // 已开通会员
        val member = MembershipUiState(
            info = MembershipView(
                plan = "pro",
                planExpires = "2026-11-27T10:30:00Z",
                isMember = true,
                daysLeft = 30,
            ),
        )
        assertTrue(member.isMember)
        assertTrue(member.known)
    }
}
