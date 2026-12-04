package com.mobileagent.agent.prompt

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1.2 接线守卫：易变运行时事实必须真的**从 system 移到消息尾部**（删掉接线测试变红）。
 *
 * 背景：`SystemPrompt` 段落化本身是纯重构；本轮的缓存收益来自"易变事实不在 system 里"。
 * 如果只是把段落分级做好、却忘了在 AgentLoop 里注入快照，模型就再也看不到"当前时间/历史省略"——
 * 单测（函数级）不会红，只有源码守卫能钉死"生产路径真的接上了"。
 */
class PromptCacheWiringTest {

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
    fun systemPromptNoLongerRendersVolatileFacts() {
        val src = source("agent/SystemPrompt.kt")
        assertFalse(
            "「当前时间」段必须已移出 system（改由 RuntimeContextSnapshot 注入）",
            src.contains("### 当前时间"),
        )
        assertFalse(
            "「历史省略」段必须已移出 system",
            src.contains("条对话记录已被省略"),
        )
        assertFalse(
            "STEP 段常量名不应再留在 SystemPrompt（防止有人把易变段加回 system）",
            src.contains("HISTORY_OMITTED") || src.contains("CURRENT_TIME"),
        )
    }

    @Test
    fun agentLoopInjectsRuntimeSnapshotAtMessageTail() {
        val src = source("agent/AgentLoop.kt")
        assertTrue(
            "rebuildMessages 必须渲染运行时上下文快照",
            Regex("RuntimeContextSnapshot\\.render\\(").containsMatchIn(src),
        )
        assertTrue(
            "快照事实必须来自本轮 history.droppedCount 与冻结的 runTimestamp",
            Regex("RuntimeContextFacts\\([\\s\\S]{0,200}?droppedCount = history\\.droppedCount").containsMatchIn(src) &&
                Regex("RuntimeContextFacts\\([\\s\\S]{0,200}?currentTime = runTimestamp").containsMatchIn(src),
        )
        // 快照必须在证据闸门要求之后追加、且是 user-role 消息（放在消息最尾部）。
        assertTrue(
            "运行时快照必须作为消息尾部 user-role 追加（在证据闸门指令之后）",
            Regex(
                "gates\\.evidenceInstruction\\?\\.let \\{ add\\(LlmMessage\\(Role\\.USER, it\\)\\) \\}" +
                    "[\\s\\S]{0,300}?runtimeSnapshotText\\(\\)\\?\\.let \\{ add\\(LlmMessage\\(Role\\.USER, it\\)\\) \\}",
            ).containsMatchIn(src),
        )
        // 估算口径必须包含快照（否则压缩判断比实发请求乐观）。
        assertTrue(
            "estimateRequestTokens 必须把尾部快照计入估算",
            src.contains("snapshotTokens"),
        )
    }

    @Test
    fun snapshotIsOnlyWiredInAgentLoop() {
        // 快照是"请求装配"层的东西：只能由 AgentLoop 在重建消息时注入；
        // 若 UI/仓储也注入，会出现同一条事实两个来源（S11 单一读取路径）。
        val mainDir = File("app/src/main/java/com/mobileagent").takeIf { it.isDirectory }
            ?: File("src/main/java/com/mobileagent")
        val offenders = mainDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "RuntimeContextSnapshot.kt" }
            .filter { file ->
                runCatching { file.readText().contains("RuntimeContextSnapshot.render(") }.getOrDefault(false)
            }
            .map { it.name }
            .toList()
        assertEqualsList(listOf("AgentLoop.kt"), offenders)
    }

    private fun assertEqualsList(expected: List<String>, actual: List<String>) {
        assertTrue(
            "运行时快照只能由 AgentLoop 注入（实际：$actual）",
            expected == actual,
        )
    }
}
