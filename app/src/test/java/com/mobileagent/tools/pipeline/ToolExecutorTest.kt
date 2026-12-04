package com.mobileagent.tools.pipeline

import com.mobileagent.llm.LlmToolCall
import com.mobileagent.tools.ToolResult
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [ToolExecutor] 的 JVM 单测（无 Android / 无 Robolectric）。
 *
 * 覆盖任务书要求的语义：并发上限、输入顺序、异常隔离、取消传播（工具主动取消 + 调用方取消）、
 * 超时（含"取消优先于超时"）、事件 exactly-once、0/1 调用退化、并发=1 等价串行、回调异常隔离。
 *
 * 并发断言不靠 sleep：用 [CompletableDeferred] 把"应同时运行"的调用堵住，再用
 * [awaitCondition]（yield 轮询 + withTimeout 兜底）等待可观测状态，避免"时序承载正确性"。
 */
class ToolExecutorTest {

    // ---------------------------------------------------------------- 基础退化

    @Test
    fun `empty batch returns nothing and never touches callbacks`() = runBlocking {
        val started = AtomicInteger(0)
        val finished = AtomicInteger(0)
        val outcomes = ToolExecutor.runBatch(
            calls = emptyList(),
            concurrency = 4,
            execute = { error("空批次不允许执行任何调用") },
            onStarted = { started.incrementAndGet() },
            onFinished = { _, _, _ -> finished.incrementAndGet() },
        )
        assertTrue(outcomes.isEmpty())
        assertEquals(0, started.get())
        assertEquals(0, finished.get())
    }

    @Test
    fun `single call returns one outcome and fires each event exactly once`() = runBlocking {
        val call = call("a")
        val startedIds = Collections.synchronizedList(mutableListOf<String>())
        val finished = Collections.synchronizedList(mutableListOf<Triple<String, ToolResult, Long>>())
        val outcomes = ToolExecutor.runBatch(
            calls = listOf(call),
            concurrency = 4,
            execute = { ToolResult.ok("done-${it.id}") },
            onStarted = { startedIds += it.id },
            onFinished = { c, r, ms -> finished += Triple(c.id, r, ms) },
        )
        assertEquals(1, outcomes.size)
        val outcome = outcomes.single()
        assertEquals("a", outcome.call.id)
        assertTrue(outcome.result.ok)
        assertEquals("done-a", outcome.result.output)
        assertFalse(outcome.timedOut)
        assertNull(outcome.timeoutMs)
        assertTrue(outcome.started)
        assertTrue("elapsedMs 不应为负", outcome.elapsedMs >= 0L)
        assertEquals(listOf("a"), startedIds.toList())
        assertEquals(1, finished.size)
        assertEquals("done-a", finished.single().second.output)
    }

    // ---------------------------------------------------------------- 并发上限

    @Test(timeout = 15_000)
    fun `concurrency limit keeps at most N calls in flight`() = runBlocking {
        val calls = (1..6).map { call("c$it") }
        val gate = CompletableDeferred<Unit>()
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val executions = AtomicInteger(0)
        val startedCount = AtomicInteger(0)
        val finishedCount = AtomicInteger(0)
        val batch = async {
            ToolExecutor.runBatch(
                calls = calls,
                concurrency = 2,
                execute = { c ->
                    executions.incrementAndGet()
                    val now = active.incrementAndGet()
                    maxActive.updateAndGet { maxOf(it, now) }
                    gate.await()
                    active.decrementAndGet()
                    ToolResult.ok(c.id)
                },
                onStarted = { startedCount.incrementAndGet() },
                onFinished = { _, _, _ -> finishedCount.incrementAndGet() },
            )
        }

        awaitCondition("两个调用应同时占住槽位") { startedCount.get() >= 2 }
        // 若并发上限失效，这里会看到 6 个调用一起启动（active=6），断言立刻失败。
        assertEquals(2, startedCount.get())
        assertEquals("并发上限必须是 2", 2, active.get())
        assertEquals(2, maxActive.get())

        gate.complete(Unit)
        val outcomes = batch.await()
        assertEquals(6, executions.get())
        assertEquals(6, startedCount.get())
        assertEquals(6, finishedCount.get())
        assertEquals(2, maxActive.get())
        assertTrue("必须真的发生过并发（不是退化成串行）", maxActive.get() > 1)
        assertEquals(calls.map { it.id }, outcomes.map { it.call.id })
        assertTrue(outcomes.all { it.result.ok })
    }

