package com.mobileagent.agent

import com.mobileagent.llm.ReasoningEffort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 四档模式（2026-11-07 用户拍板）：**日常 / 开发 / 逆向 / 自动**。
 *
 * 本文件锁的是"行为差异真的在代码里"，不是文案：
 * - 旧档位持久化 id 的懒迁移（老用户升级不丢档）；
 * - 自动档按任务内容选域（逆向优先、开发次之、日常兜底）；
 * - 每档的证据闸门/子代理边界/工具组不同；
 * - 子代理是免费能力，但只在开发/逆向档开放。
 */
class AgentLevelsTest {

    // ---------------------------------------------------------------- 枚举与迁移

    @Test
    fun `four modes are exposed in order`() {
        assertEquals(
            listOf(AgentLevel.DAILY, AgentLevel.DEVELOP, AgentLevel.REVERSE, AgentLevel.AUTO),
            AgentLevel.selectable,
        )
        assertEquals(listOf("日常", "开发", "逆向", "自动"), AgentLevel.selectable.map { it.label })
        assertEquals(
            listOf("daily", "develop", "reverse", "auto"),
            AgentLevel.selectable.map { it.id },
        )
    }

    @Test
    fun `legacy ids migrate lazily`() {
        assertEquals(AgentLevel.DAILY, AgentLevel.fromId("fast"))
        assertEquals(AgentLevel.AUTO, AgentLevel.fromId("standard"))
        assertEquals(AgentLevel.AUTO, AgentLevel.fromId("expert"))
        assertEquals(AgentLevel.AUTO, AgentLevel.fromId("auto"))
        assertEquals(AgentLevel.DEVELOP, AgentLevel.fromId("develop"))
        assertEquals(AgentLevel.REVERSE, AgentLevel.fromId("reverse"))
        assertEquals(AgentLevel.AUTO, AgentLevel.fromId(null))
        assertEquals(AgentLevel.AUTO, AgentLevel.fromId("banana"))
        assertTrue(AgentLevel.isLegacyId("fast"))
        assertTrue(AgentLevel.isLegacyId("expert"))
        assertFalse(AgentLevel.isLegacyId("develop"))
        assertFalse(AgentLevel.isLegacyId(null))
    }

    @Test
    fun `conversation level is always auto after de-tiering`() {
        // 2026-11-15 无档位化：旧话题档位/全局默认一律忽略，执行深度按任务自动解析。
        assertEquals(AgentLevel.AUTO, AgentLevels.resolveForConversation("reverse", AgentLevel.DAILY))
        assertEquals(AgentLevel.AUTO, AgentLevels.resolveForConversation("fast", AgentLevel.AUTO))
        assertEquals(AgentLevel.AUTO, AgentLevels.resolveForConversation(null, AgentLevel.AUTO))
        assertEquals(AgentLevel.AUTO, AgentLevels.resolveForConversation("", AgentLevel.DEVELOP))
    }

    // ---------------------------------------------------------------- 自动选域

    @Test
    fun `auto picks reverse for reverse signals`() {
        assertEquals(AgentLevel.REVERSE, AgentLevels.autoPickMode("帮我逆向这个 APK，脱壳看 dex"))
        assertEquals(AgentLevel.REVERSE, AgentLevels.autoPickMode("分析这个外挂的协议并做反作弊检测"))
        assertEquals(AgentLevel.REVERSE, AgentLevels.autoPickMode("对登录接口做一次渗透测试"))
        assertEquals(AgentLevel.REVERSE, AgentLevels.autoPickMode("用 frida hook 这个 so 的检测函数"))
    }

