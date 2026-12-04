package com.mobileagent.agent.token

import com.mobileagent.util.TokenEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Token 计量模块纯逻辑测试。
 *
 * 这个模块只做**展示用估算**，所以测试要锁的不是"数值多准"，而是三条契约：
 * 1) 未知就诚实未知（拿不到真实 usage 时不许编一个数出来）；
 * 2) 极端输入不出现负数/回绕（压力、百分比、消息总量都可能是大数）；
 * 3) 估算口径与工程内既有的 [TokenEstimator] 一致（否则用量页和压缩判断会打架）。
 *
 * 注意：这些测试只覆盖纯函数语义，不代表真实 tokenizer 的精确值——真实数字只有提供方
 * 的 usage 能给，测试里不对"某段文本应该恰好多少 token"做过度断言。
 */
class TokenMeterTest {

    // ---------- 上下文压力投影 ----------

    @Test
    fun `usage 未知时压力三项全为 null`() {
        val withWindow = TokenMeter.contextPressure(
            lastUsage = null,
            deltaSinceUsage = 123,
            contextWindow = 128_000,
        )
        // 没有真实 usage 就没有锚点：宁可不显示，也不拿启发式冒充真实用量。
        assertNull(withWindow.pressureTokens)
        assertNull(withWindow.projectedTokens)
        // 窗口是独立事实，仍然可以单独给出。
        assertEquals(128_000, withWindow.contextWindow)

        val fullyUnknown = TokenMeter.contextPressure(null, 123, null)
        assertNull(fullyUnknown.pressureTokens)
        assertNull(fullyUnknown.projectedTokens)
        assertNull(fullyUnknown.contextWindow)
    }

    @Test
    fun `pressure 取真实 prompt 大小且负数按 0`() {
        val normal = TokenMeter.contextPressure(
            lastUsage = UsageSample(promptTokens = 8_000),
            deltaSinceUsage = 0,
            contextWindow = 128_000,
        )
        assertEquals(8_000, normal.pressureTokens)
        assertEquals(8_000, normal.projectedTokens)

        // 脏数据（提供方/落库异常）不能让界面显示负数用量。
        val negative = TokenMeter.contextPressure(UsageSample(promptTokens = -5), 0, 128_000)
        assertEquals(0, negative.pressureTokens)
        assertEquals(0, negative.projectedTokens)

        // cachedTokens 是 prompt 的子集，不能再叠加成更大的压力（否则缓存命中越多越"满"）。
        val withCache = TokenMeter.contextPressure(
            lastUsage = UsageSample(promptTokens = 8_000, completionTokens = 500, cachedTokens = 6_000),
            deltaSinceUsage = 0,
            contextWindow = 128_000,
        )
        assertEquals(8_000, withCache.pressureTokens)
    }

    @Test
    fun `projected 是 pressure 加 delta 且不低于 0`() {
        val grown = TokenMeter.contextPressure(UsageSample(promptTokens = 1_000), 250, 128_000)
        assertEquals(1_000, grown.pressureTokens)
        assertEquals(1_250, grown.projectedTokens)

        val shrunk = TokenMeter.contextPressure(UsageSample(promptTokens = 1_000), -400, 128_000)
        assertEquals(600, shrunk.projectedTokens)

        // 净减少超过原有体积（例如压缩/裁剪）：投影收敛到 0，不出现负数。
        val floored = TokenMeter.contextPressure(UsageSample(promptTokens = 1_000), -5_000, 128_000)
        assertEquals("pressure 是历史真值，不随 delta 变化", 1_000, floored.pressureTokens)
        assertEquals(0, floored.projectedTokens)
    }

    @Test
    fun `contextWindow 为 null 或非正数时视为未知`() {
        val samples = listOf<Int?>(null, 0, -1, Int.MIN_VALUE)
        samples.forEach { window ->
            val p = TokenMeter.contextPressure(UsageSample(promptTokens = 100), 0, window)
            assertNull("窗口 $window 不是有效大小，必须视为未知", p.contextWindow)
            // 窗口未知不影响压力本身（压力来自 usage，与窗口无关）。
            assertEquals(100, p.pressureTokens)
        }
        assertEquals(
            200_000,
            TokenMeter.contextPressure(UsageSample(promptTokens = 1), 0, 200_000).contextWindow,
        )
    }

    @Test
    fun `只有窗口已知时窗口仍可单独返回`() {
        val p = TokenMeter.contextPressure(lastUsage = null, deltaSinceUsage = 500, contextWindow = 64_000)
        assertEquals(64_000, p.contextWindow)
        assertNull(p.pressureTokens)
        assertNull(p.projectedTokens)
        // 没有压力值就算不出占用百分比（0 会被误读成"上下文是空的"）。
        assertNull(TokenMeter.usagePercent(p.projectedTokens, p.contextWindow))
    }