    @Test(timeout = 15_000)
    fun `results keep input order even when calls finish in reverse`() = runBlocking {
        val calls = (1..4).map { call("c$it") }
        val gates = calls.associate { it.id to CompletableDeferred<Unit>() }
        val startedCount = AtomicInteger(0)
        val completionOrder = Collections.synchronizedList(mutableListOf<String>())
        val batch = async {
            ToolExecutor.runBatch(
                calls = calls,
                concurrency = 4,
                execute = { c ->
                    gates.getValue(c.id).await()
                    completionOrder += c.id
                    ToolResult.ok(c.id)
                },
                onStarted = { startedCount.incrementAndGet() },
            )
        }

        awaitCondition("四个调用都应已启动") { startedCount.get() == 4 }
        calls.reversed().forEach { gates.getValue(it.id).complete(Unit) }
        val outcomes = batch.await()

        assertEquals(listOf("c4", "c3", "c2", "c1"), completionOrder.toList())
        assertEquals(calls.map { it.id }, outcomes.map { it.call.id })
    }

    // ---------------------------------------------------------------- 异常隔离

    @Test
    fun `throwing tool becomes a friendly error while siblings still run`() = runBlocking {
        val calls = listOf(call("a"), call("b"), call("c"))
        val finishedIds = Collections.synchronizedList(mutableListOf<String>())
        val outcomes = ToolExecutor.runBatch(
            calls = calls,
            concurrency = 3,
            execute = { c ->
                if (c.id == "b") throw IllegalStateException("boom-secret-stack")
                ToolResult.ok("ok-${c.id}")
            },
            onFinished = { c, _, _ -> finishedIds += c.id },
        )

        assertEquals(listOf("a", "b", "c"), outcomes.map { it.call.id })
        assertTrue(outcomes[0].result.ok)
        assertFalse("抛异常的调用必须是失败结果", outcomes[1].result.ok)
        assertEquals(ToolExecutor.MESSAGE_TOOL_FAILED, outcomes[1].result.output)
        // 商业化要求：不把异常类名/堆栈暴露给模型与用户。
        assertFalse(outcomes[1].result.output.contains("IllegalStateException"))
        assertFalse(outcomes[1].result.output.contains("boom-secret-stack"))
        assertTrue(outcomes[2].result.ok)
        assertEquals(3, finishedIds.size)
    }

    @Test
    fun `throwing callbacks are isolated and reported without breaking the batch`() = runBlocking {
        val calls = (1..3).map { call("c$it") }
        val startedIds = Collections.synchronizedList(mutableListOf<String>())
        val finishedIds = Collections.synchronizedList(mutableListOf<String>())
        val callbackErrors = Collections.synchronizedList(mutableListOf<Throwable>())
        val outcomes = ToolExecutor.runBatch(
            calls = calls,
            concurrency = 3,
            execute = { ToolResult.ok(it.id) },
            onStarted = { c ->
                startedIds += c.id
                if (c.id == "c1") throw IllegalStateException("started-listener-boom")
            },
            onFinished = { c, _, _ ->
                finishedIds += c.id
                if (c.id == "c2") throw IllegalStateException("finished-listener-boom")
            },
            onCallbackError = { callbackErrors += it },
        )
        assertEquals(3, outcomes.size)
        assertEquals(3, startedIds.size)
        assertEquals(3, finishedIds.size)
        assertEquals(2, callbackErrors.size)
        assertTrue(outcomes.all { it.result.ok })
    }