    @Test
    fun `auto picks develop for build words and subagent intent`() {
        assertEquals(AgentLevel.DEVELOP, AgentLevels.autoPickMode("做一个登录页面"))
        assertEquals(AgentLevel.DEVELOP, AgentLevels.autoPickMode("开发一个记账 App"))
        assertEquals(AgentLevel.DEVELOP, AgentLevels.autoPickMode("用子代理并行调研三个方案"))
        assertEquals(AgentLevel.DEVELOP, AgentLevels.autoPickMode("深入分析并给完整报告"))
        assertEquals(AgentLevel.DEVELOP, AgentLevels.autoPickMode("帮我改一下这个项目的数据库结构"))
    }

    @Test
    fun `auto picks daily for quick and small scope tasks`() {
        assertEquals(AgentLevel.DAILY, AgentLevels.autoPickMode("你好"))
        assertEquals(AgentLevel.DAILY, AgentLevels.autoPickMode("看一下这个截图"))
        assertEquals(AgentLevel.DAILY, AgentLevels.autoPickMode("快速分诊一下这个包"))
        assertEquals(AgentLevel.DAILY, AgentLevels.autoPickMode("做一个单文件小游戏"))
    }

    @Test
    fun `quick intent wins over build keywords only when no deep intent`() {
        assertTrue(AgentLevels.isQuickIntentTask("快速看一下这个 app 是怎么启动的"))
        assertFalse("明确要深入时不能按快速处理", AgentLevels.isQuickIntentTask("快速但深入分析整个项目"))
        assertEquals(AgentLevel.REVERSE, AgentLevels.autoPickMode("快速静态分诊这个 apk"))
        assertEquals(AgentLevel.DAILY, AgentLevels.autoPickMode("快速看一下这个网页"))
    }

    @Test
    fun `default fallback is develop`() {
        // 没有领域词、也不短 → 按"要产出东西"处理
        assertEquals(AgentLevel.DEVELOP, AgentLevels.autoPickMode("帮我整理一下思路然后处理它"))
    }

    // ---------------------------------------------------------------- 每档参数

    @Test
    fun `daily is lightweight and forbids subagents`() {
        val spec = AgentLevels.resolve(AgentLevel.DAILY, "查一下天气")
        assertEquals(AgentLevel.DAILY, spec.effective)
        assertFalse(spec.evidenceGate)
        assertFalse(spec.allowSubagent)
        assertTrue(spec.modeGroups.isEmpty())
        assertEquals(900, spec.toolSliceChars)
        assertEquals(7_000, spec.stepToolBudgetChars)
        assertTrue(spec.factLine.contains("直接执行"))
        assertTrue(spec.factLine.contains("不派子代理"))
        assertFalse("无档位化：事实行不再出现档位前缀", spec.factLine.contains("日常："))
        // 云端 level_rules 仍是旧 4 键：两阶段映射（日常→fast / 开发→standard / 逆向→expert / 自动→auto）。
        // 2026-11-08：此行历史上被误压成注释（断言失效），本次恢复为真实断言，防止映射被悄悄改坏。
        assertEquals("fast", SystemPrompt.levelRuleKey(AgentLevel.DAILY))
        assertEquals("standard", SystemPrompt.levelRuleKey(AgentLevel.DEVELOP))
        assertEquals("expert", SystemPrompt.levelRuleKey(AgentLevel.REVERSE))
        assertEquals("auto", SystemPrompt.levelRuleKey(AgentLevel.AUTO))
        assertNull(SystemPrompt.levelRuleKey(null))
    }

    @Test
    fun `develop requires evidence and allows subagents`() {
        val spec = AgentLevels.resolve(AgentLevel.DEVELOP, "做一个登录页面")
        assertEquals(AgentLevel.DEVELOP, spec.effective)
        assertTrue(spec.evidenceGate)
        assertEquals(1, spec.evidenceBlockLimit)
        assertTrue(spec.allowSubagent)
        assertTrue(spec.modeGroups.containsAll(listOf("code", "build", "browser", "verify")))
        // 2026-11-10 用户拍板：开发档也允许逆向工具组（是否真开仍由 ToolGroupPolicy 的
        // REVERSE_SIGNALS 决定）。2026-11-12 起自动档可直接解析成逆向档。
        assertTrue(spec.modeGroups.contains("reverse"))
        assertTrue(spec.factLine.contains("开发"))
    }

