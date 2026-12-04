package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（2026-11-07 四档重设计）：自动档的**选域**必须尊重"快速/有界交付物"意图。
 *
 * 旧实现是"标准开跑 + 运行中升专家"（真机出现"快速分诊被中途升专家跑 6 分钟"）。
 * 新设计：自动档只在开跑时选 日常/开发/逆向 之一，不再有运行中升降档；
 * 本文件钉死"选域函数真的使用快速意图/有界交付物信号"，且 AgentLoop 里不再有旧升档函数。
 */
class AutoQuickIntentWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/" + relative),
            File("app/src/main/java/com/mobileagent/" + relative),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 " + relative + "（工作目录=" + File(".").absolutePath + "）", found != null)
        return found!!.readText()
    }

    @Test
    fun autoSelectionRespectsQuickAndSmallScopeIntent() {
        val levels = source("agent/AgentLevel.kt")
        assertTrue("自动选域必须存在", levels.contains("fun autoPickMode("))
        assertTrue(
            "选域必须先看快速意图/有界交付物（避免把单文件小任务按开发流程跑）",
            levels.contains("hasSmallScopeIntent(taskText) || isQuickIntentTask(taskText)"),
        )
    }

    @Test
    fun runtimeAutoEscalationIsGone() {
        val loop = source("agent/AgentLoop.kt")
        assertFalse("四档设计不再做运行中自动升降档", loop.contains("escalateAutoLevelIfNeeded"))
        assertFalse("四档设计不再做运行中自动升降档", loop.contains("downgradeAutoLevelIfNeeded"))
    }
}
