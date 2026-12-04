package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（2026-10-30）：`accept_check` 失败必须真的喂进证据闸门。
 *
 * ## 为什么需要这个测试（真实事故）
 * [EvidenceGate] 内部早就写好了 `accept_check` 的 `ok=false` 分支（验收失败 = 又改了东西），
 * 但 AgentLoop 过去只在 `if (ok)` 里调用 `EvidenceGate.onTool(...)`：
 * - 失败分支永远不可达 → 验收没过也不会打回，"能跑就行"照样收尾；
 * - `AcceptanceGateTest` 直接调状态机，所以一直是**假绿**（单测全过、生产没接线）。
 *
 * 这类"逻辑写好了但没接线"的 bug 单测抓不到，只能用源码守卫钉死：
 * ① 必须传真实的 `ok`（不能传字面量 true）；② 不允许再被 `if (ok)` 包裹。
 */
class EvidenceGateWiringTest {

    private fun agentLoopSource(): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue(
            "找不到 AgentLoop.kt（工作目录=${File(".").absolutePath}）",
            found != null,
        )
        return found!!.readText()
    }

    @Test
    fun evidenceGateReceivesRealOkFlag() {
        val src = agentLoopSource()
        val wired = Regex(
            "EvidenceGate\\.onTool\\(\\s*evidence,\\s*call\\.name,\\s*call\\.arguments,\\s*ok,\\s*step",
        )
        assertTrue(
            "AgentLoop 必须把真实的 ok 传给 EvidenceGate.onTool（否则 accept_check 失败分支不可达）",
            wired.containsMatchIn(src),
        )
        assertFalse(
            "不能用字面量 true 骗过闸门：EvidenceGate.onTool(..., true, ...)",
            Regex("EvidenceGate\\.onTool\\([\\s\\S]{0,120}?arguments,\\s*true,").containsMatchIn(src),
        )
    }

    @Test
    fun evidenceGateCallIsNotWrappedInIfOk() {
        val src = agentLoopSource()
        val wrapped = Regex("if \\(ok\\) \\{[\\s\\S]{0,500}?EvidenceGate\\.onTool\\(")
        assertFalse(
            "EvidenceGate.onTool 不能被 `if (ok)` 包住 —— 验收失败会被漏记（历史 bug）",
            wrapped.containsMatchIn(src),
        )
    }
}