    @Test
    fun `reverse requires evidence and opens reverse tool group`() {
        val spec = AgentLevels.resolve(AgentLevel.REVERSE, "逆向这个 apk")
        assertEquals(AgentLevel.REVERSE, spec.effective)
        assertTrue(spec.evidenceGate)
        assertTrue(spec.allowSubagent)
        assertTrue(spec.modeGroups.contains("reverse"))
        assertTrue(spec.factLine.contains("逆向"))
        assertTrue(spec.factLine.contains("证据"))
    }

    @Test
    fun `auto resolves to a concrete mode and shows it`() {
        val daily = AgentLevels.resolve(AgentLevel.AUTO, "你好")
        assertEquals(AgentLevel.DAILY, daily.effective)
        assertTrue(daily.autoPicked)
        // 2026-11-19 无档位化收口：notice 播报已删（档位概念不再泄漏给用户/模型），
        // 事实行 factLine 也不带"自动 →"前缀，只描述流程本身。
        assertTrue(daily.factLine.contains("直接执行"))
        assertFalse(daily.factLine.contains("自动 →"))
        assertFalse(daily.factLine.contains("日常："))

        // 2026-11-12 用户拍板（"完全放开，不弹确认"）：自动档命中逆向信号直接按逆向执行。
        // 旧行为（降级成开发）已移除——用户反馈那样得手动停再切档。
        val reverse = AgentLevels.resolve(AgentLevel.AUTO, "逆向这个 so")
        assertEquals(AgentLevel.REVERSE, reverse.effective)
        assertTrue(reverse.factLine.contains("取证"))
    }

    @Test
    fun `subagent exposure is a mode boundary not a payment`() {
        assertFalse(AgentLevels.subagentToolsExposed(AgentLevel.DAILY))
        assertTrue(AgentLevels.subagentToolsExposed(AgentLevel.DEVELOP))
        assertTrue(AgentLevels.subagentToolsExposed(AgentLevel.REVERSE))
        assertFalse("AUTO 必须先解析成具体档位", AgentLevels.subagentToolsExposed(AgentLevel.AUTO))
    }

    @Test
    fun `explicit subagent request wins over quick intent`() {
        // 2026-11-19（用户截图投诉"子代理为什么用不了"）：用户显式点名子代理时，
        // 信号必须先于快速意图判定——否则"用子代理查一下"被判进日常档、子代理拿不到。
        val taskText = "用子代理帮我查一下这个包的组件"
        val spec = AgentLevels.resolve(AgentLevel.AUTO, taskText)
        assertEquals(AgentLevel.DEVELOP, spec.effective)
        assertTrue("显式点名子代理必须暴露子代理工具", AgentLevels.subagentToolsExposed(spec.effective))
    }

    @Test
    fun `daily fact line forbids subagent but develop keeps it`() {
        val daily = AgentLevels.spec(AgentLevel.DAILY, AgentLevel.DAILY)
        assertTrue(daily.factLine.contains("不派子代理"))
        val develop = AgentLevels.spec(AgentLevel.DEVELOP, AgentLevel.DEVELOP)
        assertTrue(develop.factLine.contains("可派子代理"))
        val developNoSub = AgentLevels.spec(AgentLevel.DEVELOP, AgentLevel.DEVELOP, subagentExposed = false)
        assertTrue(developNoSub.factLine.contains("本轮不派子代理"))
    }

    @Test
    fun `small scope adds bounded delivery discipline`() {
        val daily = AgentLevels.resolve(AgentLevel.DAILY, "做一个单文件小游戏")
        assertTrue("有界交付物要直接写、禁止装工具链", daily.factLine.contains("有界交付物纪律"))
        val reverse = AgentLevels.resolve(AgentLevel.REVERSE, "逆向这个单文件脚本")
        assertFalse("逆向档不吃'有界交付物'那套直接交付纪律", reverse.factLine.contains("有界交付物纪律"))
    }