    @Test
    fun `压力只是参考值不会被窗口截断`() {
        // 压缩前 / 换模型前，提供方报的 prompt 可能已经超过当前窗口；
        // pressure 必须如实上报真值，截断只发生在百分比这一展示层。
        val p = TokenMeter.contextPressure(
            lastUsage = UsageSample(promptTokens = 12_000),
            deltaSinceUsage = 0,
            contextWindow = 8_000,
        )
        assertEquals(12_000, p.pressureTokens)
        assertEquals(12_000, p.projectedTokens)
        assertEquals(100, TokenMeter.usagePercent(p.projectedTokens, p.contextWindow))
    }

    // ---------- 百分比 ----------

    @Test
    fun `usagePercent 向下取整且 50 百分比边界正确`() {
        assertEquals(50, TokenMeter.usagePercent(500, 1_000))
        assertEquals(0, TokenMeter.usagePercent(0, 1_000))
        assertEquals(100, TokenMeter.usagePercent(1_000, 1_000))
        // 向下取整：不把 49.9% 显示成 50%，避免用户误以为已经踩线。
        assertEquals(49, TokenMeter.usagePercent(499, 1_000))
        assertEquals(14, TokenMeter.usagePercent(149, 1_000))
        assertEquals(15, TokenMeter.usagePercent(150, 1_000))
        assertEquals(33, TokenMeter.usagePercent(333, 1_000))
    }

    @Test
    fun `usagePercent 超出范围截断到 0 到 100`() {
        // 超过窗口只显示"满了"；120% 之类的数字对用户没有更多信息量。
        assertEquals(100, TokenMeter.usagePercent(5_000, 1_000))
        assertEquals(100, TokenMeter.usagePercent(Int.MAX_VALUE, 1))
        // 负数（脏数据）夹到 0，不显示负占用。
        assertEquals(0, TokenMeter.usagePercent(-50, 1_000))
    }

    @Test
    fun `usagePercent 缺少任一输入都返回 null`() {
        assertNull(TokenMeter.usagePercent(null, 1_000))
        assertNull(TokenMeter.usagePercent(500, null))
        listOf(0, -1).forEach { window ->
            assertNull("窗口 $window 未知，不能算百分比", TokenMeter.usagePercent(500, window))
        }
    }

    // ---------- 文本估算 ----------

    @Test
    fun `estimateTextTokens 空串为 0 且 ASCII 与中文都为正`() {
        assertEquals(0, TokenMeter.estimateTextTokens(""))
        assertTrue("纯 ASCII 必须 > 0", TokenMeter.estimateTextTokens("hello world") > 0)
        assertTrue("中文必须 > 0", TokenMeter.estimateTextTokens("你好，世界") > 0)
        // CJK 约 1 token/字（与 TokenEstimator 同口径）
        assertEquals(4, TokenMeter.estimateTextTokens("你好世界"))
    }

    @Test
    fun `estimateTextTokens 复用工程内 TokenEstimator 口径`() {
        // 为什么锁这个：用量页、压缩阈值、历史窗口必须用同一套规则，
        // 两套估算迟早漂移，用户会看到两个互相矛盾的数字。
        listOf("", "hi", "你好，世界", "a".repeat(1_000), "汉".repeat(1_000)).forEach { text ->
            assertEquals(
                "文本「${text.take(12)}」的估算口径应与 TokenEstimator 一致",
                TokenEstimator.estimate(text),
                TokenMeter.estimateTextTokens(text),
            )
        }
        assertTrue(
            "中文比同样字符数的 ASCII 更占 token",
            TokenMeter.estimateTextTokens("汉".repeat(1_000)) >
                TokenMeter.estimateTextTokens("a".repeat(1_000)),
        )
    }

    @Test
    fun `estimateTextTokens 随文本变长单调不减`() {
        val ascii = "a".repeat(500)
        val chinese = "汉".repeat(500)
        assertTrue(TokenMeter.estimateTextTokens(ascii) <= TokenMeter.estimateTextTokens(ascii + "b"))
        assertTrue(TokenMeter.estimateTextTokens(chinese) <= TokenMeter.estimateTextTokens(chinese + "汉"))
        assertTrue(TokenMeter.estimateTextTokens(ascii + ascii) >= TokenMeter.estimateTextTokens(ascii))
    }

    // ---------- 消息估算 ----------