    @Test
    fun `execution error callback reports ordinary failures only and is isolated`() = runBlocking {
        // 1) 普通异常：诊断出口收到 (call, 原始异常)；模型/用户只看到友好文案。
        val boom = RuntimeException("boom-secret")
        val reported = Collections.synchronizedList(mutableListOf<Pair<String, Throwable>>())
        val outcomes = ToolExecutor.runBatch(
            calls = listOf(call("ok"), call("bad")),
            concurrency = 2,
            execute = { c -> if (c.id == "bad") throw boom else ToolResult.ok(c.id) },
            onExecutionError = { c, t -> reported += c.id to t },
        )
        assertEquals(1, reported.size)
        assertEquals("bad", reported.single().first)
        assertSame("诊断出口必须拿到原始异常（而不是转成文案后的结果）", boom, reported.single().second)
        assertEquals(ToolExecutor.MESSAGE_TOOL_FAILED, outcomes[1].result.output)
        assertFalse(outcomes[1].result.output.contains("boom-secret"))
        assertTrue(outcomes[0].result.ok)

        // 2) 诊断出口自己抛异常：隔离，不影响批次结果。
        val isolatedOutcomes = ToolExecutor.runBatch(
            calls = listOf(call("x"), call("y")),
            concurrency = 2,
            execute = { throw IllegalStateException("every call fails") },
            onExecutionError = { _, _ -> throw IllegalStateException("logging boom") },
        )
        assertEquals(2, isolatedOutcomes.size)
        assertTrue(isolatedOutcomes.all { !it.result.ok && it.result.output == ToolExecutor.MESSAGE_TOOL_FAILED })

        // 3) 取消路径不调用诊断出口，且 CancellationException 继续上抛。
        val cancelledReports = Collections.synchronizedList(mutableListOf<Pair<String, Throwable>>())
        var captured: CancellationException? = null
        try {
            ToolExecutor.runBatch(
                calls = listOf(call("z")),
                concurrency = 1,
                execute = { throw CancellationException("tool cancelled") },
                onExecutionError = { c, t -> cancelledReports += c.id to t },
            )
            fail("CancellationException 必须继续上抛，不能转成普通执行异常")
        } catch (e: CancellationException) {
            captured = e
        }
        assertNotNull(captured)
        assertTrue("取消路径不允许走普通执行异常回调", cancelledReports.isEmpty())
    }

    // ---------------------------------------------------------------- 取消

    @Test(timeout = 15_000)
    fun `tool cancellation cancels the whole batch and still finishes every call once`() = runBlocking {
        val calls = listOf(call("a"), call("b"), call("c"))
        val never = CompletableDeferred<Unit>()
        val finishes = Collections.synchronizedList(mutableListOf<Pair<String, ToolResult>>())
        val toolCancellation = CancellationException("工具自己取消了")

        var captured: CancellationException? = null
        try {
            ToolExecutor.runBatch(
                calls = calls,
                concurrency = 3,
                execute = { c ->
                    if (c.id == "b") throw toolCancellation
                    never.await()
                    ToolResult.ok(c.id)
                },
                onFinished = { c, r, _ -> finishes += c.id to r },
            )
            fail("工具抛 CancellationException 时必须上抛，不能被转成普通错误结果")
        } catch (e: CancellationException) {
            captured = e
        }
        assertNotNull(captured)

        // 整批取消也必须给每个调用恰好一次 finish（用 AgentLoop finally 的中断文案）。
        assertEquals(3, finishes.size)
        assertEquals(setOf("a", "b", "c"), finishes.map { it.first }.toSet())
        finishes.forEach { (_, result) ->
            assertFalse(result.ok)
            assertEquals(ToolExecutor.MESSAGE_BATCH_INTERRUPTED, result.output)
        }
    }