    // ---------------------------------------------------------------- 运行态标签

    @Test
    fun `runtime label shows auto resolved mode`() {
        assertEquals(
            "自动→开发",
            AgentLevelRuntime(AgentLevel.AUTO, AgentLevel.DEVELOP).label,
        )
        assertEquals("逆向", AgentLevelRuntime(AgentLevel.REVERSE, AgentLevel.REVERSE).label)
        assertEquals("自动→开发", AgentLevelRuntime(AgentLevel.AUTO, AgentLevel.DEVELOP).shortLabel)
        assertEquals(
            "中途升档必须可见",
            "自动→逆向（升档）",
            AgentLevelRuntime(AgentLevel.AUTO, AgentLevel.REVERSE, escalated = true).label,
        )
    }

    // ---------------------------------------------------------------- 启发式

    @Test
    fun `small scope and fast candidate heuristics`() {
        assertTrue(AgentLevels.hasSmallScopeIntent("做一个单页的 index.html"))
        assertTrue(AgentLevels.isBoundedFastTask("做一个单文件计算器"))
        assertFalse("游戏关键词不算有界快速", AgentLevels.isBoundedFastTask("做一个单文件小游戏"))
        assertTrue(AgentLevels.isFastCandidate("你好"))
        assertFalse(AgentLevels.isFastCandidate("帮我写一个登录页面"))
        assertFalse("长句不算快速候选", AgentLevels.isFastCandidate("这一句话要超过三十二个字所以不能被判断成快速候选任务吧对不对呀真的吗"))
    }

    @Test
    fun `large task and reverse intent heuristics`() {
        assertTrue(AgentLevels.isLargeTask("x".repeat(200)))
        assertTrue("附件算大任务", AgentLevels.isLargeTask("看一下", attachmentCount = 1))
        assertFalse(AgentLevels.isLargeTask("看一下"))
        assertTrue(AgentLevels.hasReverseIntent("用 IDA 分析这个 so"))
        assertFalse(AgentLevels.hasReverseIntent("做一个网页"))
        assertTrue(AgentLevels.hasSubagentIntent("派两个子代理并行调研"))
    }

    // ---------------------------------------------------------------- 滑块/收口/推理

    @Test
    fun `slider math maps fractions to four stops`() {
        assertEquals(0, AgentLevels.indexForFraction(0f))
        assertEquals(1, AgentLevels.indexForFraction(0.4f))
        assertEquals(2, AgentLevels.indexForFraction(0.8f))
        assertEquals(3, AgentLevels.indexForFraction(1f))
        assertEquals(0, AgentLevels.indexForFraction(-1f))
        assertEquals(3, AgentLevels.indexForFraction(9f))
        val (left, right, t) = AgentLevels.blendFor(0.5f)
        assertEquals(0, left)
        assertEquals(1, right)
        assertEquals(0.5f, t, 0.001f)
        assertEquals(Triple(0, 0, 0f), AgentLevels.blendFor(1f, count = 1))
    }

    @Test
    fun `convergence fires exactly at configured step`() {
        val spec = AgentLevels.spec(AgentLevel.DAILY, AgentLevel.DAILY)
        assertFalse(AgentLevels.shouldConverge(0, spec))
        assertTrue(AgentLevels.shouldConverge(spec.convergenceStep, spec))
        assertFalse(AgentLevels.shouldConverge(spec.convergenceStep + 1, spec))
        assertTrue(AgentLevels.convergenceMessage(8).contains("8"))
        val never = spec.copy(convergenceStep = 0)
        assertFalse(AgentLevels.shouldConverge(0, never))
    }

