package com.mobileagent.agent

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接线守卫（2026-11-01 审计 P2，DEVLOG 第三十四轮遗留）：工具执行期间必须有**停止安全点**。
 *
 * 真实缺陷：`executeToolBatch` 的 `guidanceMonitor` 只监听"用户插话"，不监听"用户点停止"；
 * 长工具（run_shell sleep / 构建 / 截图 / 子代理）在跑时点停止，只能等 15s watchdog 硬取消
 * （真机实测首轮 17.8s）。修复：monitor 轮询到停止请求就取消当前工具协程。
 *
 * 为什么用源码守卫：这里的行为是"协程内的轮询/取消"，纯单测很难在不启动整轮 Agent 的情况下
 * 触发；而本仓库出过"单测绿但生产没接线"的事故，故把接线本身钉死 + StopPolicyTest 覆盖
 * `StopBoundary.isRequested` 的纯逻辑。
 */
class StopToolAbortWiringTest {

    private fun agentLoopSource(): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 AgentLoop.kt（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun guidanceMonitorAlsoWatchesStopRequest() {
        val src = agentLoopSource()
        // 监视器还在（防止改名/删除后守卫假通过）
        assertTrue("executeToolBatch 的 guidanceMonitor 应存在", src.contains("val guidanceMonitor = toolScope.launch"))
        // 停止检查必须真的在 monitor 里（不抛异常的轮询 API，不能误用 throwIfRequested）
        assertTrue(
            "monitor 轮询里必须检查 StopBoundary.isRequested(conversationId)",
            src.contains("StopBoundary.isRequested(conversationId)"),
        )
        // 原有"用户插话"语义不能丢
        assertTrue(
            "引导（用户插话）中断语义必须保留",
            src.contains("guidance.hasPending(conversationId)"),
        )
        // 只中断工具，不在 monitor 里抛取消：收尾仍由批次边界的 throwIfRequested 统一处理。
        assertTrue(
            "monitor 里必须是取消工具（toolJob?.cancel()），不是抛异常",
            src.contains("toolJob?.cancel()"),
        )
    }

    @Test
    fun stopBoundaryExposesNonThrowingQuery() {
        val policy = File("src/main/java/com/mobileagent/agent/StopPolicy.kt").takeIf { it.isFile }
            ?: File("app/src/main/java/com/mobileagent/agent/StopPolicy.kt")
        assertTrue("找不到 StopPolicy.kt", policy.isFile)
        val src = policy.readText()
        assertTrue(
            "StopBoundary 必须提供不抛异常的 isRequested（供执行期轮询）",
            src.contains("fun isRequested(conversationId: Long?)"),
        )
        assertTrue(
            "isRequested 必须复用 RunContextHolder 的既有停止状态（不造新状态）",
            src.contains("com.mobileagent.tools.RunContextHolder.isStopRequested(conversationId)"),
        )
    }
}
