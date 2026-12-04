package com.mobileagent.ui.chat

import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「这条回答花了多少」的汇总口径：
 * - 多步任务要把每一步的输入/输出**相加**（每步都真的按整段上下文计费，相加才是实花）；
 * - 耗时 = 生成耗时 + 工具执行耗时（人工审批等待不算）；
 * - 未知模型不瞎算钱；没有数据的老消息不显示；只挂在每轮最后一条有正文的回复下。
 */
class TurnStatsTest {

    private fun msg(
        id: Long,
        role: String,
        content: String = "",
        prompt: Int? = null,
        completion: Int? = null,
        cached: Int? = null,
        model: String? = null,
        elapsed: Long? = null,
    ) = MessageEntity(
        id = id,
        conversationId = 1,
        role = role,
        content = content,
        promptTokens = prompt,
        completionTokens = completion,
        cachedTokens = cached,
        modelId = model,
        elapsedMs = elapsed,
        createdAt = id,
    )

    @Test
    fun singleStepTurnShowsTokensAndTime() {
        val messages = listOf(
            msg(1, MessageRole.USER, "在吗"),
            msg(
                2, MessageRole.ASSISTANT, "在的",
                prompt = 17_700, completion = 512, cached = 17_500,
                model = "deepseek-chat", elapsed = 8_400,
            ),
        )
        val index = TurnStats.index(messages)
        val line = index[2L]!!
        assertTrue(line.contains("输入 17.7k"))
        assertTrue(line.contains("输出 512"))
        // 2026-11-16：缓存并进输入段（「输入 X（缓存 p%）」），把"大头是便宜缓存"讲出来
        assertTrue(line.contains("（缓存 98%）"))
        // 单步不显示调用次数（那是多步任务才需要的解释）
        assertFalse("单步不该显示调用次数：$line", line.contains("次调用"))
        // 2026-10-30 用户要求：对话里不再显示金额（只显示时间/token）。
        assertFalse("对话统计行不应出现金额：$line", line.contains("$"))
        assertFalse("对话统计行不应出现人民币金额：$line", line.contains("¥"))
        assertTrue(line.contains("耗时 8.4s"))
        assertTrue(index[1L] == null)
    }

    @Test
    fun multiStepTurnSumsAllStepsAndToolTime() {
        val messages = listOf(
            msg(1, MessageRole.USER, "查一下"),
            msg(2, MessageRole.ASSISTANT, "我来查", prompt = 10_000, completion = 100, model = "deepseek-chat", elapsed = 2_000),
            msg(3, MessageRole.TOOL, "结果…", elapsed = 3_000),
            msg(4, MessageRole.ASSISTANT, "查到了", prompt = 12_000, completion = 300, model = "deepseek-chat", elapsed = 1_500),
        )
        val index = TurnStats.index(messages)
        // 只挂在最后一条有正文的回复上；中间步骤不挂
        assertNull(index[2L])
        val line = index[4L]!!
        // 输入相加（10k + 12k = 22k）：每一步都按整段上下文计费，相加才是这轮实花
        assertTrue("输入应相加：" + line, line.contains("输入 22.0k"))
        assertTrue(line.contains("输出 400"))
        // 多步任务亮出调用次数：大输入的来源是「每步重发整段上下文」，用户要能看懂
        assertTrue("多步应显示调用次数：" + line, line.contains("2 次调用"))
        // 耗时 = 2000（第一步生成）+ 1500（第二步生成）+ 3000（工具），人工审批等待不算
        assertTrue("耗时应含工具执行：" + line, line.contains("耗时 6.5s"))
    }

    @Test
    fun secondTurnIsTrackedSeparately() {
        val messages = listOf(
            msg(1, MessageRole.USER, "一"),
            msg(2, MessageRole.ASSISTANT, "答一", prompt = 1_000, completion = 50, model = "deepseek-chat"),
            msg(3, MessageRole.USER, "二"),
            msg(4, MessageRole.ASSISTANT, "答二", prompt = 2_000, completion = 60, model = "deepseek-chat"),
        )
        val index = TurnStats.index(messages)
        assertTrue(index[2L]!!.contains("输入 1.0k"))
        assertTrue(index[4L]!!.contains("输入 2.0k"))
    }

