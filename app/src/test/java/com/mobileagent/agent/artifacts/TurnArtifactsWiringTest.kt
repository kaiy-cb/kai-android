package com.mobileagent.agent.artifacts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（P0.3）：聊天页「交付/改动」卡片必须真的接进生产链路。
 *
 * 为什么需要源码守卫（本仓库真实先例）：`EvidenceGate` 曾经"逻辑写好了但没接线"，
 * 单元测试全绿、生产里那条分支永远不可达。卡片这类**跨 4 个文件**的展示能力更容易漏接线：
 * 收尾不写事件 → 重启后没数据；ViewModel 不刷新 → 卡片永远不出现；
 * 界面不渲染 → 数据再对用户也看不见。这里逐条钉死（删掉任一接线，本测试必须变红）。
 */
class TurnArtifactsWiringTest {

    private fun source(relative: String): String {
        // 单测的工作目录既可能是模块目录（app/），也可能是仓库根；两种都试（同 EvidenceGateWiringTest）。
        val candidates = listOf(
            File(relative),
            File("app/$relative"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue(
            "找不到 $relative（工作目录=${File(".").absolutePath}）",
            found != null,
        )
        return found!!.readText()
    }

    @Test
    fun `run coordinator always records turn artifacts when a turn ends`() {
        val src = source("src/main/java/com/mobileagent/agent/RunCoordinator.kt")
        assertTrue(
            "RunCoordinator 收尾必须记录 turn_artifacts 事件（否则重启后没有卡片数据）",
            src.contains("TurnArtifactsCodec.EVENT_TYPE"),
        )
        assertTrue(
            "事件内容必须由 codec 编码（workspace + presented），不能手拼",
            src.contains("TurnArtifactsCodec.encode(summary, presented)"),
        )
        assertTrue(
            "必须用共享事件类型常量（避免字面量漂移）",
            src.contains("sessionEvents.record("),
        )
        // 只允许一条 turn_artifacts 写入点：多写会互相覆盖/刷日志。
        assertEqualsOne(
            "turn_artifacts 的写入点",
            Regex("TurnArtifactsCodec\\.EVENT_TYPE").findAll(src).count(),
        )
    }

    @Test
    fun `chat view model reads through the repository and refreshes on run end`() {
        val src = source("src/main/java/com/mobileagent/ui/chat/ChatViewModel.kt")
        assertTrue(
            "ViewModel 必须经 TurnArtifactsRepository.latest() 读取（单一读取路径）",
            Regex("turnArtifacts\\.latest\\(").containsMatchIn(src),
        )
        assertTrue(
            "轮末（running true→false）必须刷新卡片数据（否则任务结束也不出现）",
            src.contains("refreshTurnArtifacts(st.conversationId)"),
        )
        assertTrue(
            "切换会话 / App 重启后必须刷新该会话自己的卡片",
            src.contains("refreshTurnArtifacts(resolved)"),
        )
        assertTrue(
            "切会话必须先清空卡片（不串台）",
            Regex("mirroredCompacting = false[\\s\\S]{0,400}?clearTurnArtifacts\\(\\)").containsMatchIn(src),
        )
        assertTrue(
            "任务开始必须清空卡片（运行中不显示上一轮旧数据）",
            Regex("} else \\{\\s*(?://[^\\n]*\\n\\s*)*clearTurnArtifacts\\(\\)").containsMatchIn(src),
        )
        assertFalse(
            "UI 层不许直接读会话事件日志（应走 TurnArtifactsRepository）",
            src.contains("SessionEventRecorder") || src.contains(".readEvents("),
        )
        assertFalse(
            "UI 层不许直接读内存 store（应走 TurnArtifactsRepository）",
            src.contains("DeliverablesStore.") || src.contains("WorkspaceChanges.latest("),
        )
    }

    @Test
    fun `chat screen renders the card only when idle`() {
        val src = source("src/main/java/com/mobileagent/ui/chat/ChatScreen.kt")
        assertTrue(
            "聊天页必须渲染 TurnArtifactsCard（数据对了也要有人画）",
            src.contains("TurnArtifactsCard("),
        )
        assertTrue(
            "卡片数据必须来自 ViewModel 的只读流",
            src.contains("viewModel.turnArtifactsFlow"),
        )
        assertTrue(
            "运行中不显示（产物在轮末才定稿）",
            Regex("!state\\.running[\\s\\S]{0,400}?TurnArtifactsCard\\(").containsMatchIn(src),
        )
        assertTrue(
            "卡片必须挂在消息流末尾（key 带会话 id，切会话不串台）",
            src.contains("item(key = \"turn-artifacts-"),
        )
    }

    @Test
    fun `session event recorder exposes a safe event reader`() {
        val src = source("src/main/java/com/mobileagent/data/sessionlog/SessionEventRecorder.kt")
        assertTrue(
            "必须新增 readEvents（卡片的回看来源）",
            Regex("suspend fun readEvents\\s*\\(\\s*conversationId: Long\\s*\\)\\s*:\\s*List<SessionEventEnvelope>")
                .containsMatchIn(src),
        )
        assertTrue(
            "读取失败/日志禁用必须返回空列表，绝不抛",
            src.contains("log?.read(conversationId)?.events.orEmpty()"),
        )
    }

    private fun assertEqualsOne(what: String, count: Int) {
        assertTrue("$what 必须恰好出现 1 次，实际 $count 次", count == 1)
    }
}
