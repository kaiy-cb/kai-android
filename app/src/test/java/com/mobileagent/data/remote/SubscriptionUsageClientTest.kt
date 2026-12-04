package com.mobileagent.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.JsonPrimitive

/**
 * 订阅额度查询的解析逻辑（2026-11-04 P1，OpenCode Go 官方用量接口）。
 *
 * 官方响应结构（2026-08 上线，可能随版本变化）：
 * {"usage":{"rolling":{"status":"ok","percent":15,"resetsAt":...}, "weekly":{...}, "monthly":{...}}}
 * percent = **已用**百分比；解析必须容错（缺字段/坏 JSON 只返回空，不能让设置页崩溃）。
 */
class SubscriptionUsageClientTest {

    @Test
    fun parsesRollingWeeklyMonthlyWindows() {
        val body = """
            {"usage":{
              "rolling":{"status":"ok","percent":15,"resetsAt":"2026-11-04T12:30:00Z"},
              "weekly":{"status":"ok","percent":50,"resetsAt":1762345678},
              "monthly":{"status":"ok","percent":100}
            }}
        """.trimIndent()
        val windows = SubscriptionUsageClient.parseOpenCodeUsage(body)
        assertEquals(3, windows.size)
        // 顺序固定：5 小时 → 周 → 月（UI 按这个顺序显示）
        assertEquals(listOf("rolling", "weekly", "monthly"), windows.map { it.key })
        assertEquals("5 小时（滚动）", windows[0].label)
        assertEquals(15, windows[0].percentUsed)
        assertEquals(85, windows[0].remainingPercent)
        assertEquals("2026-11-04T12:30:00Z", windows[0].resetsAt)
        // 数字时间戳要格式化成可读时间，不能把 epoch 直接甩给用户
        assertTrue(windows[1].resetsAt.isNotBlank())
        assertFalse(windows[1].resetsAt.all { it.isDigit() })
        assertEquals("本周", windows[1].label)
        // 缺 resetsAt 不影响其它字段
        assertEquals(100, windows[2].percentUsed)
        assertEquals(0, windows[2].remainingPercent)
        assertEquals("", windows[2].resetsAt)
    }

    @Test
    fun missingOrMalformedPayloadsReturnEmptyInsteadOfCrashing() {
        assertEquals(0, SubscriptionUsageClient.parseOpenCodeUsage("").size)
        assertEquals(0, SubscriptionUsageClient.parseOpenCodeUsage("{}").size)
        assertEquals(0, SubscriptionUsageClient.parseOpenCodeUsage("not json").size)
        assertEquals(0, SubscriptionUsageClient.parseOpenCodeUsage("""{"usage":[]}""").size)
        // percent 缺失/非数字的窗口跳过，其它窗口保留
        val partial = SubscriptionUsageClient.parseOpenCodeUsage(
            """{"usage":{"rolling":{"status":"ok"},"weekly":{"status":"ok","percent":12}}}""",
        )
        assertEquals(1, partial.size)
        assertEquals("weekly", partial[0].key)
    }

    @Test
    fun percentIsClampedToValidRange() {
        val over = SubscriptionUsageClient.parseOpenCodeUsage(
            """{"usage":{"rolling":{"status":"ok","percent":140}}}""",
        )
        assertEquals(100, over[0].percentUsed)
        assertEquals(0, over[0].remainingPercent)
        val negative = SubscriptionUsageClient.parseOpenCodeUsage(
            """{"usage":{"monthly":{"status":"ok","percent":-5}}}""",
        )
        assertEquals(0, negative[0].percentUsed)
    }

    @Test
    fun onlyOpenCodeGoSupportsUsageQueryForNow() {
        assertTrue(SubscriptionUsageClient.supports("opencode_go"))
        // 其它订阅套餐没有文档化的用量接口：不能显示"查询额度"再报错
        assertFalse(SubscriptionUsageClient.supports("glm_coding"))
        assertFalse(SubscriptionUsageClient.supports("kimi_code"))
        assertFalse(SubscriptionUsageClient.supports("deepseek"))
    }

    @Test
    fun resetTimeFormattingHandlesIsoEpochAndGarbage() {
        assertEquals("2026-11-04T12:30:00Z", SubscriptionUsageClient.formatResetsAt(JsonPrimitive("2026-11-04T12:30:00Z")))
        // 秒级时间戳 → 格式化成本地时间串
        val seconds = SubscriptionUsageClient.formatResetsAt(JsonPrimitive(1_760_000_000L))
        assertTrue(seconds.isNotBlank())
        assertFalse(seconds == "1760000000")
        // 毫秒级时间戳同样处理
        val millis = SubscriptionUsageClient.formatResetsAt(JsonPrimitive(1_760_000_000_000L))
        assertFalse(millis == "1760000000000")
        assertEquals("", SubscriptionUsageClient.formatResetsAt(null))
    }
}