    @Test(timeout = 15_000)
    fun `caller cancellation interrupts started calls and finishes each exactly once`() = runBlocking {
        val calls = (1..3).map { call("c$it") }
        val never = CompletableDeferred<Unit>()
        val active = AtomicInteger(0)
        val startedCount = AtomicInteger(0)
        val finishes = Collections.synchronizedList(mutableListOf<Pair<String, ToolResult>>())
        val captured = AtomicReference<CancellationException?>(null)
        var returnedNormally = false

        val job = launch {
            try {
                ToolExecutor.runBatch(
                    calls = calls,
                    concurrency = 3,
                    execute = {
                        active.incrementAndGet()
                        try {
                            never.await()
                            ToolResult.ok("never")
                        } finally {
                            active.decrementAndGet()
                        }
                    },
                    onStarted = { startedCount.incrementAndGet() },
                    onFinished = { c, r, _ -> finishes += c.id to r },
                )
                returnedNormally = true
            } catch (e: CancellationException) {
                captured.set(e)
                throw e
            }
        }

        awaitCondition("三个调用都应在执行中") { startedCount.get() == 3 && active.get() == 3 }
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertFalse("取消后 runBatch 不能正常返回", returnedNormally)
        assertNotNull(captured.get())
        // 批次返回/抛出前所有已启动 work 必须停稳。
        assertEquals(0, active.get())
        // 恰好一次 finish（含取消收尾），且不再产生"工具执行异常"这种普通失败结果。
        assertEquals(3, finishes.size)
        assertEquals(setOf("c1", "c2", "c3"), finishes.map { it.first }.toSet())
        finishes.forEach { (_, result) ->
            assertFalse(result.ok)
            assertEquals(ToolExecutor.MESSAGE_BATCH_INTERRUPTED, result.output)
        }
    }

    @Test(timeout = 15_000)
    fun `cancellation during a timed call propagates instead of becoming a timeout result`() = runBlocking {
        val calls = listOf(call("slow", "slow_tool"))
        val never = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val finishes = Collections.synchronizedList(mutableListOf<Pair<String, ToolResult>>())
        val captured = AtomicReference<CancellationException?>(null)

        val job = launch {
            try {
                ToolExecutor.runBatch(
                    calls = calls,
                    concurrency = 1,
                    timeoutOf = { 60_000L },
                    execute = {
                        started.complete(Unit)
                        never.await()
                        ToolResult.ok("never")
                    },
                    onFinished = { c, r, _ -> finishes += c.id to r },
                )
            } catch (e: CancellationException) {
                captured.set(e)
                throw e
            }
        }

        started.await()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertNotNull(captured.get())
        assertEquals(1, finishes.size)
        assertFalse(finishes.single().second.ok)
        // 取消优先于超时：不能拿到"工具执行超时"结果（CE 被吞）。
        assertEquals(ToolExecutor.MESSAGE_BATCH_INTERRUPTED, finishes.single().second.output)
    }

    // ---------------------------------------------------------------- 超时

    @Test(timeout = 15_000)
    fun `declared timeout yields a timeout result without stopping the batch`() = runBlocking {
        val calls = listOf(call("fast", "fast_tool"), call("slow", "slow_tool"))
        val finishedIds = Collections.synchronizedList(mutableListOf<String>())
        val outcomes = ToolExecutor.runBatch(
            calls = calls,
            concurrency = 2,
            timeoutOf = { name -> if (name == "slow_tool") 100L else null },
            execute = { c ->
                if (c.id == "slow") delay(10_000)
                ToolResult.ok("done-${c.id}")
            },
            onFinished = { c, _, _ -> finishedIds += c.id },
        )

        assertEquals(2, outcomes.size)
        assertTrue(outcomes[0].result.ok)
        assertFalse(outcomes[1].result.ok)
        assertTrue(outcomes[1].timedOut)
        assertEquals(100L, outcomes[1].timeoutMs)
        // 文案与任务书逐字一致：秒数保留 1 位小数（100ms → 0.1 秒）。
        assertEquals(
            "工具执行超时（0.1 秒），已中止该调用。可以重试或换一种方式。",
            outcomes[1].result.output,
        )
        assertEquals(2, finishedIds.size)
    }

