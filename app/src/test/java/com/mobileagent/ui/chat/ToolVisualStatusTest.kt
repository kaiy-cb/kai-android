package com.mobileagent.ui.chat

import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具卡显示层状态映射（Wave2-C）：
 * ToolStatus 数据模型只有 RUNNING/OK/FAILED，聊天 UI 无写权限，所以在显示层区分
 * 「真失败 / 命令退出码非 0 / 被策略闸门拦截 / 需要用户决定」——否则长任务里
 * 104 次"失败"有一半其实是闸门打回，用户会以为功能坏了（审计 UI-P1-2）。
 */
class ToolVisualStatusTest {

    private fun card(
        status: ToolStatus = ToolStatus.FAILED,
        output: String? = null,
        name: String = "run_shell",
    ) = ToolCard(
        key = "t1",
        name = name,
        args = "{}",
        status = status,
        output = output,
        elapsedMs = null,
    )

    @Test
    fun `running and ok stay as-is`() {
        assertEquals(ToolVisualStatus.RUNNING, toolVisualStatus(card(ToolStatus.RUNNING)))
        assertEquals(ToolVisualStatus.OK, toolVisualStatus(card(ToolStatus.OK, "done")))
    }

    @Test
    fun `route gate and missing impact are blocked not failed`() {
        // 真机日志里的原文样例（RouteGate / ShellTools impact 校验）
        val routeGate = "[路线闸门] 已拦截「下载文件」：这是昂贵/不可逆动作，必须先让用户确认方案再执行。"
        assertEquals(
            ToolVisualStatus.BLOCKED,
            toolVisualStatus(card(output = routeGate)),
        )
        val impact = "这次调用需要用户审批，但你没有填 impact —— 还没到用户那里，先被打回了。请先想清楚…"
        assertEquals(ToolVisualStatus.BLOCKED, toolVisualStatus(card(output = impact)))
        val doomLoop = "❌ 死循环刹车：检测到「run_shell」用相同参数已经调用 3 次，已拦截。"
        assertEquals(ToolVisualStatus.BLOCKED, toolVisualStatus(card(output = doomLoop)))
    }

    @Test
    fun `pending user decision is needs_user`() {
        val text = "这个操作需要用户确认：是否允许覆盖 /sdcard/a.txt？"
        assertEquals(ToolVisualStatus.NEEDS_USER, toolVisualStatus(card(output = text)))
    }

    @Test
    fun `non zero exit is a warning not a hard failure`() {
        // 多命令串 `;` 最后一条失败也常见：不能画成刺眼红色
        assertEquals(ToolVisualStatus.WARN, toolVisualStatus(card(output = "out=exit=1 ...")))
        assertEquals(ToolVisualStatus.WARN, toolVisualStatus(card(output = "exit_code=2")))
        // 没有退出码标记的报错仍然算真失败
        assertEquals(ToolVisualStatus.FAILED, toolVisualStatus(card(output = "[stderr] ls: no such file")))
    }

    @Test
    fun `plain failure without exit marker is failed`() {
        assertEquals(ToolVisualStatus.FAILED, toolVisualStatus(card(output = "工具执行超时")))
        assertEquals(ToolVisualStatus.FAILED, toolVisualStatus(card(output = null)))
    }

    @Test
    fun `first error line prefers error looking rows`() {
        val output = "started\n[stderr] Traceback: boom\nrest"
        val line = firstErrorLine(output)
        assertTrue(line.contains("Traceback") || line.contains("stderr"))
    }

    @Test
    fun `group title counts failures and blocked separately`() {
        val ok = card(ToolStatus.OK, "done").copy(key = "1")
        val failed = card(output = "工具执行超时").copy(key = "2")
        val blocked = card(output = "[路线闸门] 已拦截").copy(key = "3")
        val needUser = card(output = "需要你确认是否继续").copy(key = "4")
        val title = toolGroupTitle(listOf(ok, failed, blocked, needUser))
        assertTrue(title.startsWith("工具调用 4 次"))
        assertTrue(title.contains("失败 1"))
        // "拦截"与"待定"分开统计：被策略拦下的与等用户决定的不是一回事（审计 P2-2）
        assertTrue(title.contains("拦截 1"))
        assertTrue(title.contains("待定 1"))
    }

    @Test
    fun `group title unchanged when everything succeeded`() {
        val ok = card(ToolStatus.OK, "done")
        assertEquals("工具调用 1 次", toolGroupTitle(listOf(ok)))
    }

    @Test
    fun `attention filter keeps only real failures blocked and pending`() {
        val ok = card(ToolStatus.OK, "done").copy(key = "1")
        val failed = card(output = "工具执行超时").copy(key = "2")
        val running = card(ToolStatus.RUNNING).copy(key = "3")
        val needUser = card(output = "需要你确认").copy(key = "4")
        val warn = card(output = "exit=1").copy(key = "5")
        val attention = toolsNeedingAttention(listOf(ok, failed, running, needUser, warn))
        // RUNNING/WARN 不再被"只看失败"留下（审计 P2-2）
        assertEquals(listOf("2", "4"), attention.map { it.key })
    }

    // ---------------------------------------------------------------- 默认折叠（P1-3）

    @Test
    fun `only last live failure auto expands`() {
        assertTrue(
            shouldAutoExpandToolFailure(
                live = true,
                running = true,
                isLastFailure = true,
                visual = ToolVisualStatus.FAILED,
            ),
        )
        assertTrue(
            shouldAutoExpandToolFailure(
                live = true,
                running = true,
                isLastFailure = true,
                visual = ToolVisualStatus.BLOCKED,
            ),
        )
        // 历史消息（非 live）一律默认折叠
        assertFalse(
            shouldAutoExpandToolFailure(
                live = false,
                running = false,
                isLastFailure = true,
                visual = ToolVisualStatus.FAILED,
            ),
        )
        // 不是"最后一个失败"的也不自动展开
        assertFalse(
            shouldAutoExpandToolFailure(
                live = true,
                running = true,
                isLastFailure = false,
                visual = ToolVisualStatus.FAILED,
            ),
        )
        // 成功/运行中的卡永远不自动展开
        assertFalse(
            shouldAutoExpandToolFailure(
                live = true,
                running = true,
                isLastFailure = true,
                visual = ToolVisualStatus.OK,
            ),
        )
    }

    @Test
    fun `last failure key points at the final failed or blocked card`() {
        val ok = card(ToolStatus.OK, "done").copy(key = "1")
        val failed = card(output = "工具执行超时").copy(key = "2")
        val blocked = card(output = "[路线闸门] 已拦截").copy(key = "3")
        val ok2 = card(ToolStatus.OK, "done").copy(key = "4")
        assertEquals("3", lastFailureKey(listOf(ok, failed, blocked, ok2)))
        assertEquals(null, lastFailureKey(listOf(ok, ok2)))
    }

    // ---------------------------------------------------------------- 误判收窄（P2-1）

    @Test
    fun `generic words deep in output no longer misclassify as blocked`() {
        // 普通日志里的"已拦截/安全策略/被打回"不再算闸门（只有首行强特征才算）
        val firewallLog = card(
            output = "started\n" + "x".repeat(300) + " 已拦截 3 个请求，安全策略生效",
        )
        assertEquals(ToolVisualStatus.FAILED, toolVisualStatus(firewallLog))
        val successWithWords = card(ToolStatus.OK, "文件内容：这里的安全策略说明……")
        assertEquals(ToolVisualStatus.OK, toolVisualStatus(successWithWords))
    }
}
