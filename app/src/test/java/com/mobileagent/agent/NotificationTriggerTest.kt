package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通知触发规则的纯逻辑：解析宽容但不静默、匹配按包名+关键词、冷却与内容去重防通知风暴。
 * 这些规则直接决定"会不会替用户乱触发任务、乱烧钱"，必须锁死。
 */
class NotificationTriggerTest {

    @Test
    fun parsesMinimalRule() {
        val parsed = NotificationTrigger.parse("on com.tencent.mm -> 12 记下这条消息")
        assertEquals(0, parsed.badLines.size)
        assertEquals(1, parsed.rules.size)
        val rule = parsed.rules[0]
        assertEquals("com.tencent.mm", rule.packageName)
        assertNull(rule.keyword)
        assertEquals(12L, rule.conversationId)
        assertEquals("记下这条消息", rule.instruction)
        assertEquals(NotificationTrigger.DEFAULT_COOLDOWN_MS, rule.cooldownMs)
    }

    @Test
    fun parsesKeywordWithSpacesAndCustomCooldown() {
        val parsed = NotificationTrigger.parse("on com.x.app say 您的 验证码 every 300 -> 7 把验证码记到 notes/codes.md")
        assertEquals(0, parsed.badLines.size)
        val rule = parsed.rules[0]
        assertEquals("您的 验证码", rule.keyword)
        assertEquals(300_000L, rule.cooldownMs)
        assertEquals(7L, rule.conversationId)
    }

    @Test
    fun wildcardPackageAndCommentsAreSupported() {
        val parsed = NotificationTrigger.parse(
            "# 注释\non * say 验证码 -> 5 记录验证码\n\non com.a -> 1 做点事\n",
        )
        assertEquals(0, parsed.badLines.size)
        assertEquals(2, parsed.rules.size)
        assertEquals("*", parsed.rules[0].packageName)
    }

    @Test
    fun badLinesAreReportedNotSilentlyDropped() {
        val parsed = NotificationTrigger.parse(
            "on com.a 12 指令\n" +                     // 缺 ->
                "on com.a -> x 指令\n" +               // 会话 ID 不是数字
                "on com.a -> 3\n" +                    // 缺指令
                "包名 com.a -> 3 指令\n" +             // 没以 on 开头
                "on com.a say -> 3 指令\n" +           // say 后没关键词
                "on com.a every abc -> 3 指令\n",      // every 不是数字
        )
        assertEquals(0, parsed.rules.size)
        assertEquals(6, parsed.badLines.size)
        assertTrue(parsed.badLines[0].contains("第 1 行"))
    }

    @Test
    fun matchingUsesPackageAndKeywordAcrossTitleAndText() {
        val pkgRule = NotificationTrigger.parse("on com.tencent.mm -> 1 x").rules[0]
        assertTrue(NotificationTrigger.matches(pkgRule, "com.tencent.mm", "", ""))
        assertFalse(NotificationTrigger.matches(pkgRule, "com.other", "", ""))

        val kwRule = NotificationTrigger.parse("on * say 收款 -> 1 x").rules[0]
        assertTrue("关键词出现在标题", NotificationTrigger.matches(kwRule, "com.a", "收款到账", ""))
        assertTrue("关键词出现在正文", NotificationTrigger.matches(kwRule, "com.a", "", "您收到一笔收款"))
        assertFalse(NotificationTrigger.matches(kwRule, "com.a", "广告", "买买买"))

        val asciiRule = NotificationTrigger.parse("on * say Payment -> 1 x").rules[0]
        assertTrue("大小写不敏感", NotificationTrigger.matches(asciiRule, "com.a", "PAYMENT Received", ""))
    }

    @Test
    fun cooldownBlocksStorm() {
        val cooldown = NotificationTrigger.Cooldown()
        val rule = NotificationTrigger.parse("on com.a say 到账 every 60 -> 1 x").rules[0]
        val t0 = 1_000_000L
        assertTrue("首次触发", cooldown.allow(rule, "k1", now = t0))
        assertFalse("冷却期内不触发", cooldown.allow(rule, "k2", now = t0 + 1_000))
        assertTrue("冷却过后可以再触发", cooldown.allow(rule, "k3", now = t0 + 61_000))
    }

    @Test
    fun dedupeCatchesNotificationUpdatesByKey() {
        // 更新型通知：同一条通知被反复更新（key 相同），即使冷却已过也不该重新触发任务
        val cooldown = NotificationTrigger.Cooldown()
        val rule = NotificationTrigger.parse("on com.a say 到账 every 10 -> 1 x").rules[0]
        val t0 = 2_000_000L
        assertTrue(cooldown.allow(rule, "0|com.a|1|null|1001", now = t0))
        // 冷却已过、但 key 相同（同一条通知的更新）→ 去重窗口内拒绝
        assertFalse(cooldown.allow(rule, "0|com.a|1|null|1001", now = t0 + 11_000))
        // 换一条新通知（key 不同）→ 允许
        assertTrue(cooldown.allow(rule, "0|com.a|1|null|1002", now = t0 + 12_000))
    }
}
