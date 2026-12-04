package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「卡壳」修复的回归测试（2026-11-12 用户反馈）。
 *
 * 用户原话：有些命令跑一两个小时都搞不完，一直卡在一个地方不动。
 * 根因不是命令本身——`run_shell` 单条命令最多 300 秒；真正能挂 20 分钟的是**模型请求**：
 * `LlmDispatcher` 单步静默重连 5 次 × 180 秒、总死线 20 分钟。
 * 而重连提示 `RunNotice` 在 `RunCoordinator.reduce` 里被无条件丢弃 →
 * 这 20 分钟里状态行一个字都不变，用户看到的就是"卡死"。
 *
 * 这里锁住"连接层提示必须透出、其它内部 notice 仍然不许覆盖状态行"。
 */
class RunNoticeSurfaceTest {

    @Test
    fun `重连提示要能被看见`() {
        assertTrue(shouldSurfaceNotice("上游无响应，正在重新连接…"))
        assertTrue(shouldSurfaceNotice("上游仍无响应，第 3 次重连…"))
    }

    @Test
    fun `内部运营式提示不许覆盖状态行`() {
        // 这些是历史真机反馈里"很违和"的截断文案来源
        assertFalse(shouldSurfaceNotice("已提醒模型评审证据"))
        assertFalse(shouldSurfaceNotice("执行深度：自动 → 开发"))
        assertFalse(shouldSurfaceNotice("上下文已压缩：120 条 → 摘要"))
    }

    @Test
    fun `空提示不覆盖`() {
        assertFalse(shouldSurfaceNotice(""))
    }
}