    @Test
    fun oldMessagesWithoutUsageProduceNoLine() {
        val messages = listOf(
            msg(1, MessageRole.USER, "老对话"),
            msg(2, MessageRole.ASSISTANT, "老回答"),
        )
        assertTrue(TurnStats.index(messages).isEmpty())
    }

    @Test
    fun unknownModelShowsTokensButNoFabricatedCost() {
        val messages = listOf(
            msg(1, MessageRole.USER, "hi"),
            msg(2, MessageRole.ASSISTANT, "yo", prompt = 5_000, completion = 100, model = "some-unknown-model-xyz"),
        )
        val line = TurnStats.index(messages)[2L]!!
        assertTrue(line.contains("输入 5.0k"))
        assertFalse("价格表里没有的模型不许瞎算钱：" + line, line.contains("$"))
    }

    @Test
    fun timeOnlyTurnStillRendersWhenUsageMissing() {
        // 有耗时没用量（端点没返回 usage）：只显示耗时，不硬凑 token
        val messages = listOf(
            msg(1, MessageRole.USER, "hi"),
            msg(2, MessageRole.ASSISTANT, "yo", elapsed = 3_200),
        )
        val line = TurnStats.index(messages)[2L]!!
        assertEquals("耗时 3.2s", line)
    }

    @Test
    fun turnWithoutTextAssistantHasNoAnchor() {
        // 一轮里最后只有工具消息、没有带正文的回复 → 没有可以挂的位置，不产出
        val messages = listOf(
            msg(1, MessageRole.USER, "跑个命令"),
            msg(2, MessageRole.TOOL, "输出", elapsed = 1_000),
        )
        assertTrue(TurnStats.index(messages).isEmpty())
    }

    @Test
    fun costMathUsesCachedRate() {
        // deepseek-chat: 输入 $0.27/M、缓存 $0.07/M、输出 $1.10/M
        val messages = listOf(
            msg(1, MessageRole.USER, "hi"),
            msg(
                2, MessageRole.ASSISTANT, "yo",
                prompt = 1_000_000, completion = 1_000_000, cached = 500_000,
                model = "deepseek-chat",
            ),
        )
        val summaryCost = ModelPricingProxy.costOf(messages)
        // 50万全新输入 0.135 + 50万缓存 0.035 + 100万输出 1.10 = $1.27
        assertEquals(1.27, summaryCost!!, 1e-9)
    }

    @Test
    fun hugeCachedCountsDoNotOverflowPercent() {
        // 真机：一轮 201 步累加后 input=34,352,138、cached=34,215,168；
        // 旧代码 cached*100 溢出 Int → 显示「缓存 -25%」，实际是 99%。
        val messages = listOf(
            msg(1, MessageRole.USER, "长任务"),
            msg(
                2, MessageRole.ASSISTANT, "完成",
                prompt = 34_352_138, completion = 156_991, cached = 34_215_168,
                model = "deepseek-chat",
            ),
        )
        val line = TurnStats.index(messages)[2L]!!
        assertTrue("缓存率不能为负：" + line, line.contains("缓存 99%"))
        assertFalse("缓存率不能出现负号：" + line, line.contains("-"))
    }

    @Test
    fun tokenFormattingMatchesHabit() {
        assertEquals("512", TurnStats.fmtTokens(512))
        assertEquals("17.7k", TurnStats.fmtTokens(17_700))
        assertEquals("1.05M", TurnStats.fmtTokens(1_050_000))
    }

    /** 测试辅助：从消息里取出这一轮的成本（复用与 TurnStats 一致的口径）。 */
    private object ModelPricingProxy {
        fun costOf(messages: List<MessageEntity>): Double? {
            val a = messages.last { it.role == MessageRole.ASSISTANT }
            return com.mobileagent.llm.ModelPricing.costOf(
                a.modelId!!, a.promptTokens!!, a.completionTokens!!, a.cachedTokens ?: 0,
            )
        }
    }
}