    @Test
    fun `deepen effort raises to high when supported`() {
        assertEquals(
            ReasoningEffort.HIGH,
            AgentLevels.deepenEffort(ReasoningEffort.LOW, listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH)),
        )
        assertEquals(
            "用户设置更高时保留",
            ReasoningEffort.MAX,
            AgentLevels.deepenEffort(ReasoningEffort.MAX, listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH)),
        )
        assertEquals(
            "不支持 high 时取支持的最高档",
            ReasoningEffort.MEDIUM,
            AgentLevels.deepenEffort(ReasoningEffort.LOW, listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM)),
        )
        assertEquals(
            ReasoningEffort.LOW,
            AgentLevels.deepenEffort(ReasoningEffort.LOW, emptyList()),
        )
    }

    @Test
    fun `bounded script reverse converges early and forbids template hunting`() {
        val bounded = AgentLevels.resolve(AgentLevel.REVERSE, "写一个 Frida hook 模板")
        assertTrue("有界逆向交付必须注入收敛纪律", bounded.factLine.contains("有界反向交付"))
        assertTrue(bounded.factLine.contains("不要为找模板翻设备目录"))
        assertEquals("有界脚本任务提前收口", 10, bounded.convergenceStep)
        val normal = AgentLevels.resolve(AgentLevel.REVERSE, "逆向分析这个 APK 的签名算法")
        assertEquals("普通逆向任务保持完整取证预算", 22, normal.convergenceStep)
        assertFalse(normal.factLine.contains("有界反向交付"))
    }

    @Test
    fun `mode constants are pinned`() {
        assertEquals(16, AgentLevels.SMALL_SCOPE_MAX_STEPS)
        assertEquals(40_000, AgentLevels.LONG_TASK_MAX_PROMPT_TOKENS) // 2026-11-08 P1：前瞻式"下一次请求预计输入"兜底下限
        assertEquals(24, AgentLevels.COMPLEX_TASK_MAX_TOOL_STEPS)
        assertNotNull(AgentLevel.DAILY.short)
        assertNotNull(AgentLevel.DEVELOP.benefit)
        assertNotNull(AgentLevel.REVERSE.cost)
        assertNotNull(AgentLevel.AUTO.cost)
    }

    @Test
    fun `capability questions are consult-only`() {
        // 真机投诉原句：问能力却自己跑去本机装 SDK 编译
        assertTrue(AgentLevels.isCapabilityQuestion("能使用云端编译环境吗？"))
        assertTrue(AgentLevels.isCapabilityQuestion("你能用 frida 吗"))
        assertTrue(AgentLevels.isCapabilityQuestion("支持 C/C++ 编译吗？"))
        assertTrue(AgentLevels.isCapabilityQuestion("有没有云端环境呢"))
        // 带明确动作请求的“疑问句”仍然是任务，不能误拦
        assertFalse(AgentLevels.isCapabilityQuestion("能不能帮我编译一个 APK"))
        assertFalse(AgentLevels.isCapabilityQuestion("可以用云端帮我打包吗"))
        assertFalse(AgentLevels.isCapabilityQuestion("能安装一下这个工具吗"))
        // 不是疑问句：按任务处理
        assertFalse(AgentLevels.isCapabilityQuestion("能使用云端编译环境"))
        assertFalse(AgentLevels.isCapabilityQuestion("帮我编译一个 APK"))
        // 2026-11-21 用户反馈："能不能优化一下？""直接放开了" —— 这是在让 KAI 动手，
        // 不是问能力。旧判定漏了 优化/改/调/弄/搞 等动词，被误判后只答计划、不动手。
        assertFalse(AgentLevels.isCapabilityQuestion("能不能优化一下？"))
        assertFalse(AgentLevels.isCapabilityQuestion("能不能改一下登录逻辑？"))
        assertFalse(AgentLevels.isCapabilityQuestion("直接弄一下吧，可以吗"))
    }
}
