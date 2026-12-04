package com.mobileagent.agent.token

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（R5 / docs/TESTING-RULES.md）：**TokenMeter 必须真的接进生产链路**。
 *
 * ## 为什么需要这个测试（本仓库真实先例）
 * 2026-11-07 之前 `TokenMeter` / `ToolResultPruner` / `ImageOffload` 都写好了、单测全绿，
 * 但主源码零引用——"单测全绿但生产没接线"在本仓库发生过不止一次（EvidenceGate 也是）。
 * 纯逻辑测试只能证明算法对，证明不了它被调用；所以这里用源码守卫钉死整条链路：
 *
 * AgentLoop（锚点 + 增量 + 事件）→ RunCoordinator（运行态）→ ChatViewModel（UI 状态）→ ChatScreen（展示）。
 *
 * 任何一环被删掉/改成空转，这个测试必须变红。
 */
class ContextPressureWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relative"),
            File("app/src/main/java/com/mobileagent/$relative"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $relative（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun agentLoopAccumulatesRealUsageAndGrowthIntoTracker() {
        val src = source("agent/AgentLoop.kt")
        assertTrue(
            "AgentLoop 必须实例化 ContextPressureTracker（否则 TokenMeter 还是死代码）",
            Regex("ContextPressureTracker\\(\\)").containsMatchIn(src),
        )
        assertTrue(
            "拿到真实 usage 时必须 as tracker.onUsage(...)（真值锚点）",
            Regex("contextPressure\\.onUsage\\(").containsMatchIn(src),
        )
        assertTrue(
            "工具结果/助手消息必须累计进 tracker（addText），否则 projected 永远等于 pressure",
            Regex("contextPressure\\.addText\\(").containsMatchIn(src),
        )
        assertTrue(
            "压缩成功后必须作废锚点（onCompacted），否则压缩完投影停在压缩前的体积",
            Regex("contextPressure\\.onCompacted\\(\\)").containsMatchIn(src),
        )
        assertTrue(
            "必须在步骤边界上报 ContextPressureEstimate 事件（否则 UI 拿不到运行中投影）",
            Regex("AgentEvent\\.ContextPressureEstimate\\(").containsMatchIn(src),
        )
    }

    @Test
    fun runCoordinatorCarriesProjectionIntoRunState() {
        val src = source("agent/RunCoordinator.kt")
        assertTrue(
            "RunCoordinator.reduce 必须处理 ContextPressureEstimate 事件",
            Regex("is AgentEvent\\.ContextPressureEstimate").containsMatchIn(src),
        )
        assertTrue(
            "运行态必须写入 projectedTokens（ConversationRunState 字段）",
            Regex("projectedTokens\\s*=\\s*event\\.projectedTokens").containsMatchIn(src),
        )
        // 压缩完成必须把投影一起作废（与 promptTokens 同一纪律，避免"压完还是 100%"）。
        val compactionDone = Regex(
            "is AgentEvent\\.CompactionDone -> update\\(conversationId\\) \\{[\\s\\S]{0,300}?projectedTokens = null",
        )
        assertTrue(
            "CompactionDone 必须清空 projectedTokens（旧锚点已作废）",
            compactionDone.containsMatchIn(src),
        )
    }

    @Test
    fun chatViewModelMirrorsProjectionAndLegacyFieldsAreStillWritten() {
        val src = source("ui/chat/ChatViewModel.kt")
        assertTrue(
            "UI 状态必须接收运行层投影（projectedTokens = st.projectedTokens）",
            Regex("projectedTokens\\s*=\\s*st\\.projectedTokens").containsMatchIn(src),
        )
        assertTrue(
            "ContextUsageState 必须声明 projectedTokens 字段",
            Regex("val projectedTokens: Int\\?").containsMatchIn(src),
        )
        // 原有真值/估算口径不能因为加投影而丢（两个事实都要留，见 S11）。
        assertTrue(
            "ContextUsageState.used 仍必须包含 ContextBudget.usedTokens 口径",
            Regex("ContextBudget\\.usedTokens\\(lastPromptTokens, estimatedTokens\\)").containsMatchIn(src),
        )
        // 真机踩过的坑（2026-11-07）：打开"上下文用量"弹窗会先 refreshContextUsage → refreshMeta，
        // 如果 refreshMeta 重建状态时不保留运行层投影，弹窗里就只剩"上次实测"、没有"预计下一次"。
        assertTrue(
            "运行中 refreshMeta 必须保留运行层投影（否则打开用量弹窗时投影会消失）",
            Regex(
                "projectedTokens = if \\(mirroredRunning && sameConversation\\) prev\\?\\.projectedTokens else null",
            ).containsMatchIn(src),
        )
    }

    @Test
    fun chatScreenShowsProjectionToUser() {
        val src = source("ui/chat/ChatScreen.kt")
        assertTrue(
            "上下文弹窗必须展示预计下一次（参考）读数（否则接线用户看不见）",
            Regex("ctx\\.projectedTokens").containsMatchIn(src),
        )
        assertTrue(
            "文案必须标明是参考值（DSH 语义：不做计费/门禁）",
            Regex("预计下一次（参考）").containsMatchIn(src),
        )
    }
}