    @Test
    fun `timeout budget of null means no timeout`() = runBlocking {
        val outcomes = ToolExecutor.runBatch(
            calls = listOf(call("a")),
            concurrency = 1,
            timeoutOf = { null },
            execute = {
                delay(20)
                ToolResult.ok("done")
            },
        )
        assertTrue(outcomes.single().result.ok)
        assertFalse(outcomes.single().timedOut)
        assertNull(outcomes.single().timeoutMs)
    }

    // ---------------------------------------------------------------- 事件 exactly-once / 串行退化

    @Test(timeout = 15_000)
    fun `each call is started and finished exactly once with bounded concurrency`() = runBlocking {
        val calls = (1..5).map { call("c$it") }
        val gate = CompletableDeferred<Unit>()
        val startedIds = Collections.synchronizedList(mutableListOf<String>())
        val finishedIds = Collections.synchronizedList(mutableListOf<String>())
        val batch = async {
            ToolExecutor.runBatch(
                calls = calls,
                concurrency = 2,
                execute = { c ->
                    gate.await()
                    ToolResult.ok(c.id)
                },
                onStarted = { startedIds += it.id },
                onFinished = { c, _, _ -> finishedIds += c.id },
            )
        }

        awaitCondition("两个槽位应被占满") { startedIds.size >= 2 }
        assertEquals("onStarted 每个调用至多一次", 2, startedIds.size)
        gate.complete(Unit)
        batch.await()

        assertEquals(5, startedIds.size)
        assertEquals(startedIds.size, startedIds.toSet().size)
        assertEquals(5, finishedIds.size)
        assertEquals(finishedIds.size, finishedIds.toSet().size)
    }

    @Test(timeout = 15_000)
    fun `concurrency one equals serial execution in input order`() = runBlocking {
        val calls = (1..5).map { call("c$it") }
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val executionOrder = Collections.synchronizedList(mutableListOf<String>())
        val outcomes = ToolExecutor.runBatch(
            calls = calls,
            concurrency = 1,
            execute = { c ->
                val now = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, now) }
                executionOrder += c.id
                yield() // 给"真并发"留下交错机会；并发=1 时这里必须始终只有一个
                active.decrementAndGet()
                ToolResult.ok(c.id)
            },
        )
        assertEquals(1, maxActive.get())
        assertEquals(calls.map { it.id }, executionOrder.toList())
        assertEquals(calls.map { it.id }, outcomes.map { it.call.id })
    }

    @Test(timeout = 15_000)
    fun `non positive concurrency falls back to serial`() = runBlocking {
        val calls = (1..3).map { call("c$it") }
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val executionOrder = Collections.synchronizedList(mutableListOf<String>())
        ToolExecutor.runBatch(
            calls = calls,
            concurrency = 0,
            execute = { c ->
                val now = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, now) }
                executionOrder += c.id
                yield()
                active.decrementAndGet()
                ToolResult.ok(c.id)
            },
        )
        assertEquals(1, maxActive.get())
        assertEquals(calls.map { it.id }, executionOrder.toList())
    }

    // ---------------------------------------------------------------- 工具

    private fun call(id: String, name: String = "tool_$id"): LlmToolCall =
        LlmToolCall(id = id, name = name, arguments = "{}")

    /** 用 yield 轮询等一个可观测状态，withTimeout 兜底防止测试挂死（不靠固定 sleep）。 */
    private suspend fun awaitCondition(what: String, condition: () -> Boolean) {
        try {
            withTimeout(5_000) {
                while (!condition()) yield()
            }
        } catch (_: TimeoutCancellationException) {
            fail("等待超时：$what")
        }
    }
}