    @Test
    fun `estimateMessages 空列表为 0`() {
        assertEquals(0, TokenMeter.estimateMessages(emptyList()))
    }

    @Test
    fun `estimateMessages 单条文本为正且含固定开销`() {
        val text = "hello, 世界"
        assertEquals(
            "每条消息有固定的 role/分隔开销（与 TokenEstimator 的 4 token/条一致）",
            TokenMeter.estimateTextTokens(text) + 4,
            TokenMeter.estimateMessages(listOf(MessageEstimate("user", text))),
        )
        assertTrue(TokenMeter.estimateMessages(listOf(MessageEstimate("user", "hi"))) > 0)
    }

    @Test
    fun `estimateMessages 图片按每张一千 token 叠加`() {
        val noImage = TokenMeter.estimateMessages(listOf(MessageEstimate("user", "看这张图")))
        val one = TokenMeter.estimateMessages(listOf(MessageEstimate("user", "看这张图", imageCount = 1)))
        val three = TokenMeter.estimateMessages(listOf(MessageEstimate("user", "看这张图", imageCount = 3)))
        assertEquals(1_000, one - noImage)
        assertEquals(3_000, three - noImage)
        // 至少 +500/张：图片不能被估成 0，否则多图对话会严重低估、直到撞 400 才发现。
        assertTrue(one - noImage >= 500)
    }

    @Test
    fun `estimateMessages 负数图片数不抵扣文本`() {
        val base = TokenMeter.estimateMessages(listOf(MessageEstimate("user", "hi")))
        val dirty = TokenMeter.estimateMessages(listOf(MessageEstimate("user", "hi", imageCount = -999)))
        // 脏数据按 0 张处理：扣减会得出比单条文本还小的荒谬结果。
        assertEquals(base, dirty)
        assertTrue(dirty > 0)
    }

    @Test
    fun `estimateMessages 工具结果按文本长度计且角色不参与加权`() {
        val toolOutput = "exit code: 0\n" + "ok\n".repeat(200)
        val tool = TokenMeter.estimateMessages(listOf(MessageEstimate("tool", toolOutput)))
        val assistant = TokenMeter.estimateMessages(listOf(MessageEstimate("assistant", toolOutput)))
        // 同样文本不同角色同价：按角色加权是假精度，真实 tokenizer 只按内容算。
        assertEquals("角色不应影响估算", tool, assistant)
        assertTrue(
            "工具结果越长估得越大",
            tool > TokenMeter.estimateMessages(listOf(MessageEstimate("tool", "exit code: 0"))),
        )
    }

    @Test
    fun `estimateMessages 多条合计等于逐条相加`() {
        val first = MessageEstimate("user", "hello")
        val second = MessageEstimate("tool", "世界", imageCount = 2)
        assertEquals(
            TokenMeter.estimateMessages(listOf(first)) + TokenMeter.estimateMessages(listOf(second)),
            TokenMeter.estimateMessages(listOf(first, second)),
        )
    }

    // ---------- 溢出 / 极端输入 ----------

    @Test
    fun `大数相加不会溢出成负数`() {
        val p = TokenMeter.contextPressure(
            lastUsage = UsageSample(promptTokens = Int.MAX_VALUE),
            deltaSinceUsage = Int.MAX_VALUE,
            contextWindow = Int.MAX_VALUE,
        )
        assertEquals(Int.MAX_VALUE, p.pressureTokens)
        assertEquals("投影超出上限时饱和到上限，不能回绕成负数", Int.MAX_VALUE, p.projectedTokens)
        assertTrue((p.projectedTokens ?: -1) > 0)

        val hugeMessages = TokenMeter.estimateMessages(
            listOf(MessageEstimate("user", "x", imageCount = Int.MAX_VALUE)),
        )
        assertEquals(Int.MAX_VALUE, hugeMessages)
        assertTrue(hugeMessages > 0)
    }

    @Test
    fun `上下文净减少时投影不会变负`() {
        // Int.MIN_VALUE 级别的负 delta（换大模型/激进压缩后）也不能算出负投影。
        val extreme = TokenMeter.contextPressure(
            lastUsage = UsageSample(promptTokens = 120),
            deltaSinceUsage = Int.MIN_VALUE,
            contextWindow = 8_000,
        )
        assertEquals(120, extreme.pressureTokens)
        assertEquals(0, extreme.projectedTokens)

        // 正常的"压缩后变小"走同一条路径。
        val compacted = TokenMeter.contextPressure(UsageSample(promptTokens = 8_000), -6_000, 8_000)
        assertEquals(8_000, compacted.pressureTokens)
        assertEquals(2_000, compacted.projectedTokens)
    }
}
