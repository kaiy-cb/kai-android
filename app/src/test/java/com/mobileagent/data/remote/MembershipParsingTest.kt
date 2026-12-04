package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会员接口字段解析（契约 `docs/MEMBERSHIP-DESIGN-2026-10-28.md` §2.1）。
 *
 * UI 直接读这些字段，字段口径错了整页空白——所以用契约 JSON 原样锁住。
 */
class MembershipParsingTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses full membership response`() {
        val text = """
            {"plan":"pro","plan_expires":"2026-11-27 12:00:00.000Z","is_member":true,
             "days_left":30,"card_url":"https://api.example.com/card","price_note":"¥19/月",
             "benefits":["专家模式（付费）","自动模式（付费）"],
             "redeem_enabled":true,"contact":"support@api.example.com"}
        """.trimIndent()
        val info = MembershipParsing.parseMembership(json, text)
        assertEquals("pro", info.plan)
        assertEquals("2026-11-27 12:00:00.000Z", info.planExpires)
        assertTrue(info.isMember)
        assertEquals(30, info.daysLeft)
        assertEquals("https://api.example.com/card", info.cardUrl)
        assertEquals("¥19/月", info.priceNote)
        assertEquals(listOf("专家模式（付费）", "自动模式（付费）"), info.benefits)
        assertTrue(info.redeemEnabled)
        assertEquals("support@api.example.com", info.contact)
    }

    @Test
    fun `parses payload wrapped response`() {
        val text = """{"payload":{"plan":"team","is_member":true,"days_left":7}}"""
        val info = MembershipParsing.parseMembership(json, text)
        assertEquals("team", info.plan)
        assertTrue(info.isMember)
        assertEquals(7, info.daysLeft)
    }

    @Test
    fun `missing fields fall back to safe defaults`() {
        val info = MembershipParsing.parseMembership(json, "{}")
        assertEquals("free", info.plan)
        assertEquals("", info.planExpires)
        assertFalse(info.isMember)
        assertEquals(0, info.daysLeft)
        assertEquals("", info.cardUrl)
        assertTrue(info.benefits.isEmpty())
        assertFalse(info.redeemEnabled)
    }

    @Test
    fun `numeric strings and doubles are tolerated for days left`() {
        assertEquals(3, MembershipParsing.parseMembership(json, """{"days_left":"3"}""").daysLeft)
        assertEquals(4, MembershipParsing.parseMembership(json, """{"days_left":4.0}""").daysLeft)
    }

    @Test
    fun `parses redeem success envelope`() {
        val text = """
            {"ok":true,"plan":"pro","plan_expires":"2026-12-01 00:00:00.000Z",
             "days_left":30,"duration_label":"30天"}
        """.trimIndent()
        val envelope = MembershipParsing.parseRedeem(json, text)
        assertTrue(envelope.ok)
        assertEquals("pro", envelope.result.plan)
        assertEquals("2026-12-01 00:00:00.000Z", envelope.result.planExpires)
        assertEquals(30, envelope.result.daysLeft)
        assertEquals("30天", envelope.result.durationLabel)
    }

    @Test
    fun `redeem envelope without ok but with plan counts as success`() {
        val envelope = MembershipParsing.parseRedeem(json, """{"plan":"pro","days_left":7}""")
        assertTrue(envelope.ok)
    }

    @Test
    fun `redeem errors are mapped to user readable text without leaking reason`() {
        val invalid = MembershipParsing.redeemErrorMessage(
            json, 400, """{"error":"invalid_or_used"}""",
        )
        assertTrue(invalid.contains("无效"))
        assertFalse("不能泄露是哪种失败", invalid.contains("invalid_or_used"))

        assertTrue(
            MembershipParsing.redeemErrorMessage(json, 400, """{"error":"redeem_disabled"}""")
                .contains("暂未开放"),
        )
        assertTrue(
            MembershipParsing.redeemErrorMessage(json, 429, "{}").contains("频繁"),
        )
        assertTrue(
            MembershipParsing.redeemErrorMessage(json, 500, "server boom").contains("服务器"),
        )
        // 未知 400 也要有可执行文案，不能是空字符串
        assertTrue(MembershipParsing.redeemErrorMessage(json, 400, "{}").isNotBlank())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `non json body is rejected as format error`() {
        MembershipParsing.parseMembership(json, "<html>oops</html>")
    }
}
