package com.mobileagent.agent

import com.mobileagent.tools.ConfirmRouteTool
import com.mobileagent.tools.QuestionGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 P0-4③：QuestionGate 必须显式区分"用户作答"与"系统取消/被取代"；
 * ConfirmRouteTool 在**用户取消**时不能 markConfirmed（否则取消=自动同意昂贵动作）。
 */
class RouteConfirmCancelTest {

    private fun routeArgs(): kotlinx.serialization.json.JsonObject = buildJsonObject {
        put("goal", "安装 python 依赖")
        put("recommended", "A")
        // reason 里写明离线：研究门槛自动豁免，这条用例只测取消语义
        put("reason", "离线：web_fetch 超时")
        putJsonArray("options") {
            addJsonObject {
                put("label", "A")
                put("description", "快")
            }
            addJsonObject {
                put("label", "B")
                put("description", "稳")
            }
        }
    }

    @Test
    fun `question gate reports answered flag`() = runBlocking {
        val gate = QuestionGate()
        val deferred = async(Dispatchers.Default) {
            gate.askForAnswer("q", listOf(QuestionGate.Option("A", "")), 42L)
        }
        withTimeout(5_000) { while (gate.pendingByConversation.value[42L] == null) delay(10) }
        gate.answer("A", conversationId = 42L)
        val a = deferred.await()
        assertTrue(a.answered)
        assertTrue(a.text.contains("A"))

        val cancelledDeferred = async(Dispatchers.Default) {
            gate.askForAnswer("q2", listOf(QuestionGate.Option("A", "")), 43L)
        }
        withTimeout(5_000) { while (gate.pendingByConversation.value[43L] == null) delay(10) }
        gate.cancelAll(43L)
        val cancelled = cancelledDeferred.await()
        assertFalse("取消不是用户回答", cancelled.answered)
    }

    @Test
    fun `cancelled route confirmation must not release heavy actions`() = runBlocking {
        RouteGate.begin(null, "装环境")
        val gate = QuestionGate()
        val tool = ConfirmRouteTool(gate)
        val job = async(Dispatchers.Default) { tool.execute(routeArgs()) }
        withTimeout(5_000) { while (gate.pending.value == null) delay(10) }
        gate.cancelAll(null)
        val result = job.await()
        assertFalse("用户取消 → 必须返回错误，不能当成功", result.ok)
        assertFalse("用户取消 → 绝不能 markConfirmed", RouteGate.isConfirmed(null))
    }

    @Test
    fun `answered route confirmation releases heavy actions`() = runBlocking {
        RouteGate.begin(null, "装环境")
        val gate = QuestionGate()
        val tool = ConfirmRouteTool(gate)
        val job = async(Dispatchers.Default) { tool.execute(routeArgs()) }
        withTimeout(5_000) { while (gate.pending.value == null) delay(10) }
        gate.answer("A · 快", conversationId = gate.pending.value?.conversationId)
        val result = job.await()
        assertTrue("用户真的选了方案 → 成功", result.ok)
        assertTrue("用户作答后才放行昂贵动作", RouteGate.isConfirmed(null))
    }
}
